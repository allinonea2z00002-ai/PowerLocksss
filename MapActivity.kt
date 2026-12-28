package com.powerlock.app

import android.window.OnBackInvokedCallback
import android.os.Build
import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.location.Location
import android.location.LocationManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject

// =====================================================================
// MAP for the location lock (Settings > Location lock > "ম্যাপ খুলুন").
//
// WebView + MapLibre GL JS + CARTO Positron (Google-like, no API key, no new dependency).
// Map tiles need internet; the lock itself works offline on GPS.
// All buttons/panels are native Android views, only the map is a WebView.
// =====================================================================

class MapActivity : Activity() {

    private lateinit var web: WebView
    private lateinit var bannerTv: TextView
    private lateinit var nameTv: TextView
    private lateinit var distTv: TextView
    private lateinit var editBox: LinearLayout
    private lateinit var radiusVal: TextView
    private lateinit var seek: SeekBar
    // Build 145: radius slider for a pending (new) place tapped on the map
    private lateinit var pendingBox: LinearLayout
    private lateinit var pendingRadiusVal: TextView
    private lateinit var pendingSeek: SeekBar
    private lateinit var addBtn: TextView
    private lateinit var saveBtn: TextView
    private lateinit var delBtn: TextView
    private lateinit var destBtn: TextView
    private lateinit var hintTv: TextView
    private lateinit var satBtn: TextView
    private lateinit var routeDayTv: TextView
    private var satOn = false
    private var routeDayOffset = 0 // 0 = today, 1 = yesterday, ... up to 29
    // Build 216 (audit C): last route actually sent to the WebView, so
    // the 5 s tick sends only new points (or nothing), not the whole day.
    private var sentRouteDay: String? = null
    private var sentRoutePts: List<RoutePoint> = emptyList()
    private lateinit var myLocBtn: TextView

    private var pageReady = false
    private val pendingJs = ArrayList<String>()
    private val handler = Handler(Looper.getMainLooper())

    private var places = ArrayList<Place>()
    private var selectedId: Long? = null
    private var pendingLat: Double? = null
    private var pendingLng: Double? = null
    private var meLoc: Location? = null

    private var editRadius = 200
    private var pendingRadius = 200 // Build 145: radius for the pending place
    // Build 145 smooth drag: coalesce rapid slider ticks — only one bridge
    // call is ever queued, and it always sends the latest radius.
    private var pendingRadiusJsQueued = false
    private val pendingRadiusJsRunnable = Runnable {
        pendingRadiusJsQueued = false
        val la = pendingLat
        val lo = pendingLng
        if (la != null && lo != null) eval("setPendingRadius($pendingRadius);")
    }
    private var editMode = PLACE_MODE_INSIDE
    private val radiusChips = ArrayList<TextView>()
    private val modeChips = ArrayList<TextView>()

    private val tick = object : Runnable {
        override fun run() {
            try {
                refreshTick()
            } catch (e: Exception) {
            }
            handler.postDelayed(this, 5000)
        }
    }

    // ---- JS bridge: called from the MapLibre map ----------------------

    inner class MapBridge {
        @JavascriptInterface
        fun onMapTap(lat: Double, lng: Double) {
            runOnUiThread {
                pendingLat = lat
                pendingLng = lng
                selectedId = null
                pushPendingJs()
                updatePanel()
            }
        }

        @JavascriptInterface
        fun onPlaceTap(id: Long) {
            runOnUiThread { selectPlace(id) }
        }

        /** Build 171: remember the map style across visits. */
        @JavascriptInterface
        fun onStyleChanged(mode: String) {
            // Whitelist: only known style names are stored, so a bad
            // script can never plant a value that later gets spliced
            // into evaluateJavascript on restore.
            if (mode != "positron" && mode != "satellite" && mode != "osm") return
            try {
                Store.settings(this@MapActivity).edit().putString("map_style", mode).apply()
                satOn = mode == "satellite"
                runOnUiThread {
                    satBtn.text = if (satOn) "🗺 " + L.t("Map", "ম্যাপ") else "🛰 " + L.t("Satellite", "স্যাটেলাইট")
                }
            } catch (e: Exception) {
            }
        }
    }

    // ---- lifecycle ------------------------------------------------------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        L.load(this)
        C.load(this)
        places = ArrayList(Extra.places(this))

        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(C.bg)
        setContentView(root)
        // targetSdk 36 edge-to-edge: header/panel stay clear of the
        // status and navigation bars (see Ui.applyEdgeToEdge)
        applyEdgeToEdge(root)
        registerBackCallback()

        // header: back + title + my-location
        val head = LinearLayout(this)
        head.orientation = LinearLayout.HORIZONTAL
        head.gravity = Gravity.CENTER_VERTICAL
        head.setPadding(dp(12), dp(12), dp(12), dp(8))
        val back = tv("←", 22f, C.text, 1)
        back.setPadding(dp(8), dp(4), dp(12), dp(4))
        back.setOnClickListener { finish() }
        head.addView(back)
        head.addView(tv(L.t("Location map", "লোকেশন ম্যাপ"), 19f, C.text, 1), lp(0, WRAP, weight = 1f))
        myLocBtn = outlineBtn("◎ " + L.t("My place", "আমার জায়গা"), C.primary)
        myLocBtn.setOnClickListener { recenterOnMe() }
        head.addView(myLocBtn)
        satOn = Store.settings(this).getString("map_style", "positron") == "satellite"
        satBtn = outlineBtn(
            if (satOn) "🗺 " + L.t("Map", "ম্যাপ") else "🛰 " + L.t("Satellite", "স্যাটেলাইট"),
            C.primary
        )
        satBtn.setOnClickListener { toggleSat() }
        head.addView(satBtn)
        root.addView(head)

