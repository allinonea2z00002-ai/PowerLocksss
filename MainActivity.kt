package com.powerlock.app

import android.window.OnBackInvokedCallback
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

const val REQ_WALLPAPER = 1002
const val REQ_PDF_ADD = 1003
const val REQ_APK_ALLOW = 1004

class MainActivity : Activity() {

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var frame: FrameLayout
    private lateinit var root: LinearLayout
    private lateinit var content: FrameLayout
    private lateinit var navHolder: FrameLayout
    private val navItems = ArrayList<LinearLayout>()
    private val navLabels = ArrayList<TextView>()
    private val navIcons = ArrayList<IconView>()
    private var tab = 0
    private var lastNavTab = -1
    /** Saved vertical scroll position per tab, so a screen rebuild keeps the user's place instead of jumping to the top. */
    private val tabScroll = IntArray(6)
    private var home: HomeScreen? = null
    private var stats: StatsScreen? = null

    /** Selected quick-timer duration in minutes (persisted). */
    var selectedMin: Int
        get() = Store.settings(this).getInt("sel_min", 30)
        set(v) {
            Store.settings(this).edit().putInt("sel_min", v).apply()
        }

    private val ticker = object : Runnable {
        override fun run() {
            try {
                Store.finalizeIfExpired(this@MainActivity)
                home?.tick()
                stats?.tick() // StatsScreen throttles itself to every 5 s
                // widget countdown: every 30 s is enough (the service heartbeat
                // updates it every 60 s while the app is closed)
                if (System.currentTimeMillis() - lastWidgetRefresh >= 30_000) {
                    lastWidgetRefresh = System.currentTimeMillis()
                    LockWidget.refresh(this@MainActivity)
                }
            } catch (e: Exception) {
            }
            handler.postDelayed(this, 1000)
        }
    }

    private var lastWidgetRefresh = 0L

    /** Refreshes the open PDF library tab, if any (set by PdfBooks.buildPdfLibraryScreen). */
    var pdfLibraryRefresh: (() -> Unit)? = null

    /** Build 225: true while the choose-a-folder dialog for a copied
     * book is open in this instance, so the resume check below does
     * not stack a second one. Set by PdfBooks.showPdfFolderDialog. */
    var pdfPendingDialogOpen = false

    /** Build 225: the "adding book" dialog + its watcher, so a copy
     * that survives rotation is picked up by the new instance. */
    private var pdfLoadingDialog: android.app.AlertDialog? = null
    private var pdfCopyWatching = false
    private var pdfResumed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Build 175: a crash/force-stop while the art section was open
        // must not leave it revealed on the next start
        try {
            Extra.setArtRevealed(this, false)
            // Build 221: a stale art_keep_once (process death during
            // the VPN consent dialog, or a failed launch) must not
            // survive into this start - the first onPause would
            // consume it and leave the secret section revealed.
            Store.settings(this).edit()
                .putBoolean("art_changing", false)
                .putBoolean("art_keep_once", false)
                .apply()
        } catch (_: Exception) { }
        L.load(this)
        C.load(this)
        // Build 264: app open is an icon restore point; also drop
        // the removed learned-cell data once.
        IconHide.clearLearnedCell(this)
        IconHide.sync(this)
        tab = savedInstanceState?.getInt("tab") ?: 0