        web = WebView(this)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.webChromeClient = WebChromeClient()
        web.addJavascriptInterface(MapBridge(), "Android")
        web.webViewClient = object : WebViewClient() {
            // Keep the map contained: attribution/link taps must not leave
            // the user stranded on an external page inside the app.
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val uri = request?.url ?: return true
                // Build 225: exact scheme + host check, not a prefix.
                // "https://unpkg.com.evil.example" and
                // "https://unpkg.com@evil.example" both start with the old
                // prefix but are not unpkg at all.
                if (uri.scheme == "https" && uri.host == "unpkg.com") return false
                if (uri.toString() == "about:blank") return false
                Toast.makeText(this@MapActivity, L.t("External links stay closed inside the map", "ম্যাপের ভিতরে বাইরের লিংক খোলা হয় না"), Toast.LENGTH_SHORT).show()
                return true
            }
            override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                // Build 225: the map page itself is local HTML, so offline
                // it is the subresources that fail (the MapLibre library
                // from unpkg, the style/tiles) - the main frame rarely
                // errors. Report those too, with the real reason
                // (no internet), instead of leaving the page to claim
                // WebGL is missing. Build 214's tap-to-retry stays.
                val host = request?.url?.host ?: ""
                val mapHost = request?.isForMainFrame == true || host == "unpkg.com" ||
                    host.endsWith(".cartocdn.com") || host == "tile.openstreetmap.org" ||
                    host == "server.arcgisonline.com"
                if (mapHost && this@MapActivity::hintTv.isInitialized) {
                    hintTv.text = L.t("Map could not load — check internet, then tap here to retry. The lock itself works offline on GPS.", "ম্যাপ লোড হয়নি — ইন্টারনেট দেখে আবার চেষ্টা করতে এখানে চাপ দিন। লক নিজে GPS-এ অফলাইনে কাজ করে।")
                }
            }
            override fun onPageFinished(view: WebView?, url: String?) {
                pageReady = true
                sentRouteDay = null // build 216: fresh page has no route yet
                sentRoutePts = emptyList()
                // Build 171: restore the remembered map style
                val savedStyle = Store.settings(this@MapActivity).getString("map_style", "positron")
                if (savedStyle == "satellite" || savedStyle == "osm") {
                    try { web.evaluateJavascript("setStyleMode('$savedStyle');", null) } catch (_: Exception) { }
                }
                for (js in pendingJs) {
                    try {
                        web.evaluateJavascript(js, null)
                    } catch (e: Exception) {
                    }
                }
                pendingJs.clear()
                pushDataJs()
                pushMeJs()
                updateRouteDay()
            }
        }
        root.addView(web, lp(MATCH, 0, weight = 1f))
        web.loadDataWithBaseURL("https://unpkg.com", mapHtml(), "text/html", "utf-8", null)

        // ---- bottom panel (native Android views) ----
        val panel = LinearLayout(this)
        panel.orientation = LinearLayout.VERTICAL
        panel.setBackgroundColor(C.card)
        panel.setPadding(dp(16), dp(12), dp(16), dp(16))
        val scroll = ScrollView(this)
        scroll.addView(panel)
        root.addView(scroll, lp(MATCH, WRAP))

        bannerTv = tv("", 14f, C.muted, 1)
        panel.addView(bannerTv)
        nameTv = tv(L.t("Tap the map to add a place, or tap a marker.", "নতুন জায়গা যোগ করতে ম্যাপে চাপ দিন, বা জায়গা দেখতে মার্কারে চাপ দিন।"), 16f, C.text, 1)
        panel.addView(nameTv, lp(MATCH, WRAP, t = dp(6)))
        distTv = tv("", 13f, C.muted)
        panel.addView(distTv, lp(MATCH, WRAP, t = dp(4)))
        // route day stepper: view any of the last 30 days' routes on the map
        val routeRow = LinearLayout(this)
        routeRow.orientation = LinearLayout.HORIZONTAL
        routeRow.gravity = Gravity.CENTER_VERTICAL
        val prevDay = tv("‹", 20f, C.primary, 1)
        prevDay.setPadding(dp(12), dp(2), dp(12), dp(2))
        prevDay.pressFeedback()
        prevDay.setOnClickListener { stepRouteDay(1) }
        routeRow.addView(prevDay)
        routeDayTv = tv("", 13f, C.muted)
        routeDayTv.gravity = Gravity.CENTER
        routeRow.addView(routeDayTv, lp(0, WRAP, weight = 1f))
        val nextDay = tv("›", 20f, C.primary, 1)
        nextDay.setPadding(dp(12), dp(2), dp(12), dp(2))
        nextDay.pressFeedback()
        nextDay.setOnClickListener { stepRouteDay(-1) }
        routeRow.addView(nextDay)
        panel.addView(routeRow, lp(MATCH, WRAP, t = dp(4)))
        hintTv = tv(
            L.t("Map and satellite tiles need internet. The lock itself works offline on GPS.", "ম্যাপ ও স্যাটেলাইট দেখতে ইন্টারনেট লাগবে, লক নিজে GPS-এ অফলাইনে কাজ করে।"),
            12f, C.muted
        )
        hintTv.setOnClickListener {
            pageReady = false
            web.loadDataWithBaseURL("https://unpkg.com", mapHtml(), "text/html", "utf-8", null)
        }
        panel.addView(hintTv, lp(MATCH, WRAP, t = dp(6)))

        // edit box: radius + mode + save/delete (only when a place is selected)
        editBox = LinearLayout(this)
        editBox.orientation = LinearLayout.VERTICAL
        editBox.visibility = View.GONE
        val rHead = LinearLayout(this)
        rHead.orientation = LinearLayout.HORIZONTAL
        rHead.gravity = Gravity.CENTER_VERTICAL
        rHead.addView(tv(L.t("Radius", "ব্যাসার্ধ"), 13f, C.muted), lp(0, WRAP, weight = 1f))
        radiusVal = tv(L.num("200 " + L.t("m", "মি.")), 16f, C.primary, 1)
        rHead.addView(radiusVal)
        editBox.addView(rHead, lp(MATCH, WRAP, t = dp(12)))
        val radiiRow1 = intArrayOf(100, 200, 500)
        val radiiRow2 = intArrayOf(1000, 5000, 10000)
        for (rowRadii in listOf(radiiRow1, radiiRow2)) {
            val rr = LinearLayout(this)
            for ((i, rv) in rowRadii.withIndex()) {
                val ch = chip(L.num("$rv " + L.t("m", "মি.")), rv == editRadius)
                ch.setOnClickListener { setEditRadius(rv) }
                radiusChips.add(ch)
                rr.addView(ch, lp(0, WRAP, r = if (i < rowRadii.size - 1) dp(8) else 0, t = dp(8), weight = 1f))
            }
            editBox.addView(rr)
        }
        seek = SeekBar(this)
        seek.max = 995 // (10000 - 50) / 10: 50 m to 10000 m in 10 m steps
        seek.progressTintList = ColorStateList.valueOf(C.primary)
        seek.progressBackgroundTintList = ColorStateList.valueOf(C.card2)
        seek.thumbTintList = ColorStateList.valueOf(C.mint)
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                if (fromUser) setEditRadius(50 + p * 10)
            }

            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })
        editBox.addView(seek, lp(MATCH, WRAP, t = dp(10)))
        val range = LinearLayout(this)
        range.orientation = LinearLayout.HORIZONTAL
        range.addView(tv(L.num("50 " + L.t("m", "মি.")), 12f, C.muted), lp(0, WRAP, weight = 1f))
        range.addView(tv(L.num(L.t("10000 m (10 km)", "10000 মি. (10 কিমি)")), 12f, C.muted))
        editBox.addView(range)
        editBox.addView(tv(L.t("When to lock", "কখন লক হবে"), 13f, C.muted), lp(WRAP, WRAP, t = dp(10)))
        val mr = LinearLayout(this)
        val modeLabels = arrayOf(L.t("While I'm here", "এখানে থাকলে"), L.t("While I'm away", "বাইরে গেলে"))
        for ((i, ml) in modeLabels.withIndex()) {
            val ch = chip(ml, i == editMode)
            ch.setOnClickListener { setEditMode(i) }
            modeChips.add(ch)
            mr.addView(ch, lp(0, WRAP, r = if (i < modeLabels.size - 1) dp(8) else 0, t = dp(8), weight = 1f))
        }
        editBox.addView(mr)
        val btnRow = LinearLayout(this)
        btnRow.orientation = LinearLayout.HORIZONTAL
        saveBtn = primaryBtn(L.t("Save", "সংরক্ষণ"))
        saveBtn.setOnClickListener { saveSelected() }
        btnRow.addView(saveBtn, lp(0, WRAP, t = dp(12), weight = 1f))
        delBtn = outlineBtn(L.t("Delete", "মুছুন"), C.danger)
        delBtn.setOnClickListener { deleteSelected() }
        btnRow.addView(delBtn, lp(0, WRAP, l = dp(10), t = dp(12), weight = 1f))
        editBox.addView(btnRow)
        // set this place as the unlock destination for the next location lock
        destBtn = outlineBtn("📍 " + L.t("Set as unlock destination", "গন্তব্য হিসেবে সেট করুন"), C.primary)
        destBtn.setOnClickListener { setUnlockDest() }
        editBox.addView(destBtn, lp(MATCH, WRAP, t = dp(12)))
        panel.addView(editBox)

        // pending box (build 145): radius slider for a new place tapped on
        // the map — same style as the edit-box slider. Shown only while a
        // pending place exists (addBtn visible); never with the edit box.
        pendingBox = LinearLayout(this)
        pendingBox.orientation = LinearLayout.VERTICAL
        pendingBox.visibility = View.GONE
        // Build 145 design: the slider lives in its own rounded card2
        // container — the app's input-field treatment — so it reads as a
        // finished control, not a bare slider. No new colours.
        pendingBox.background = rounded(C.card2, dp(16).toFloat())
        pendingBox.setPadding(dp(14), dp(14), dp(14), dp(14))
        val pHead = LinearLayout(this)
        pHead.orientation = LinearLayout.HORIZONTAL
        pHead.gravity = Gravity.CENTER_VERTICAL
        pHead.addView(tv(L.t("Radius", "ব্যাসার্ধ"), 13f, C.muted), lp(0, WRAP, weight = 1f))
        pendingRadiusVal = tv(L.num("200 " + L.t("m", "মি.")), 16f, C.primary, 1)
        pHead.addView(pendingRadiusVal)
        pendingBox.addView(pHead, lp(MATCH, WRAP))
        pendingSeek = SeekBar(this)
        pendingSeek.max = 995 // (10000 - 50) / 10: 50 m to 10000 m in 10 m steps
        pendingSeek.progressTintList = ColorStateList.valueOf(C.primary)
        pendingSeek.progressBackgroundTintList = ColorStateList.valueOf(C.card2)
        pendingSeek.thumbTintList = ColorStateList.valueOf(C.mint)
        pendingSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                if (fromUser) setPendingRadius(50 + p * 10)
            }

            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {
                // drag released: settle the value text (an interrupted fade
                // can leave it stale), flush the latest radius to the map,
                // and fit the map once to the final circle — never on
                // every drag tick.
                pendingRadiusVal.text = L.num("$pendingRadius " + L.t("m", "মি."))
                flushPendingRadiusJs()
                val la = pendingLat
                val lo = pendingLng
                if (la != null && lo != null && pendingRadius > 2000) eval("fitCircle($la,$lo,$pendingRadius);")
            }
        })
        pendingBox.addView(pendingSeek, lp(MATCH, WRAP, t = dp(10)))
        val pRange = LinearLayout(this)
        pRange.orientation = LinearLayout.HORIZONTAL
        pRange.addView(tv(L.num("50 " + L.t("m", "মি.")), 12f, C.muted), lp(0, WRAP, weight = 1f))
        pRange.addView(tv(L.num(L.t("10000 m (10 km)", "10000 মি. (10 কিমি)")), 12f, C.muted))
        pendingBox.addView(pRange)
        panel.addView(pendingBox, lp(MATCH, WRAP, t = dp(12)))

        // add button: only when the map was tapped (pending place)
        addBtn = primaryBtn("＋ " + L.t("Add a place here", "এখানে জায়গা যোগ করুন"))
        addBtn.visibility = View.GONE
        addBtn.setOnClickListener {
            val la = pendingLat
            val lo = pendingLng
            if (la != null && lo != null) openAddDialog(la, lo)
        }
        panel.addView(addBtn, lp(MATCH, WRAP, t = dp(12)))

        if (!Perm.locationOn(this)) {
            requestPermissions(
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
                11
            )
        }
        refreshTick()
    }

    override fun onResume() {
        super.onResume()
        try {
            web.onResume()
        } catch (e: Exception) {
        }
        handler.removeCallbacks(tick)
        handler.post(tick)
    }

    override fun onPause() {
        handler.removeCallbacks(tick)
        try {
            web.onPause()
        } catch (e: Exception) {
        }
        super.onPause()
    }

    override fun onDestroy() {
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                backCallback?.let { onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it) }
            } catch (_: Exception) { }
            backCallback = null
        }
        dismissAllDialogs(this) // build 234 item 45
        handler.removeCallbacks(tick)
        try {
            web.destroy()
        } catch (e: Exception) {
        }
        super.onDestroy()
    }

    /** Back: map history first, then leave — same as before. */
    private fun handleBack() {
        if (::web.isInitialized && web.canGoBack()) web.goBack() else finish()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // Pre-Android 13 path only; on 13+ the callback below runs.
        handleBack()
    }

    /**
     * Predictive back (targetSdk 36 on Android 16: onBackPressed is not
     * called). Registered in onCreate after the WebView exists.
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

    override fun onRequestPermissionsResult(code: Int, perms: Array<String>, res: IntArray) {
        super.onRequestPermissionsResult(code, perms, res)
        if (code == 11) {
            syncPermissionUi() // build 216
            if (res.isNotEmpty() && res[0] == PackageManager.PERMISSION_GRANTED) recenterOnMe()
            else toast(L.t("Without location permission the map cannot show your place", "লোকেশন অনুমতি ছাড়া ম্যাপ আপনার জায়গা দেখাতে পারবে না"))
            refreshTick()
        }
    }

    // ---- location + panel -------------------------------------------------

    /** Cheap last-known fix for the 5 s tick (no new listener each tick). */
    private fun lastKnown(): Location? {
        if (!Perm.locationOn(this)) return null
        return try {
            val m = getSystemService(LOCATION_SERVICE) as LocationManager
            var best: Location? = null
            for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)) {
                val l = m.getLastKnownLocation(p)
                if (l != null && (best == null || l.time > best.time)) best = l
            }
            best
        } catch (e: Exception) {
            null
        }
    }

    private fun refreshTick() {
        meLoc = lastKnown()
        updatePanel()
        pushMeJs()
        pushDataJs()
        updateRouteDay()
    }

    /** Switch the MapLibre style between Positron map and Esri satellite. */
    private fun toggleSat() {
        satOn = !satOn
        satBtn.text = if (satOn) "🗺 " + L.t("Map", "ম্যাপ") else "🛰 " + L.t("Satellite", "স্যাটেলাইট")
        eval("setSat(" + satOn + ");")
    }

    /** Build 216 (audit C): buttons that need location permission say
     * so and ask for it, instead of looking ready and failing. The
     * radius sliders stay usable — choosing a radius needs no
     * permission — and keep their synced values either way. */
    private fun syncPermissionUi() {
        val ok = Perm.locationOn(this)
        if (::myLocBtn.isInitialized) myLocBtn.alpha = if (ok) 1f else 0.55f
        if (::destBtn.isInitialized) destBtn.alpha = if (ok) 1f else 0.55f
    }

    private fun locationUnavailableText(): String =
        if (!Perm.locationOn(this)) {
            L.t(
                "Location permission is off — tap ◎ My place to allow it.",
                "লোকেশন অনুমতি বন্ধ — অনুমতি দিতে ◎ আমার জায়গা চাপুন।"
            )
        } else {
            L.t("Location unavailable — turn on GPS.", "অবস্থান পাওয়া যাচ্ছে না — GPS চালু করুন।")
        }

    private fun recenterOnMe() {
        if (!Perm.locationOn(this)) {
            toast(L.t("Location permission is needed for this", "এর জন্য লোকেশন অনুমতি লাগবে"))
            requestPermissions(
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
                11
            )
            return
        }
        toast(L.t("Finding your location…", "আপনার অবস্থান খোঁজা হচ্ছে…"))
        Extra.currentLocation(this) { loc ->
            if (loc == null) {
                toast(L.t("Could not get the location. Turn on GPS and try again outside.", "অবস্থান পাওয়া যায়নি। GPS চালু করে বাইরে আবার চেষ্টা করুন।"))
            } else {
                meLoc = loc
                updatePanel()
                pushMeJs()
                eval("recenter(" + loc.latitude + "," + loc.longitude + ");")
            }
        }
    }

    /** Is this place demanding protection right now? Null when location is unknown/untrusted. */
    private fun placeActive(pl: Place): Boolean? {
        val me = meLoc ?: return null
        if (System.currentTimeMillis() - me.time > 10 * 60_000L) return null
        if (me.hasAccuracy() && me.accuracy > 200f) return null
        val res = FloatArray(1)
        Location.distanceBetween(me.latitude, me.longitude, pl.lat, pl.lng, res)
        val d = res[0]
        return if (pl.mode == PLACE_MODE_OUTSIDE) d > pl.radius * 1.3f else d <= pl.radius
    }

    private fun distTo(pl: Place): Float? {
        val me = meLoc ?: return null
        val res = FloatArray(1)
        Location.distanceBetween(me.latitude, me.longitude, pl.lat, pl.lng, res)
        return res[0]
    }

    private fun staleSuffix(): String {
        val me = meLoc ?: return ""
        val ageMin = (System.currentTimeMillis() - me.time) / 60_000L
        return if (ageMin >= 5) " · " + L.t("location is ", "অবস্থান ") + L.num(ageMin.toString()) + L.t(" min old", " মিনিট পুরনো") else ""
    }

    private fun updatePanel() {
        syncPermissionUi() // build 216
        // Build 160: no ambient switch lock - only Home-given sessions.
        if (Store.isSessionProtecting(this)) {
            bannerTv.text = "🔒 " + L.t("LOCK ACTIVE — power menu is blocked", "লক সক্রিয় — পাওয়ার মেনু ব্লক")
            bannerTv.setTextColor(C.primary)
        } else if (Store.isActive(this) && Store.unlockTarget(this) != null) {
            bannerTv.text = L.t("Lock is set — it turns on by itself at the place rule", "লক দেওয়া আছে — জায়গার নিয়মে নিজে চালু হবে")
            bannerTv.setTextColor(C.warn)
        } else {
            bannerTv.text = "🔓 " + L.t("Open — places are destinations for the Home lock", "খোলা — জায়গাগুলো হোমের লকের গন্তব্য")
            bannerTv.setTextColor(C.muted)
        }

        val sel = places.find { it.id == selectedId }
        if (sel != null) {
            editBox.visibility = View.VISIBLE
            addBtn.visibility = View.GONE
            pendingBox.visibility = View.GONE
            nameTv.text = sel.name
            val d = distTo(sel)
            val active = placeActive(sel)
            distTv.text = if (d == null) {
                locationUnavailableText() // build 216
            } else {
                val where = if (active == true) {
                    if (sel.mode == PLACE_MODE_OUTSIDE) L.t("you are away — locking", "বাইরে আছো — লক চলছে") else L.t("you are inside — locking", "ভেতরে আছো — লক চলছে")
                } else {
                    if (sel.mode == PLACE_MODE_OUTSIDE) L.t("you are inside — open", "ভেতরে আছো — খোলা") else L.t("you are outside — open", "বাইরে আছো — খোলা")
                }
                L.num("${d.toInt()} " + L.t("m away", "মি দূরে")) + " · " + where + staleSuffix()
            }
            return
        }
        editBox.visibility = View.GONE
        val pla = pendingLat
        val plo = pendingLng
        if (pla != null && plo != null) {
            addBtn.visibility = View.VISIBLE
            pendingBox.visibility = View.VISIBLE
            syncPendingControls()
            nameTv.text = L.t("New place here", "এখানে নতুন জায়গা")
            val coords = L.num(String.format(java.util.Locale.US, "%.5f, %.5f", pla, plo))
            val me = meLoc
            distTv.text = if (me == null) {
                coords + " · " + locationUnavailableText() // build 216
            } else {
                val res = FloatArray(1)
                Location.distanceBetween(me.latitude, me.longitude, pla, plo, res)
                L.num("${res[0].toInt()} " + L.t("m away", "মি দূরে")) + " · " + coords + staleSuffix()
            }
        } else {
            addBtn.visibility = View.GONE
            pendingBox.visibility = View.GONE
            nameTv.text = L.t("Tap the map to add a place, or tap a marker.", "নতুন জায়গা যোগ করতে ম্যাপে চাপ দিন, বা জায়গা দেখতে মার্কারে চাপ দিন।")
            distTv.text = if (places.isEmpty()) {
                L.t("No places saved yet.", "এখনো কোনো জায়গা সেভ করা হয়নি।")
            } else {
                L.num(places.size.toString()) + " " + L.t("place(s) saved", "টি জায়গা সেভ করা আছে") + staleSuffix()
            }
        }
    }

    // ---- selection + editing ----------------------------------------------

    private fun selectPlace(id: Long) {
        val pl = places.find { it.id == id } ?: return
        selectedId = id
        pendingLat = null
        pendingLng = null
        eval("clearPending();")
        editRadius = pl.radius
        editMode = pl.mode
        syncEditControls()
        updatePanel()
        pushDataJs()
        if (editRadius > 2000) eval("fitCircle(" + pl.lat + "," + pl.lng + "," + editRadius + ");")
    }

    private fun syncEditControls() {
        radiusVal.text = L.num("$editRadius " + L.t("m", "মি."))
        seek.progress = (editRadius - 50) / 10
        val radii = intArrayOf(100, 200, 500, 1000, 5000, 10000)
        for (i in radiusChips.indices) styleChip(radiusChips[i], radii[i] == editRadius)
        for (i in modeChips.indices) styleChip(modeChips[i], i == editMode)
    }

    private fun setEditRadius(r: Int) {
        editRadius = r.coerceIn(50, 10000)
        syncEditControls()
        val id = selectedId ?: return
        val pl = places.find { it.id == id } ?: return
        eval("updateCircle(" + id + "," + editRadius + "," + (placeActive(pl) == true) + ");")
        if (editRadius > 2000) eval("fitCircle(" + pl.lat + "," + pl.lng + "," + editRadius + ");")
    }

    private fun syncPendingControls() {
        // Build 145 smooth: the value fades to the new number (same
        // setTextAnimated style as the add-place dialog); it no-ops when
        // the text is unchanged, so the 5 s tick never re-animates it.
        pendingRadiusVal.setTextAnimated(L.num("$pendingRadius " + L.t("m", "মি.")))
        pendingSeek.progress = (pendingRadius - 50) / 10
    }

    /** Build 145: radius for the pending (new) place — dragging the map
     * slider redraws the preview circle live, exactly like setEditRadius()
     * does for a selected place. Smooth: the JS bridge call is coalesced
     * (pendingRadiusJsRunnable) so rapid drag ticks never flood the
     * WebView, and the map is never re-fit while dragging. */
    private fun setPendingRadius(r: Int) {
        pendingRadius = r.coerceIn(50, 10000)
        syncPendingControls()
        if (!pendingRadiusJsQueued) {
            pendingRadiusJsQueued = true
            handler.post(pendingRadiusJsRunnable)
        }
    }

    /** Send the latest pending radius to the map now (used on drag release). */
    private fun flushPendingRadiusJs() {
        if (pendingRadiusJsQueued) {
            handler.removeCallbacks(pendingRadiusJsRunnable)
            pendingRadiusJsRunnable.run()
        }
    }

    private fun setEditMode(m: Int) {
        editMode = m
        syncEditControls()
        updatePanel()
        pushDataJs()
    }

    /** Build 171: true (with a toast) when the selected place is the
     * running session's destination - editing/deleting it mid-lock
     * would break the lock. */
    private fun sessionPlaceFrozen(pl: Place): Boolean {
        val target = Store.unlockTarget(this)
        if (Store.isActive(this) && target != null &&
            kotlin.math.abs(pl.lat - target.lat) < 0.001 &&
            kotlin.math.abs(pl.lng - target.lng) < 0.001
        ) {
            toast(L.t("This place is in use by the running lock — it can be changed after the lock ends", "এই জায়গা দিয়ে এখন লক চলছে — লক শেষ হলে বদলানো যাবে"))
            return true
        }
        return false
    }

    /** Reload fresh places and apply [edit] by id, so Settings changes
     * made while the map was open are not overwritten by a stale list. */
    private fun saveMerged(edit: (MutableList<Place>) -> Boolean): Boolean {
        val fresh = ArrayList(Extra.places(this))
        val applied = edit(fresh)
        if (!applied) {
            places = fresh
            return false
        }
        // savePlaces refuses weakening edits/deletes during a lock:
        // propagate that instead of pretending the edit saved, and
        // reload the real list so the map does not diverge.
        val saved = Extra.savePlaces(this, fresh)
        places = if (saved) fresh else ArrayList(Extra.places(this))
        return saved
    }

    private fun saveSelected() {
        val id = selectedId ?: return
        val idx = places.indexOfFirst { it.id == id }
        if (idx < 0) return
        if (sessionPlaceFrozen(places[idx])) return
        val applied = saveMerged { fresh ->
            val i = fresh.indexOfFirst { it.id == id }
            if (i >= 0) { fresh[i] = fresh[i].copy(radius = editRadius, mode = editMode); true } else false
        }
        PlaceWatcher.sync(this)
        PlaceWatcher.checkNow(this)
        if (applied) toast(L.t("Saved", "সংরক্ষণ হয়েছে"))
        else if (Store.isActive(this) || Store.isLocProtecting(this)) {
            toast(L.t("Cannot edit places while a lock is running", "লক চলাকালীন জায়গা বদলানো যাবে না"))
        } else toast(L.t("This place was deleted — nothing saved", "এই জায়গা মুছে গেছে — কিছু সংরক্ষণ হয়নি"))
        updatePanel()
        pushDataJs()
    }

    /** Saves the selected place (with any radius/mode edits) as the unlock
     * destination for the next location lock, then returns. */
    private fun setUnlockDest() {
        // Build 216: arrival at the destination cannot be detected
        // without location permission — ask instead of saving a
        // destination that can never unlock.
        if (!Perm.locationOn(this)) {
            toast(L.t("Location permission is needed for an unlock destination", "গন্তব্যের জন্য লোকেশন অনুমতি লাগবে"))
            requestPermissions(
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
                11
            )
            return
        }
        val id = selectedId ?: return
        val idx = places.indexOfFirst { it.id == id }
        if (idx < 0) return
        // Build 174: destination is frozen while a lock runs, and the
        // session place cannot be edited through this button either
        if (Store.isActive(this) || Store.isLocProtecting(this)) {
            toast(L.t("Cannot change the destination while a lock is running", "লক চলাকালীন গন্তব্য বদলানো যাবে না"))
            return
        }
        if (sessionPlaceFrozen(places[idx])) return
        // Disabled check BEFORE persisting edits: a refused destination
        // must not silently save radius/mode changes.
        val freshPlace = Extra.places(this).firstOrNull { it.id == id }
        if (freshPlace == null) {
            toast(L.t("This place was deleted — destination not set", "এই জায়গা মুছে গেছে — গন্তব্য সেট হয়নি"))
            updatePanel(); pushDataJs(); return
        }
        if (!freshPlace.enabled) {
            toast(L.t("${freshPlace.name} is switched off — turn it on first", "${freshPlace.name} বন্ধ করা আছে — আগে চালু করুন"))
            return
        }
        // persist any radius/mode edits first, so the target matches the place
        val appliedDest = saveMerged { fresh ->
            val i = fresh.indexOfFirst { it.id == id }
            if (i >= 0) { fresh[i] = fresh[i].copy(radius = editRadius, mode = editMode); true } else false
        }
        PlaceWatcher.sync(this)
        PlaceWatcher.checkNow(this)
        if (!appliedDest) {
            toast(L.t("This place was deleted — destination not set", "এই জায়গা মুছে গেছে — গন্তব্য সেট হয়নি"))
            updatePanel(); pushDataJs(); return
        }
        val pl = places.firstOrNull { it.id == id } ?: return
        // Build 173: a switched-off place cannot become the destination
        if (!pl.enabled) {
            toast(L.t("${pl.name} is switched off — turn it on first", "${pl.name} বন্ধ করা আছে — আগে চালু করুন"))
            return
        }
        Store.saveUnlockDest(this, UnlockTarget(pl.lat, pl.lng, pl.radius, pl.name))
        toast(L.t("Unlock destination set: ", "গন্তব্য সেট হয়েছে: ") + pl.name)
        finish()
    }

    private fun deleteSelected() {
        val id = selectedId ?: return
        val pl = places.find { it.id == id } ?: return
        dlg()
            .setTitle(L.t("Delete this place?", "এই জায়গা মুছবেন?"))
            .setMessage(pl.name)
            .setPositiveButton(L.t("Delete", "মুছুন")) { _, _ ->
                // a place that is locking right now cannot be deleted while you are there:
                // the watcher only clears the flag when you leave, so refuse while active
                if (sessionPlaceFrozen(pl)) return@setPositiveButton
                if (Store.isLocProtecting(this) && placeActive(pl) == true) {
                    toast(L.t("This place is locking right now — it turns off when you leave.", "এই জায়গায় এখন লক চলছে — জায়গা ছেড়ে গেলে নিজে নিজে বন্ধ হবে।"))
                    return@setPositiveButton
                }
                selectedId = null
                // removeAll returns false when the place is already gone
                // from the fresh list (deleted elsewhere): say so honestly
                // instead of silently pretending this delete did it
                val deleted = saveMerged { fresh -> fresh.removeAll { it.id == id } }
                PlaceWatcher.sync(this)
                PlaceWatcher.checkNow(this)
                if (deleted) toast(L.t("Deleted: ", "মুছে গেছে: ") + pl.name)
                else if (Store.isActive(this) || Store.isLocProtecting(this)) {
                    toast(L.t("Cannot delete places while a lock is running", "লক চলাকালীন জায়গা মোছা যাবে না"))
                } else toast(L.t("This place was already gone — nothing deleted", "এই জায়গা আগেই মুছে গেছে — কিছু মোছা হয়নি"))
                updatePanel()
                pushDataJs()
            }
            .setNegativeButton(L.t("Cancel", "বাতিল"), null)
            .show()
    }

    private fun openAddDialog(lat: Double, lng: Double) {
        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(dp(24), dp(8), dp(24), 0)
        val nameEt = edit(L.t("Place name (e.g. Office)", "জায়গার নাম (যেমন অফিস)"), false)
        box.addView(nameEt)
        box.addView(tv(L.num(String.format(java.util.Locale.US, "%.5f, %.5f", lat, lng)), 13f, C.muted), lp(MATCH, WRAP, t = dp(8)))
        // Build 171: the new place's rule is chosen here, out loud - it
        // used to silently copy the last edited place's rule.
        box.addView(tv(L.t("When to lock", "কখন লক হবে"), 13f, C.muted), lp(WRAP, WRAP, t = dp(14)))
        var newMode = PLACE_MODE_OUTSIDE
        val newModeChips = ArrayList<TextView>()
        val nmr = LinearLayout(this)
        val newModeLabels = arrayOf(L.t("While I'm here", "এখানে থাকলে"), L.t("While I'm away", "বাইরে গেলে"))
        for ((i, ml) in newModeLabels.withIndex()) {
            val ch = chip(ml, i == newMode)
            ch.setOnClickListener {
                newMode = i
                for (j in newModeChips.indices) styleChip(newModeChips[j], j == newMode)
            }
            newModeChips.add(ch)
            nmr.addView(ch, lp(0, WRAP, r = if (i < newModeLabels.size - 1) dp(8) else 0, t = dp(8), weight = 1f))
        }
        box.addView(nmr)
        val d = dlg()
            .setTitle(L.t("Save this place", "এই জায়গা সেভ করুন"))
            .setView(box)
            .setPositiveButton(L.t("Save", "সংরক্ষণ"), null)
            .setNegativeButton(L.t("Cancel", "বাতিল"), null)
            .show()
        d.positiveButton()?.setOnClickListener {
            val name = nameEt.text.toString().trim()
            if (name.isEmpty()) {
                nameEt.error = L.t("Enter a name", "নাম লিখুন")
            } else {
                val id = System.currentTimeMillis()
                // Build 145: the new place takes the radius set on the map
                // slider (pendingRadius), not the last edited place's radius.
                val pl = Place(id, name, lat, lng, pendingRadius, 0, true, newMode)
                val added = saveMerged { fresh -> if (fresh.none { it.id == id }) { fresh.add(pl); true } else false }
                if (!added) { toast(L.t("Could not save this place", "জায়গাটা সংরক্ষণ করা যায়নি")); return@setOnClickListener }
                PlaceWatcher.sync(this)
                PlaceWatcher.checkNow(this)
                pendingLat = null
                pendingLng = null
                eval("clearPending();")
                d.dismiss()
                selectPlace(id)
                toast(L.t("Saved", "সংরক্ষণ হয়েছে"))
            }
        }
    }

    // ---- JS calls -----------------------------------------------------------

    private fun eval(js: String) {
        if (pageReady) {
            try {
                web.evaluateJavascript(js, null)
            } catch (e: Exception) {
            }
        } else {
            pendingJs.add(js)
        }
    }

    private fun pushDataJs() {
        val arr = JSONArray()
        for (pl in places) {
            val o = JSONObject()
            o.put("id", pl.id)
            o.put("name", pl.name)
            o.put("lat", pl.lat)
            o.put("lng", pl.lng)
            o.put("r", pl.radius)
            o.put("active", placeActive(pl) == true)
            arr.put(o)
        }
        val sel = selectedId ?: -1L
        eval("setData($arr,$sel);")
    }

    private fun pushMeJs() {
        val me = meLoc ?: return
        eval("setMe(" + me.latitude + "," + me.longitude + ");")
    }

    /** Build 216 (audit C): route for the selected day, sent
     * incrementally — unchanged sends nothing, a grown route sends
     * only the new points (appendRoute), anything else (day switch,
     * shrunk/rewritten route) sends the full polyline once. */
    private fun pushRouteJs() {
        val day = Store.dayKey(this, routeDayOffset)
        val pts = Store.routeForDay(this, day)
        if (day == sentRouteDay && pts == sentRoutePts) return
        fun arrOf(list: List<RoutePoint>): JSONArray {
            val arr = JSONArray()
            for (pt in list) {
                val pair = JSONArray()
                pair.put(pt.lat)
                pair.put(pt.lng)
                arr.put(pair)
            }
            return arr
        }
        val grown = day == sentRouteDay && pts.size > sentRoutePts.size &&
            pts.subList(0, sentRoutePts.size) == sentRoutePts
        if (grown) {
            eval("appendRoute(" + arrOf(pts.subList(sentRoutePts.size, pts.size)) + ");")
        } else {
            eval("setRoute(" + arrOf(pts) + ");")
        }
        sentRouteDay = day
        sentRoutePts = pts
    }

    private fun stepRouteDay(delta: Int) {
        routeDayOffset = (routeDayOffset + delta).coerceIn(0, 29)
        updateRouteDay()
    }

    /** Label + polyline for the selected day's route. */
    private fun updateRouteDay() {
        val day = Store.dayKey(this, routeDayOffset) // build 216
        val distM = Store.distanceForDay(this, day)
        val distTxt = if (distM >= 1000f) {
            val km10 = (distM / 100).toInt()
            L.num("${km10 / 10}.${km10 % 10}") + " " + L.t("km", "কিমি")
        } else if (distM > 0f) {
            L.num(distM.toInt().toString()) + " " + L.t("m", "মি")
        } else {
            L.t("no route", "কোনো রুট নেই")
        }
        val label = when (routeDayOffset) {
            0 -> L.t("Today's route", "আজকের রুট")
            1 -> L.t("Yesterday's route", "গতকালের রুট")
            else -> {
                val c = java.util.Calendar.getInstance()
                c.timeInMillis = Store.realNow(this) // build 216
                c.add(java.util.Calendar.DAY_OF_YEAR, -routeDayOffset)
                L.num(c.get(java.util.Calendar.DAY_OF_MONTH).toString()) + " " + L.month(c.get(java.util.Calendar.MONTH)) + L.t("'s route", "র রুট")
            }
        }
        routeDayTv.text = "$label: $distTxt"
        pushRouteJs()
    }

    private fun pushPendingJs() {
        val la = pendingLat
        val lo = pendingLng
        if (la != null && lo != null) {
            eval("setPending(" + la + "," + lo + ");")
            // Build 145: keep the JS preview radius in sync with the slider
            eval("setPendingRadius($pendingRadius);")
        }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    // ---- the map page (MapLibre GL JS + CARTO Positron, no API key) --------

    private fun mapHtml(): String {
        val me = meLoc
        val cLat = me?.latitude ?: places.firstOrNull { it.enabled }?.lat ?: 23.8103
        val cLng = me?.longitude ?: places.firstOrNull { it.enabled }?.lng ?: 90.4125
        return """
<!DOCTYPE html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1, maximum-scale=1, user-scalable=no">
<link rel="stylesheet" href="https://unpkg.com/maplibre-gl@4.7.1/dist/maplibre-gl.css">
<script src="https://unpkg.com/maplibre-gl@4.7.1/dist/maplibre-gl.js"></script>
<style>html,body,#map{height:100%;margin:0;padding:0;background:#E8E8E8;}
.me-dot{width:18px;height:18px;border-radius:50%;background:#2563eb;border:3px solid #ffffff;box-shadow:0 0 0 2px rgba(37,99,235,.4);}
.style-sw{position:absolute;top:10px;right:10px;z-index:5;background:#ffffff;border-radius:8px;box-shadow:0 1px 5px rgba(0,0,0,.3);overflow:hidden;font-family:sans-serif;}
.style-sw button{display:block;width:100%;border:0;background:#fff;padding:8px 12px;font-size:13px;color:#333;text-align:left;}
.style-sw button.on{background:#2563eb;color:#fff;}</style></head>
<body><div id="map"></div>
<div class="style-sw"><button id="sw-map" class="on" onclick="setStyleMode('positron')">🗺 ম্যাপ</button><button id="sw-sat" onclick="setStyleMode('satellite')">🛰 স্যাটেলাইট</button><button id="sw-osm" onclick="setStyleMode('osm')">🧭 OSM</button></div>
<script>
var POSITRON='https://basemaps.cartocdn.com/gl/positron-gl-style/style.json';
var SAT_STYLE={version:8,sources:{esri:{type:'raster',tiles:['https://server.arcgisonline.com/ArcGIS/rest/services/World_Imagery/MapServer/tile/{z}/{y}/{x}'],tileSize:256,attribution:'Esri, Maxar, Earthstar Geographics'}},layers:[{id:'esri',type:'raster',source:'esri',minzoom:0,maxzoom:19}]};
var OSM_STYLE={version:8,sources:{osm:{type:'raster',tiles:['https://tile.openstreetmap.org/{z}/{x}/{y}.png'],tileSize:256,attribution:'© OpenStreetMap contributors'}},layers:[{id:'osm',type:'raster',source:'osm',minzoom:0,maxzoom:19}]};
var map=null;
// Build 225: tell the real reason apart. Offline, the MapLibre library
// script itself never arrives (maplibregl is undefined) - that is an
// internet problem, not missing WebGL, and the old message blamed
// WebGL for it. WebGL is only blamed when the library loaded but the
// phone really has no WebGL context.
function mapFail(msg){ document.getElementById('map').innerHTML='<div style="padding:24px;font-family:sans-serif;color:#333">'+msg+'</div>'; }
if(typeof maplibregl==='undefined'){
  mapFail('ম্যাপ লোড হয়নি — ইন্টারনেট নেই বা ধীর। ইন্টারনেট ঠিক করে নিচের লেখায় চাপ দিয়ে আবার চেষ্টা করুন। লক নিজে GPS-এ অফলাইনে কাজ করে।<br><br>Map could not load — no internet. Check the connection, then tap the text below to retry. The lock itself works offline on GPS.');
}else{
  var glOk=false;
  try{ var cv=document.createElement('canvas'); glOk=!!(cv.getContext('webgl2')||cv.getContext('webgl')||cv.getContext('experimental-webgl')); }catch(e){ glOk=false; }
  if(!glOk){
    mapFail('এই ফোনের WebView-এ WebGL চালু নেই — ম্যাপ দেখা যাবে না। লক নিজে GPS-এ অফলাইনে কাজ করে।');
  }else{
    try{ map=new maplibregl.Map({container:'map',style:POSITRON,center:[__LNG__,__LAT__],zoom:15}); }
    catch(e){ mapFail('ম্যাপ চালু করা যায়নি — ইন্টারনেট দেখে নিচের লেখায় চাপ দিয়ে আবার চেষ্টা করুন। লক নিজে GPS-এ অফলাইনে কাজ করে।'); }
  }
}
var placesData=[],selId=-1,mePos=null,pendingPos=null,pendingRadius=200,pendingRadiusShown=200,pendingRadiusTarget=200,pendingAnimId=null,curStyle='positron',routeData=[];
var placeMarkers=[],meMarker=null,pendingMarker=null,lastPlaceTapMs=0;
function toRad(d){return d*Math.PI/180;}
function toDeg(r){return r*180/Math.PI;}
function circlePolygon(lat,lng,radiusM){
  var pts=[],i,b,d,lat1=toRad(lat),lng1=toRad(lng);
  for(i=0;i<=64;i++){
    b=i/64*2*Math.PI; d=radiusM/6371000;
    var lat2=Math.asin(Math.sin(lat1)*Math.cos(d)+Math.cos(lat1)*Math.sin(d)*Math.cos(b));
    var lng2=lng1+Math.atan2(Math.sin(b)*Math.sin(d)*Math.cos(lat1),Math.cos(d)-Math.sin(lat1)*Math.sin(lat2));
    pts.push([toDeg(lng2),toDeg(lat2)]);
  }
  return {type:'Polygon',coordinates:[pts]};
}
function placesGeo(){
  var feats=[];
  for(var i=0;i<placesData.length;i++){
    var p=placesData[i];
    feats.push({type:'Feature',properties:{id:p.id,color:p.active?'#22c55e':'#3b82f6'},geometry:circlePolygon(p.lat,p.lng,p.r)});
  }
  return {type:'FeatureCollection',features:feats};
}
function ensurePlaceLayers(){
  if(!map.getSource('places-circles')){
    map.addSource('places-circles',{type:'geojson',data:placesGeo()});
    map.addLayer({id:'places-fill',type:'fill',source:'places-circles',paint:{'fill-color':['get','color'],'fill-opacity':0.15}});
    map.addLayer({id:'places-line',type:'line',source:'places-circles',paint:{'line-color':['get','color'],'line-width':['case',['==',['get','id'],selId],4,2]}});
  }else{
    map.getSource('places-circles').setData(placesGeo());
    if(map.getLayer('places-line')) map.setPaintProperty('places-line','line-width',['case',['==',['get','id'],selId],4,2]);
  }
}
function ensurePendingLayer(){
  if(!pendingPos) return;
  var data={type:'FeatureCollection',features:[{type:'Feature',properties:{},geometry:circlePolygon(pendingPos[0],pendingPos[1],pendingRadiusShown)}]};
  if(!map.getSource('pending-circle')){
    map.addSource('pending-circle',{type:'geojson',data:data});
    map.addLayer({id:'pending-fill',type:'fill',source:'pending-circle',paint:{'fill-color':'#FFB84D','fill-opacity':0.15}});
    map.addLayer({id:'pending-line',type:'line',source:'pending-circle',paint:{'line-color':'#FFB84D','line-width':2}});
  }else map.getSource('pending-circle').setData(data);
}
function renderAll(){
  if(!map||!map.isStyleLoaded()) return;
  ensurePlaceLayers();
  ensurePendingLayer();
  renderRoute();
  for(var i=0;i<placeMarkers.length;i++) placeMarkers[i].remove();
  placeMarkers=[];
  for(var j=0;j<placesData.length;j++){
    (function(p){
      var col=p.active?'#22c55e':'#3b82f6';
      var m=new maplibregl.Marker({color:col}).setLngLat([p.lng,p.lat]).addTo(map);
      m.getElement().addEventListener('click',function(ev){ev.stopPropagation();placeTap(p.id);});
      placeMarkers.push(m);
    })(placesData[j]);
  }
  if(pendingPos){
    if(pendingMarker) pendingMarker.setLngLat([pendingPos[1],pendingPos[0]]);
    else pendingMarker=new maplibregl.Marker({color:'#f59e0b'}).setLngLat([pendingPos[1],pendingPos[0]]).addTo(map);
  }
  if(mePos){
    if(meMarker) meMarker.setLngLat([mePos[1],mePos[0]]);
    else{var el=document.createElement('div');el.className='me-dot';meMarker=new maplibregl.Marker({element:el}).setLngLat([mePos[1],mePos[0]]).addTo(map);}
  }
}
function placeTap(id){lastPlaceTapMs=Date.now();Android.onPlaceTap(id);}
function setData(json,sid){placesData=json;selId=sid;renderAll();}
function setMe(lat,lng){mePos=[lat,lng];renderAll();}
function setPending(lat,lng){pendingPos=[lat,lng];pendingRadiusShown=pendingRadius;renderAll();}
function clearPending(){pendingPos=null;if(pendingMarker){pendingMarker.remove();pendingMarker=null;}if(map&&map.getSource('pending-circle'))map.getSource('pending-circle').setData({type:'FeatureCollection',features:[]});}
// Build 145 smooth: the preview circle eases toward the slider value
// (requestAnimationFrame, ~35% per frame) instead of snapping, and only
// the pending-circle source is redrawn — no full renderAll per tick.
function drawPendingCircle(){
  if(!map||!map.isStyleLoaded()||!pendingPos) return;
  ensurePendingLayer();
}
function pendingAnimStep(){
  pendingAnimId=null;
  var diff=pendingRadiusTarget-pendingRadiusShown;
  if(Math.abs(diff)<2){pendingRadiusShown=pendingRadiusTarget;}
  else{pendingRadiusShown+=diff*0.35;pendingAnimId=requestAnimationFrame(pendingAnimStep);}
  drawPendingCircle();
}
function setPendingRadius(r){
  pendingRadius=r;pendingRadiusTarget=r;
  if(pendingAnimId==null){
    if(window.requestAnimationFrame)pendingAnimId=requestAnimationFrame(pendingAnimStep);
    else{pendingRadiusShown=pendingRadiusTarget;drawPendingCircle();}
  }
}
function setRoute(coords){routeData=coords||[];renderRoute();}
function appendRoute(coords){if(coords&&coords.length){routeData=routeData.concat(coords);renderRoute();}}
function renderRoute(){
  if(!map||!map.isStyleLoaded()) return;
  if(routeData.length<2){ if(map.getSource('route-line')) map.getSource('route-line').setData({type:'FeatureCollection',features:[]}); return; }
  var line={type:'Feature',properties:{},geometry:{type:'LineString',coordinates:routeData.map(function(c){return [c[1],c[0]];})}};
  if(!map.getSource('route-line')){
    map.addSource('route-line',{type:'geojson',data:{type:'FeatureCollection',features:[line]}});
    map.addLayer({id:'route-line',type:'line',source:'route-line',paint:{'line-color':'#10b981','line-width':4,'line-opacity':0.9}});
  }else map.getSource('route-line').setData({type:'FeatureCollection',features:[line]});
}
function updateCircle(id,radius,active){
  for(var i=0;i<placesData.length;i++){if(placesData[i].id===id){placesData[i].r=radius;placesData[i].active=active;}}
  renderAll();
}
function recenter(lat,lng){if(map) map.flyTo({center:[lng,lat],zoom:16});}
function fitCircle(lat,lng,radius){
  if(!map) return;
  var dLat=radius/111320,dLng=radius/(111320*Math.cos(toRad(lat)));
  map.fitBounds([[lng-dLng,lat-dLat],[lng+dLng,lat+dLat]],{padding:30});
}
function setStyleMode(mode){
  curStyle=mode;
  try{ if(window.Android&&Android.onStyleChanged) Android.onStyleChanged(mode); }catch(e){}
  var b1=document.getElementById('sw-map'),b2=document.getElementById('sw-sat'),b3=document.getElementById('sw-osm');
  if(b1)b1.className=(mode==='positron')?'on':'';
  if(b2)b2.className=(mode==='satellite')?'on':'';
  if(b3)b3.className=(mode==='osm')?'on':'';
  if(!map) return;
  if(mode==='satellite') map.setStyle(SAT_STYLE);
  else if(mode==='osm') map.setStyle(OSM_STYLE);
  else map.setStyle(POSITRON);
}
function setSat(on){setStyleMode(on?'satellite':'positron');}
if(map){
  map.on('load',function(){renderAll();});
  map.on('style.load',function(){renderAll();});
  map.on('click',function(e){
    if(Date.now()-lastPlaceTapMs<500)return;
    var feats=[];
    try{if(map.getLayer('places-fill')) feats=map.queryRenderedFeatures(e.point,{layers:['places-fill']});}catch(err){}
    if(feats&&feats.length>0){placeTap(feats[0].properties.id);return;}
    Android.onMapTap(e.lngLat.lat,e.lngLat.lng);
  });
}
</script></body></html>
""".replace("__LAT__", cLat.toString()).replace("__LNG__", cLng.toString())
    }
}