        // Build 215 (audit C): ask once automatically; after that only
        // from Settings -> Permissions, not on every launch.
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED &&
            !Store.settings(this).getBoolean("notif_asked", false)
        ) {
            Store.settings(this).edit().putBoolean("notif_asked", true).apply()
            requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 1)
        }

        frame = FrameLayout(this)
        root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        // targetSdk 36: edge-to-edge is enforced, root takes the
        // system-bar insets as padding (see Ui.applyEdgeToEdge)
        applyEdgeToEdge(root)
        registerBackCallback()
        content = FrameLayout(this)
        navHolder = FrameLayout(this)
        root.addView(content, lp(MATCH, 0, weight = 1f))
        root.addView(navHolder, lp(MATCH, WRAP))
        frame.addView(root, FrameLayout.LayoutParams(MATCH, MATCH))
        setContentView(frame)

        applyChrome()
        navHolder.addView(buildNav())
        Scheduler.onAlarm(this)
        Routine.checkDayEnd(this) // daily routine: settle yesterday on app open
        go(tab, false)
        Store.kickService(this) // restart the foreground service if it was swiped away
        SiteBlockService.sync(this) // restart the site-block VPN if a lock is running
        Dnd.restoreIfPending(this) // DND access re-granted while no lock runs: unstick the stored mode
        Watchdog.enqueue(this) // safety net: restart the service every 15 min if it dies
        CapsuleAlarms.rescheduleAll(this) // re-arm time-capsule alarms (force-stop cancels them)
        PlaceWatcher.checkNow(this) // already at a saved place? lock right away
        PlaceWatcher.checkUnlockNow(this) // location-unlock session? check arrival right away
    }

    /** Result of the system VPN-consent dialog (site block). */
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_VPN_CONSENT) {
            // Build 221: the consent round-trip is over; the one-shot
            // flag must not linger into a later pause.
            Store.settings(this).edit().putBoolean("art_keep_once", false).apply()
            if (resultCode == RESULT_OK) {
                SiteBlockService.sync(this)
                toast(L.t("Site block is ready — it starts with the next lock", "সাইট ব্লক প্রস্তুত — পরের লক থেকে চালু হবে"))
            } else if ((Store.isActive(this) || Store.isLocProtecting(this)) &&
                (Extra.siteOn(this) || Store.armedSnapshotBool(this, "site_on") == true)
            ) {
                // Freeze: cancelling consent must not switch the site
                // block off inside a running/armed lock. Keep it ON;
                // the VPN starts once permission is granted.
                Extra.setSiteOn(this, true)
                toast(L.t("Site block stays on while a lock is running — grant VPN permission to activate it", "লক চলাকালীন সাইট ব্লক চালু থাকবে — সক্রিয় করতে VPN অনুমতি দিন"))
            } else {
                // Consent denied: restore the state from before the
                // dialog - never silently switch an ON site block off
                // (permission-row path), and a first-enable attempt
                // returns to OFF (its previous state).
                val prev = Store.settings(this).getBoolean("vpn_consent_prev_site", false)
                Extra.setSiteOn(this, prev)
                toast(L.t("Site block needs VPN permission", "সাইট ব্লকের জন্য VPN অনুমতি দরকার"))
            }
            go(tab, false) // build 203: redraw whichever tab asked, site section included
        }
        if (requestCode == REQ_PDF_ADD) {
            if (resultCode == RESULT_OK) {
                val uri = data?.data
                if (uri != null) {
                    // Build 225: persist the pick (URI + a persistable
                    // read grant) BEFORE copying, then let onResume's
                    // resume check start/watch the copy. Rotation or
                    // process death during the copy now resumes it
                    // instead of losing the book and orphaning the file.
                    // If a provider will not give a persistable grant,
                    // the immediate copy still works on the temporary
                    // grant; only a process-death resume could then
                    // fail, and that failure is reported, not silent.
                    try {
                        contentResolver.takePersistableUriPermission(
                            uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
                        )
                    } catch (e: Exception) {
                    }
                    if (!PdfBooks.rememberPendingCopy(this, uri)) {
                        toast(
                            L.t(
                                "Finish adding the previous book first",
                                "আগে আগের বইটি যোগ করা শেষ করুন"
                            )
                        )
                    }
                }
            }
        }
        if (requestCode == REQ_WALLPAPER) {
            if (resultCode == RESULT_OK) {
                val uri = data?.data
                if (uri != null) {
                    try {
                        contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        Wallpaper.setUri(this, uri)
                        toast(L.t("Wallpaper set", "ওয়ালপেপার দেওয়া হয়েছে"))
                    } catch (e: Exception) {
                        toast(L.t("Could not use that photo", "এই ছবিটা ব্যবহার করা যায়নি"))
                    }
                }
            }
            if (tab == 3) go(3, false)
        }
        if (requestCode == REQ_APK_ALLOW) {
            if (resultCode == RESULT_OK) {
                val uri = data?.data
                if (uri != null) addAllowFromApk(uri)
            }
        }
    }

    /** Build 243: pick an APK file; its package name + app name are read
     * from the file itself and added to the install allowlist, so the
     * user never has to type (or find) a package name. */
    fun pickApkForAllow() {
        try {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "application/vnd.android.package-archive"
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivityForResult(intent, REQ_APK_ALLOW)
        } catch (e: Exception) {
            toast(L.t("Could not open the file picker", "ফাইল বাছাই খোলা যায়নি"))
        }
    }

    private fun addAllowFromApk(uri: android.net.Uri) {
        toast(L.t("Reading the APK…", "APK পড়া হচ্ছে…"))
        val appCtx = applicationContext
        Thread {
            var tmp: java.io.File? = null
            var pkg: String? = null
            var label: String? = null
            try {
                tmp = java.io.File.createTempFile("allow_pick", ".apk", appCtx.cacheDir)
                var total = 0L
                val maxBytes = 1024L * 1024L * 1024L // 1 GB sanity cap
                appCtx.contentResolver.openInputStream(uri)?.use { input ->
                    java.io.FileOutputStream(tmp).use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            total += n
                            if (total > maxBytes) throw IllegalStateException("apk too large")
                            out.write(buf, 0, n)
                        }
                    }
                } ?: throw IllegalStateException("cannot open apk")
                val info = appCtx.packageManager.getPackageArchiveInfo(tmp.absolutePath, 0)
                if (info != null) {
                    pkg = info.packageName
                    val ai = info.applicationInfo
                    if (ai != null) {
                        ai.sourceDir = tmp.absolutePath
                        ai.publicSourceDir = tmp.absolutePath
                        label = try { ai.loadLabel(appCtx.packageManager)?.toString()?.trim() } catch (_: Exception) { null }
                    }
                }
            } catch (e: Exception) {
            } finally {
                try { tmp?.delete() } catch (_: Exception) { }
            }
            val fPkg = pkg
            val fLabel = label
            handler.post {
                if (isFinishing || isDestroyed) return@post
                if (fPkg.isNullOrBlank()) {
                    toast(L.t("That is not a valid APK file", "এটা সঠিক APK ফাইল নয়"))
                    return@post
                }
                // recheck at save: a lock may have started while reading
                if (Store.isActive(this) || Store.isLocProtecting(this)) {
                    toast(L.t("Cannot change while a lock is running", "লক চলাকালীন বদলানো যাবে না"))
                    return@post
                }
                if (fPkg == packageName) {
                    toast(L.t("PowerLock itself cannot be added", "PowerLock নিজেকে অ্যাড করা যাবে না"))
                    return@post
                }
                val current = Extra.installAllowApps(this)
                val name = if (!fLabel.isNullOrBlank()) fLabel else fPkg
                if (fPkg in current) {
                    toast(L.t("Already in the list: ", "আগেই তালিকায় আছে: ") + name + " (" + fPkg + ")")
                    return@post
                }
                Extra.setInstallAllowApps(this, current + fPkg)
                if (!fLabel.isNullOrBlank()) Extra.setInstallAllowLabel(this, fPkg, fLabel)
                toast(L.t("Allowed: ", "অনুমতি দেওয়া হয়েছে: ") + name + " (" + fPkg + ")")
                go(4, false)
            }
        }.apply { isDaemon = true }.start()
    }

    /** Opens the system document picker for a PDF book (Storage Access Framework — no storage permission needed). */
    fun pickPdf() {
        try {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "application/pdf"
                // Build 225: persistable, so a copy interrupted by
                // process death can be resumed on the next start.
                addFlags(
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                )
            }
            startActivityForResult(intent, REQ_PDF_ADD)
        } catch (e: Exception) {
            toast(L.t("Could not open the file picker", "ফাইল বাছাই খোলা যায়নি"))
        }
    }

    /** Opens the system document picker for a Home wallpaper photo. */
    fun pickWallpaper() {
        try {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "image/*"
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
            }
            startActivityForResult(intent, REQ_WALLPAPER)
        } catch (e: Exception) {
            toast(L.t("Could not open the gallery", "গ্যালারি খোলা যায়নি"))
        }
    }

    /**
     * Build 225: pick up a PDF add wherever rotation or process death
     * left it. A copied book waiting for its folder shows the folder
     * dialog again; a persisted pick starts (or, after rotation, keeps
     * watching) the background copy - build 213's off-UI-thread copy
     * and 200 MB cap are unchanged; a persisted failure is toasted
     * once. Called from onResume, which also follows the picker
     * result, so a fresh pick starts here too.
     */
    private fun maybeResumePdfCopy() {
        if (pdfPendingDialogOpen || pdfCopyWatching || isFinishing || isDestroyed) return
        try {
            val pending = PdfBooks.pendingBook(this)
            if (pending != null) {
                showPdfFolderDialog(pending)
                return
            }
            val uriStr = PdfBooks.pendingCopyUri(this)
            if (uriStr != null) {
                if (!PdfBooks.isCopying()) {
                    val appCtx = applicationContext
                    val uri = android.net.Uri.parse(uriStr)
                    Thread { PdfBooks.copyFromUri(appCtx, uri) }
                        .apply { isDaemon = true }.start()
                }
                pdfCopyWatching = true
                pdfLoadingDialog = dlg()
                    .setTitle(L.t("Adding book…", "বই যোগ হচ্ছে…"))
                    .setView(tv(L.t("Please wait…", "একটু অপেক্ষা করুন…"), 14f, C.muted).apply {
                        setPadding(dp(20), dp(16), dp(20), dp(16))
                    })
                    .setCancelable(false)
                    .show()
                watchPdfCopy()
                return
            }
            PdfBooks.cleanupStaleParts(this)
            PdfBooks.takeCopyError(this)?.let { toast(it) }
        } catch (e: Exception) {
            pdfCopyWatching = false
        }
    }

    /** Polls the background copy; when it settles, hands back to
     * maybeResumePdfCopy for the folder dialog or the error toast. */
    private fun watchPdfCopy() {
        handler.postDelayed({
            if (isFinishing || isDestroyed) {
                pdfCopyWatching = false
                return@postDelayed
            }
            if (PdfBooks.isCopying() || PdfBooks.pendingCopyUri(this) != null) {
                watchPdfCopy()
            } else {
                pdfCopyWatching = false
                try { pdfLoadingDialog?.dismiss() } catch (_: Exception) { }
                pdfLoadingDialog = null
                // Backgrounded meanwhile: leave the pending book/error
                // persisted for the next onResume instead of showing a
                // dialog on a paused activity.
                if (pdfResumed) maybeResumePdfCopy()
            }
        }, 400)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt("tab", tab)
    }

    override fun onResume() {
        super.onResume()
        pdfResumed = true
        IconHide.sync(this) // Build 264: icon follows the real lock state
        Dnd.restoreIfPending(this) // back from system Settings: DND access may have just been re-granted
        handler.post(ticker)
        // Build 203 (audit B): returning from system Settings used to
        // leave stale permission/lock state on most tabs. Refresh the
        // stateful tabs (scroll position is preserved by go()).
        if (tab == 1 || tab == 3 || tab == 4) go(tab, false)
        home?.tick()
        maybeResumePdfCopy() // build 225: resume an interrupted PDF add
    }

    /** Build 203 (audit B): a just-granted permission resumes its work. */
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        try {
            if (Perm.locationOn(this)) {
                PlaceWatcher.checkNow(this)
                PlaceWatcher.checkUnlockNow(this)
            }
            if (tab == 1 || tab == 3 || tab == 4) go(tab, false)
            home?.tick()
        } catch (e: Exception) {
        }
    }

    override fun onPause() {
        pdfResumed = false
        VoiceQuotes.stop() // leaving the app stops any spoken quote
        // Build 169: the art-pad-hidden section re-hides itself whenever
        // the app leaves the screen, so it never stays open for the next
        // person who opens Settings. (Also fires for the one-time VPN
        // consent dialog - redraw the art after granting it.)
        try {
            // Build 203 (audit B): the VPN-consent dialog also pauses us;
            // that one pause must not re-hide the site-block section the
            // user just opened. The consent launchers set art_keep_once.
            if (Store.settings(this).getBoolean("art_keep_once", false)) {
                Store.settings(this).edit().putBoolean("art_keep_once", false).apply()
            } else {
                Extra.setArtRevealed(this, false)
                // an unfinished art change is cancelled too - otherwise the
                // pad would stay in set-new-art mode for whoever opens it next
                Store.settings(this).edit().putBoolean("art_changing", false).apply()
            }
        } catch (_: Exception) { }
        handler.removeCallbacks(ticker)
        super.onPause()
    }

    private fun handleBack() {
        if (tab != 0) go(0) else finish()
    }

    /** Build 215 (audit C): Back from any tab goes Home first; Back on Home exits. */
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // Pre-Android 13 path only; on 13+ the callback below runs.
        handleBack()
    }

    /**
     * Predictive back (targetSdk 36 on Android 16: onBackPressed is not
     * called and KEYCODE_BACK is not dispatched). The callback keeps the
     * exact old behaviour: any tab -> Home first, Home -> exit. Normal
     * back still works everywhere it worked; nothing new is blocked.
     */
    private var backCallback: OnBackInvokedCallback? = null

    private fun registerBackCallback() {
        if (Build.VERSION.SDK_INT < 33) return
        try {
            val cb = OnBackInvokedCallback { handleBack() }
            backCallback = cb
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, cb
            )
        } catch (e: Exception) {
        }
    }

    private fun unregisterBackCallback() {
        if (Build.VERSION.SDK_INT < 33) return
        try {
            backCallback?.let { onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it) }
        } catch (_: Exception) { }
        backCallback = null
    }

    override fun onDestroy() {
        unregisterBackCallback()
        dismissAllDialogs(this) // build 234 item 45: no leaked windows
        // build 215 (audit C): no ticker/animator outlives the activity
        handler.removeCallbacksAndMessages(null)
        for (ic in navIcons) ic.animate().cancel()
        if (::frame.isInitialized) {
            for (i in 0 until frame.childCount) frame.getChildAt(i)?.animate()?.cancel()
        }
        pdfLibraryRefresh = null
        // build 225: the loading dialog dies with this instance; the
        // copy itself and its persisted state survive for the next one
        try { pdfLoadingDialog?.dismiss() } catch (_: Exception) { }
        pdfLoadingDialog = null
        pdfCopyWatching = false
        home = null
        stats = null
        VoiceQuotes.shutdown()
        super.onDestroy()
    }

    fun toast(m: String) {
        Toast.makeText(this, m, Toast.LENGTH_SHORT).show()
    }

    private fun applyChrome() {
        root.setBackgroundColor(C.bg)
        // targetSdk 35+: status/navigation bar colours are ignored
        // (edge-to-edge); applyEdgeToEdge keeps the bars transparent
        // over this background with light icons.
        applyEdgeToEdge(root)
    }

    /**
     * Applies a language / theme change without recreating the activity:
     * a snapshot of the current screen stays on top and fades out while the new screen is built underneath.
     */
    fun crossfade(change: () -> Unit) {
        var bmp: Bitmap? = null
        var overlay: ImageView? = null
        try {
            val w = root.width
            val h = root.height
            if (w > 0 && h > 0) {
                val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                root.draw(Canvas(b))
                val iv = ImageView(this)
                iv.setImageBitmap(b)
                iv.isClickable = true
                frame.addView(iv, FrameLayout.LayoutParams(w, h))
                bmp = b
                overlay = iv
            }
        } catch (t: Throwable) {
        }
        change()
        rebuildAll()
        val iv = overlay
        val b2 = bmp
        if (iv != null) {
            iv.animate()
                .alpha(0f)
                .setDuration(Motion.SLOW)
                .setInterpolator(Motion.EASE)
                .withEndAction {
                    frame.removeView(iv)
                    b2?.recycle()
                }
                .start()
        }
    }

    private fun rebuildAll() {
        applyChrome()
        navItems.clear()
        navLabels.clear()
        navIcons.clear()
        navHolder.removeAllViews()
        navHolder.addView(buildNav())
        go(tab, false)
    }

    /**
     * Finds the ScrollView inside a tab root: the view itself, or its first
     * ScrollView child (the Home page may be wrapped in a FrameLayout for the wallpaper).
     */
    private fun findScroll(v: View?): ScrollView? = when (v) {
        is ScrollView -> v
        is ViewGroup -> (0 until v.childCount).firstNotNullOfOrNull { v.getChildAt(it) as? ScrollView }
        else -> null
    }

    /** Rebuild the current tab (cards must not jump to a fixed tab). */
    fun refreshTab() = go(tab)

    fun go(i: Int, animate: Boolean = true) {
        if (isDestroyed || isFinishing) return // build 234 item 45: teardown dismiss must not rebuild
        VoiceQuotes.stop() // leaving a screen stops any spoken quote
        // Build 169: leaving the Settings tab re-hides the art-pad
        // section; go(3) rebuilds within Settings keep it as drawn.
        if (i != 3) {
            try {
                Extra.setArtRevealed(this, false)
                Store.settings(this).edit().putBoolean("art_changing", false).apply()
            } catch (_: Exception) { }
        }
        // remember where the current tab was scrolled, before the rebuild below throws the view away
        findScroll(if (content.childCount > 0) content.getChildAt(0) else null)?.let { tabScroll[tab] = it.scrollY }
        tab = i
        content.removeAllViews()
        home = null
        stats = null
        val v: View = when (i) {
            0 -> {
                val h = HomeScreen(this)
                home = h
                h.build()
            }
            1 -> ScheduleScreen(this).build()
            2 -> {
                val s = StatsScreen(this)
                stats = s
                s.build()
            }
            3 -> SettingsScreen(this).build()
            5 -> BooksScreen(this).build()
            else -> ProtectionScreen(this).build()
        }
        content.addView(v, FrameLayout.LayoutParams(MATCH, MATCH))
        // restore this tab's scroll position once the new layout is ready (posted so it
        // runs after measure/layout; scrollTo clamps if the new content is shorter)
        val y = tabScroll[i]
        if (y > 0) {
            val sv = findScroll(v)
            sv?.post { if (sv.isAttachedToWindow) sv.scrollTo(0, y) }
        }
        refreshNav(animate)
        if (animate) enter(v)
    }

    /** Page transition: the page fades in and its cards rise in one after another. */
    private fun enter(v: View) {
        v.alpha = 0f
        v.animate().alpha(1f).setDuration(Motion.MED).setInterpolator(Motion.EASE).start()
        val sv = findScroll(v)
        val col = sv?.getChildAt(0) as? ViewGroup
        if (col != null) staggerIn(col)
    }

    private fun buildNav(): View {
        val wrap = LinearLayout(this)
        wrap.orientation = LinearLayout.VERTICAL
        wrap.setBackgroundColor(C.bg)
        val line = View(this)
        line.setBackgroundColor(C.card)
        wrap.addView(line, lp(MATCH, dp(1)))
        val bar = LinearLayout(this)
        bar.orientation = LinearLayout.HORIZONTAL
        bar.setPadding(dp(8), dp(10), dp(8), dp(10))
        val labels = listOf(
            L.t("Home", "হোম"),
            L.t("Schedule", "সময়সূচি"),
            L.t("Statistics", "পরিসংখ্যান"),
            L.t("Settings", "সেটিংস"),
            L.t("Protection", "সুরক্ষা"),
            L.t("Books", "বই")
        )
        val kinds = listOf(Ic.HOME, Ic.CAL, Ic.BARS, Ic.GEAR, Ic.SHIELD, Ic.BOOK)
        for (i in 0..5) {
            val item = LinearLayout(this)
            item.orientation = LinearLayout.VERTICAL
            item.gravity = Gravity.CENTER
            item.setPadding(0, dp(4), 0, dp(4))
            val ic = IconView(this, kinds[i], C.muted)
            item.addView(ic, lp(dp(26), dp(26)))
            val lb = tv(labels[i], 12f, C.muted, 1)
            lb.gravity = Gravity.CENTER
            item.addView(lb, lp(WRAP, WRAP, t = dp(4)))
            item.contentDescription = labels[i] // build 203: TalkBack
            item.isClickable = true
            item.setOnClickListener { if (tab != i) go(i) }
            item.pressFeedback()
            navItems.add(item)
            navLabels.add(lb)
            navIcons.add(ic)
            bar.addView(item, lp(0, WRAP, weight = 1f))
        }
        wrap.addView(bar, lp(MATCH, WRAP))
        return wrap
    }

    private fun refreshNav(animate: Boolean) {
        for (i in navItems.indices) {
            val sel = i == tab
            navLabels[i].setTextColor(if (sel) C.primary else C.muted)
            navIcons[i].color = if (sel) C.primary else C.muted
            if (animate && sel && lastNavTab != tab) {
                navIcons[i].scaleX = 0.8f
                navIcons[i].scaleY = 0.8f
                navIcons[i].animate()
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(Motion.MED)
                    .setInterpolator(OvershootInterpolator(2.2f))
                    .start()
            }
        }
        lastNavTab = tab
    }
}
