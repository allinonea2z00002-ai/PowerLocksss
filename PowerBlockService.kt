package com.powerlock.app

import android.view.accessibility.AccessibilityWindowInfo
import android.os.Build
import android.content.IntentFilter
import android.content.Context
import android.content.BroadcastReceiver
import android.widget.TextView
import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.content.pm.PackageManager // build 117: resolveDialerPkg needs it
import android.content.pm.PackageInstaller
import android.content.pm.ApplicationInfo // build 119: isSystemComponent needs it
import android.net.Uri
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.LinearLayout
import java.net.IDN
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Power menu protection engine (event driven, no polling).
 *
 * While a session is active:
 *  1. the power menu is recognised from the window event itself (class / text), with no extra IPC,
 *  2. if needed, the window content is scanned (throttled, only for system UI),
 *  3. Back is pressed immediately, then Back again and Home shortly after, so the user ends on the Home screen,
 *  4. a short "PowerLock active" shield blocks touches on the slider while the menu is closing.
 * The protection state is cached from SharedPreferences, so events do not read storage.
 * Settings / uninstall pages that show "PowerLock" are sent Home when "protect app settings" is on.
 * App block (Protection section) also runs here while a session is active: fully
 * blocked apps are covered instantly by a protection screen (with a Home button),
 * Reels-blocked apps get Back (repeated while the feed is still showing)
 * when a Reels / Shorts screen is detected, and apps with search block get
 * Back (with the typed query cleared) as soon as the user starts typing in
 * search — the keyboard still appears, and searching inside a chat or
 * channel is not blocked.
 * Home is never used for Reels: it sends YouTube Shorts into picture-in-picture
 * instead of closing it.
 * Site block also runs here: when the DNS VPN sees a query for a blocked
 * domain it broadcasts, and this service covers the screen with the block
 * screen; and when URL detection is on, the browser address bar is watched
 * directly, so a blocked site is covered even when the DNS option is off.
 * The address bar is found by view ID, with a fallback scan for URL-like
 * text in the window tree, and the check runs on text, window and content
 * changes plus once when a lock starts — so a page already open, or a
 * navigation inside an open tab, is still caught. Keyword block rides the
 * same watching: any keyword anywhere in the full URL covers the screen
 * too, and a keyword typed in ANY text field, in ANY app (browsers,
 * search, WhatsApp/Messenger/Telegram — the user's own choice: keywords
 * block wherever they are typed on the phone) does the same. Password
 * fields are never read.
 */
class PowerBlockService : AccessibilityService() {

    companion object {
        // Build 205 (audit B): crash handler installed once per process.
        @Volatile var crashCatcherInstalledStatic = false
        /** Diagnostic log: what the service sees on reels screens. Read by the
         * Protection screen's Diagnostic card. Capped at 120 lines. */
        val debugLog = mutableListOf<String>()

        /** Plain-language summary of the same scans (2 lines per scan), shown
         * in the Diagnostic card so it reads simply. Capped at 60 lines. */
        val debugSummary = mutableListOf<String>()

    }

    private val handler = Handler(Looper.getMainLooper())
    private var lastAction = 0L
    private var lastA11yAction = 0L // Build 151: Accessibility-page fast path action throttle
    // Batch 2 (item 3): per-guard, per-window scan throttles. The
    // old single timestamps were global: a content event in one
    // split-screen pane consumed the throttle and the dangerous
    // page in the OTHER pane was dropped, and a dropped last event
    // on a static page was never re-checked. Keys are
    // "guard|pkg|windowId"; a throttled drop schedules ONE bounded
    // delayed recheck of that guard on that window (see
    // guardThrottled / scheduleGuardRecheck).
    private val guardScanAt = LinkedHashMap<String, Long>()
    private val guardRecheckPending = LinkedHashMap<String, Runnable>()
    // Verification edges (item 3): a pending recheck remembers the
    // class it was scheduled with and its deadline, so a later drop
    // carrying a MORE informative class (dialog/search/accessibility)
    // upgrades the pending recheck instead of being deduped away
    // behind an earlier generic one.
    private val guardRecheckCls = HashMap<String, String>()
    private val guardRecheckAt = HashMap<String, Long>()

    @Volatile
    private var provisionalCheckRunning = false // a location check is running for the power menu

    private var overlay: View? = null
    private var overlaySub: TextView? = null
    private var overlayMsg: TextView? = null
    private var overlayAttached = false

    @Volatile
    private var active = false

    @Volatile
    private var endAt = 0L
    private var endElapsedAt = 0L
    private var startElapsedAt = 0L

    @Volatile
    private var locProtecting = false // location lock: blocked while at a saved place, no session

    @Volatile
    private var sessionLocked = true // build 159: false while a location session is only armed

    @Volatile
    private var guardOn = true

    @Volatile
    private var focusOn = false

    @Volatile
    private var focusApps: Set<String> = emptySet()

    private var lastFocusAction = 0L

    // App block (Protection section): full block + reels block + search block.
    @Volatile
    private var abOn = true

    @Volatile
    private var abFull: Set<String> = emptySet()

    @Volatile
    private var abReels: Set<String> = emptySet()

    @Volatile
    private var abMsg: Set<String> = emptySet()

    // Whitelist mode (build 116): during a lock only whitelisted apps open.
    @Volatile
    private var wlOn = false

    @Volatile
    private var wlApps: Set<String> = emptySet()

    // Cached: the home launcher and the dialer are always allowed, so the
    // user can always reach the home screen and make calls.
    private var homePkgs: Set<String>? = null
    private var dialerPkg: String? = null
    private var launchablePkgs: Set<String>? = null

    // Daily limits: foreground time per app, counted without any lock running.
    @Volatile
    private var limitMap: Map<String, Int> = emptyMap()
    private var usagePkg: String? = null
    private var usageSince = 0L
    // App whose usage slice the screen-off tick closed. Returning to
    // the same app after unlock often fires no window-state event
    // (it was foreground all along), so trackUsage never reopened
    // the slice: counting stopped for good and a static video ran
    // past its daily limit. limitTick resumes this package when the
    // screen is interactive again and it is still in front.
    private var usagePausedPkg: String? = null
    private var usageDay = ""
    private val usageToday = HashMap<String, Long>()
    private var imePkg: String? = null
    private var imeCheckedAt = 0L
    private var limitBlockActive = false // the overlay is up for a daily limit (no lock needed)
    // Build 221: which package the DAILY-LIMIT overlay is up for
    // (limitBlockActive is shared with other guards, so it alone
    // cannot tell the midnight tick what may be lowered).
    private var dailyLimitOverlayPkg: String? = null
    private var blockMsg = "" // the user's own message on the block screen


    private var lastAppBlockAction = 0L
    private var lastDebugScan = 0L
    private var lastReelsBack = 0L // cooldown after a reels Back (the close animation)
    private var lastMsgAction = 0L

    // Full-block protection screen: covers a blocked app the instant it opens.
    private var blockOverlay: View? = null
    private var blockOverlayTitle: TextView? = null
    private var blockOverlaySub: TextView? = null
    private var blockOverlayMsg: TextView? = null
    private var blockOverlayIcon: IconView? = null
    private var blockOverlayAttached = false
    // Batch 2 (item 2): overlay stack. One view, but up to two
    // entries: a persistent block (full-block app / whitelist /
    // site / daily limit) underneath and a guard block (uninstall /
    // DNS / user / install / app-info, 3 s auto-hide) on top. A
    // guard used to displace the persistent block in the single
    // slot, and its 3 s hide then uncovered a still-open blocked
    // app on a static screen with no event to re-block it. Now the
    // guard pops and the persistent entry is restored.
    private class OverlayEntry(
        val pkg: String,
        val sub: String,
        val title: String,
        val guard: Boolean,
        val limitActive: Boolean,
        val dailyLimitPkg: String?,
        val installSessionId: Int,
        // Verification edges (item 2): when this entry was shown.
        // A not-visible entry only stays valid through a short
        // launcher/SystemUI transition grace after this stamp -
        // never indefinitely over Home.
        val shownAt: Long = SystemClock.uptimeMillis()
    ) {
        // Which auto-hide this guard entry uses, so restoring
        // it from under a second guard re-arms the right timer
        // (item 2, two guards stack).
        var hideKind: String = "plain"
    }
    private val overlayStack = ArrayList<OverlayEntry>()
    // Batch 2 (item 8): Play Store session the top guard overlay is
    // holding for, and abandon throttling for that session.
    private var installSessionOverlayId = -1
    // Verification edges (item 8): abandon throttling is PER
    // session - one shared last-id let alternating sessions
    // defeat the 3 s spacing, and only the first of several
    // staged sessions was ever abandoned.
    private val sessionAbandonAt = HashMap<Int, Long>()
    // Batch 2 re-verify (item 8): Play sessions whose overlay
    // was popped as stale/unchanged, by session id -> updated
    // stamp at pop time. The same unchanged session must not
    // re-block in a 30 s pop/re-block cycle forever; if its
    // stamp advances (download resumed) it blocks again.
    private val sessionStaleSuppressed = HashMap<Int, Long>()
    // Final batch-2 edges: API 26-28 SessionInfo has no timestamp.
    // First-seen wall time per session id stands in for it (bounded,
    // in-memory only), and stale suppression expires so an unchanged
    // old-API session is re-checked instead of suppressed forever.
    private val sessionFirstSeenAt = HashMap<Int, Long>()
    private val sessionStaleSuppressedAt = HashMap<Int, Long>()
    private var installSessionOverlaySince = 0L
    private var installSessionSeenUpdated = -1L
    private var installSessionStaleChecks = 0
    // Verification edges (item 2): bounded re-attach retries when
    // the system detaches the block view or an attach fails on a
    // static screen (no event would ever re-show it).
    private var detachRetryAttempts = 0
    private val detachRetryRunnable = Runnable {
        try { maybeRestoreDetachedOverlay() } catch (_: Exception) { }
    }
    private var blockedPkg: String? = null
    private var lastBlockPkg: String? = null
    private var lastBlockAt = 0L
    private var lastHomeFallbackAt = 0L // throttles the HOME fallback on add failure
    private val appLabelCache = HashMap<String, String>()

    // Site block (URL detection + DNS-block overlay): the accessibility side
    // of the site block. Works during a lock even when the DNS/VPN option is
    // off — it reads the browser address bar, not the network.
    @Volatile
    private var siteUrlOn = false
    // Keyword block (third site-block option): any keyword anywhere in the
    // address-bar URL blocks the site. Independent of the URL-detection
    // switch — it rides the same address-bar watching.
    @Volatile
    private var siteKwOn = false
    private var lastCheckedKwUrl = ""
    private var lastForegroundPkg: String? = null
    private var lastUrlCheckAt = 0L
    private var lastCheckedUrl = ""
    private var lastSiteOverlayAt = 0L
    private var lastSiteOverlayDomain = ""
    // Uninstall protection: apps whose uninstall dialog is blocked instantly,
    // lock or no lock. Labels are cached and rebuilt when the list changes,
    // or when the cache is older than 60 s (build 153).
    private var uninstallProtectPkgs: Set<String> = emptySet()
    private var uninstallProtectLabels: Map<String, String> = emptyMap()
    // Build 153: when the label cache was built. A lookup that failed at
    // build time (app not installed yet, or mid-update) used to stay wrong
    // forever — the set never changed, so the cache never rebuilt.
    private var uninstallProtectLabelsBuiltAt = 0L
    private var lastUninstallBlock = 0L
    // Build 245 (phone report): launcher long-press on the PowerLock
    // icon -> Uninstall, fast, during a lock, succeeded. The menu
    // sheet names no app (icon + items only) and the confirm dialog
    // is generic, so neither old gate could name the target. Stamp
    // the long-press on our own icon; a launcher Uninstall item /
    // drag zone / generic confirm shortly after is ours.
    private var lastOwnIconLongPressAt = 0L
    // Build 246 (user: add the early block to the App info route
    // too): stamp a long-press on ANY protected icon, not only
    // our own, so an "App info" tap in that menu (Settings page
    // with Uninstall / Force stop / Clear storage) fast-blocks
    // exactly like the Uninstall item does.
    private var lastProtectedIconLongPressAt = 0L
    private var lastProtectedIconLongPressPkg: String? = null
    // Play Store uninstall (build 92, the user's text trick): remember which
    // protected app's Store page was open, so the generic "Uninstall this
    // app?" dialog — which names no app — can still be blocked.
    private var lastPlayStoreProtectedPkg: String? = null
    private var lastPlayStoreProtectedAt = 0L
    // DNS change block (build 108): the phone's Private DNS is the Kahf
    // Guard filter — changing it would bypass the website block. Always-on,
    // like uninstall protection (no lock needed). Toggle: "dns_guard".
    private var dnsGuardOn = true
    private var lastDnsBlock = 0L
    private var userGuardOn = true
    private var lastUserBlock = 0L
    // New-app install block (build 120): during a lock, a new app cannot be
    // installed and PowerLock itself cannot be updated — updating it mid-lock
    // would remove the lock. Lock-gated (only fires while protecting()).
    private var installGuardOn = true
    private var lastInstallBlock = 0L
    // Build 242: first-seen time of an unidentified installer
    // window while the install allowlist is non-empty. The
    // fail-closed block waits out a short grace (rescans at
    // ~200/500/1000 ms) so an allowlisted app's title can load
    // and be recognised before the block + Back closes the
    // installer (NetSpeed still blocked on Build 241).
    private val installGraceFirstSeen = HashMap<String, Long>()
    // Build 239: normalised installed-app label -> package, only
    // when the label is unique. Lets a sideload UPDATE screen be
    // recognised before any session exists (the session is only
    // staged after the Install/Update tap commits, so the old
    // session-only identification blocked every sideload update).
    private var installedLabelPkgs: Map<String, String> = emptyMap()
    private var installedLabelPkgsBuiltAt = 0L
    // Build 222 (A1): background Play Store session check throttle +
    // per-session re-block spacing (abandon may be refused).
    private var lastBgInstallCheck = 0L
    // App-info guard (build 141): during a lock, the Settings App info
    // page for PowerLock itself must not be reachable — its Clear storage /
    // Clear cache / Force stop buttons would wipe the session or kill the
    // service. Lock-gated (only fires while protecting()); the uninstall
    // dialog is already covered by onUninstallAttempt.
    private var lastAppInfoBlock = 0L
    @Volatile
    private var urlCheckRunning = false
    private var siteReceiverOn = false
    // Lock-start detection: readState() runs on every lock-pref write, so
    // these track the false→true transition — only a new lock start scans
    // the foreground browser at once (a page already open before the lock
    // must still be caught; no navigation event fires for it).
    private var lastLockActive = false
    private var lastLockStart = 0L
    private var lastSessionLocked = true
    // Batch 1 (build 229): full-rescan transition tracking. A lock
    // engaging (armed -> protecting, location-only engaging, a new
    // session replacing an expired one), an armed session beginning,
    // the service re-binding, or a guard being strengthened while a
    // page is already open all fire no window event for that page,
    // so each transition rescans every visible window (see
    // rescanForegroundNow). Initial values are "off", so the first
    // readState after a re-bind always rescans once.
    private var lastProtectingState = false
    private var lastArmedState = false
    private var lastSiteListKey: String? = null
    private var lastSiteUrlOnState = false
    private var lastSiteKwOnState = false
    private var lastGuardOnState = false
    private var lastInstallGuardOnState = false
    private var lastDnsGuardOnState = false
    private var lastUserGuardOnState = false
    private var lastWindowsChangedRescan = 0L
    private val rescanRunnable = Runnable { rescanForegroundNow() }
    // Keyword block on typing: typed text is checked INSTANTLY on
    // every keystroke — no debounce, no throttle. The match is an
    // Aho-Corasick scan over the built-in + custom keywords (linear in
    // the text, microseconds), so checking per keystroke is cheap and
    // the block fires the moment the typed text first contains a
    // keyword. Only the last checked text is kept, so the same text is
    // not re-checked while the block screen is up; the key resets when
    // the screen hides, so returning to the same text re-checks and
    // re-blocks. The typed text itself is never logged; it is held
    // in memory only for a bounded recheck while the keyword list
    // is still loading (build 190, see scheduleTypedKwRecheck).
    private var lastCheckedTypedKw = ""

    // Build 190: bounded pending rechecks. A check skipped only because
    // the keyword list was still loading, or because the URL check was
    // throttled / already running, used to be dropped for good (the
    // dedup key was already set, or no later event ever came). One
    // pending recheck per kind is kept and re-run via the handler a
    // bounded number of times; a newer pending replaces the older one.
    // The typed text is held in memory only until its recheck runs or
    // gives up, and is never logged.
    // Batch 2 re-verify (item 3): pending rechecks are PER KEY
    // (package + text/URL, visible-scan per package), not one
    // global slot - a second pane/package used to replace the
    // first pending recheck, and its static page was never
    // re-checked. Each map is capped (eldest dropped).
    private val pendingTypedKw = LinkedHashMap<String, Runnable>()
    private val pendingVisibleKw = LinkedHashMap<String, Runnable>()
    // Per-package give-up stamps: one package exhausting its
    // cycles must not suppress another package's recheck.
    private val visibleKwGiveUpAt = HashMap<String, Long>()
    private val pendingKwUrl = LinkedHashMap<String, Runnable>()
    private val pendingUrl = LinkedHashMap<String, Runnable>()

    /** Cap a pending-recheck map: drop the eldest entries
     *  (callbacks removed) so it can never grow without bound. */
    private fun capPending(map: LinkedHashMap<String, Runnable>, cap: Int = 16) {
        while (map.size >= cap) {
            val eldest = map.keys.firstOrNull() ?: break
            map.remove(eldest)?.let { handler.removeCallbacks(it) }
        }
    }

    /** Fallback browser packages: the well-known browsers, kept so URL
     * detection still works on a device where the dynamic query below
     * returns nothing (some firmwares filter the query). The real
     * watched set is discovered at runtime — see [discoveredBrowsers]
     * — so ANY browser installed on the phone is covered, not just the
     * names listed here. */
    private val knownBrowsers = setOf(
        "com.android.chrome", "com.chrome.beta", "com.chrome.dev",
        "com.chrome.canary", "org.chromium.chrome",
        "org.mozilla.firefox",
        "com.sec.android.app.sbrowser", "com.microsoft.emmx",
        "com.brave.browser", "com.opera.browser", "com.opera.mini.native",
        "com.duckduckgo.mobile.android", "com.vivaldi.browser",
        "com.kiwibrowser.browser", "com.UCMobile.intl",
        "mark.via.gp", "mark.via"
    )

    /** Browsers discovered on THIS phone: every installed app that can
     * open a web link (ACTION_VIEW for http/https), found with
     * PackageManager. Cached — the query is IPC, so it runs only on
     * service start and when a lock starts, never on an accessibility
     * event. The manifest's <queries> entry for VIEW http/https is what
     * lets the query see user-installed browsers on Android 11+;
     * without it the system would filter the results. */
    @Volatile
    private var discoveredBrowsers: Set<String> = emptySet()

    /** True when [pkg] is a browser on this phone: found by the runtime
     * query, or a known browser as fallback. */
    private fun isBrowser(pkg: String?): Boolean {
        if (pkg == null) return false
        return discoveredBrowsers.contains(pkg) || knownBrowsers.contains(pkg)
    }

    /** (Re)discover the browsers installed on this phone. Cheap enough
     * to run on service start and on lock start; never called from an
     * accessibility event. The set is only replaced when the query
     * returns something, so a failed query can never turn detection
     * off — the previous set (and the known-browser fallback) stay. */
    private fun refreshBrowsers() {
        try {
            val pm = packageManager
            val found = HashSet<String>()
            for (scheme in listOf("http", "https")) {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse("$scheme://www.example.com"))
                try {
                    for (ri in pm.queryIntentActivities(intent, 0)) {
                        val p = ri.activityInfo?.packageName ?: continue
                        if (p != packageName) found.add(p)
                    }
                } catch (ex: Exception) {
                    Log.e(TAG, "browser query ($scheme) failed", ex)
                }
            }
            if (found.isNotEmpty()) discoveredBrowsers = found
        } catch (ex: Exception) {
            Log.e(TAG, "browser discovery failed", ex)
        }
    }

    /** Address-bar view IDs (full "package:id/name" form). Chromium-based
     * browsers share the "url_bar" ID. Browser updates can rename these —
     * the fallback tree scan below covers a missed ID, and a missed ID
     * only means no URL detection, never a crash. */
    private val addressBarIds = setOf(
        "com.android.chrome:id/url_bar",
        "com.android.chrome:id/search_box",
        "com.chrome.beta:id/url_bar", "com.chrome.dev:id/url_bar",
        "com.chrome.canary:id/url_bar", "org.chromium.chrome:id/url_bar",
        "org.mozilla.firefox:id/mozac_browser_toolbar_url_view",
        "org.mozilla.firefox:id/url_bar_title",
        "com.sec.android.app.sbrowser:id/location_bar_edit_text",
        "com.sec.android.app.sbrowser:id/url_bar",
        "com.microsoft.emmx:id/url_bar",
        "com.microsoft.emmx:id/search_box",
        "com.brave.browser:id/url_bar",
        "com.vivaldi.browser:id/url_bar",
        "com.kiwibrowser.browser:id/url_bar",
        "com.duckduckgo.mobile.android:id/omnibarTextInput"
    )

    /** The VPN saw a DNS query for a blocked domain: cover the screen. */
    private val siteBlockedReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) {
            try {
                val domain = i?.getStringExtra(SiteBlockService.EXTRA_BLOCKED_DOMAIN) ?: return
                onSiteBlocked(domain, lastForegroundPkg)
            } catch (ex: Exception) {
                Log.e(TAG, "site-blocked receiver failed", ex)
            }
        }
    }


    // Tab labels that mean a Reels / Shorts / Status feed is showing when selected.
    private val reelsTabMarkers = listOf(
        "Reels", "Shorts", "রিলস", "শর্টস", "Spotlight", "For You", "Following", "Updates"
    )
    private val reelsMarkersLower = listOf(
        "reels", "shorts", "রিলস", "শর্টস", "spotlight", "for you", "following", "updates"
    )

    private var lastKeepAliveCheck = 0L // throttles the revive check (once per 30s)

    // English + Bengali: the phone's system language decides the menu text.
    // Build 115: "Restart" / "রিস্টার্ট" REMOVED as standalone triggers —
    // the word appears in ordinary UI text (even in this app's own Settings
    // note: "ফোর্স রিস্টার্ট"), and scanWindows(true) searches every window,
    // so a SystemUI event fired the power block while the user was just
    // scrolling Settings, without ever pressing power. The menu is still
    // caught by its power-off slider/button text, which ordinary text
    // never contains.
    private val triggers = listOf(
        "Swipe to power off", "Swipe to restart", "Swipe for SOS",
        "Power off",
        "পাওয়ার বন্ধ", "পাওয়ার অফ", "বন্ধ করতে সোয়াইপ"
    )
    private val triggersLower = triggers.map { it.lowercase() }

    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> readState() }
    // Build 226 (batch 4): overlay hide-timer generations. Every
    // showBlockOverlay()/showOverlay() bumps its generation and
    // cancels pending auto-hide timers, and a timer only hides the
    // overlay if its generation is still current. Before, a guard
    // overlay's 3 s auto-hide (uninstall/DNS/install/...) stayed
    // armed when a persistent block (blocked app/site) replaced it
    // within those 3 s, and then hid the persistent block screen
    // while the blocked app was still in front - on a static screen
    // no new accessibility event re-showed it, so the block was gone.
    private var blockOverlayGen = 0
    private var blockHideScheduledGen = -1
    private var shieldGen = 0
    private var shieldHideScheduledGen = -1
    private val hideTask = Runnable {
        if (shieldHideScheduledGen == shieldGen) {
            // Batch 2 (item 2): rescan before the shield hides - a
            // power menu still up on a static screen re-blocks
            // (new shield generation + Back) instead of being
            // uncovered by the 1.4 s timer.
            if (protecting() && scanWindows(true)) {
                block()
            } else {
                hideOverlay()
            }
        }
    }
    private val backAgain = Runnable { try { if (protecting()) performGlobalAction(GLOBAL_ACTION_BACK) } catch (_: Exception) { } }
    private val backAgain2 = Runnable { try { if (protecting()) performGlobalAction(GLOBAL_ACTION_BACK) } catch (_: Exception) { } }
    // Uninstall block: Back is pressed at once (0 ms, build 152 — was 300 ms
    // after the screen; a fast Uninstall tap beat that single delayed Back)
    // and repeated every 100 ms while the dialog is still there, so the tap
    // can never win. No protecting() gate — the uninstall block works with
    // no lock, like the block screen itself. Each Runnable is try-caught: a
    // throw here runs on the main thread and would crash the whole service
    // process (Android then shows "This service is malfunctioning").
    private val uninstallBack = Runnable { try { performGlobalAction(GLOBAL_ACTION_BACK) } catch (_: Exception) { } }
    // Build 152 fast-Back loop: while the protected app's uninstall dialog
    // is still on screen, press Back again every 100 ms (cap 50 tries /
    // 5 s). Stops the moment the dialog is gone — the Store page behind it
    // also names the label, so the check looks for the DIALOG itself (see
    // isUninstallDialogShowing), never the bare label. Anonymous object
    // form (not a lambda): the re-post uses `this` — a lambda that posts
    // its own val name fails to compile ("recursive problem", run #125;
    // "must be initialized", run #126).
    private var uninstallBackTries = 0
    private var uninstallBackDeadline = 0L
    private val uninstallBackRepeat = object : Runnable {
        override fun run() {
            try {
                val labels = uninstallProtectLabels()
                // Batch 1 (item 13): Back only into the pane that
                // holds the dialog; a dialog in the non-focused
                // split pane gets Home, never Back into the
                // innocent focused pane.
                val dialogState = if (labels.isEmpty()) -1
                    else uninstallDialogFocusState(labels)
                if (dialogState >= 0 && uninstallBackTries < 50 &&
                    SystemClock.uptimeMillis() < uninstallBackDeadline
                ) {
                    uninstallBackTries++
                    if (dialogState == 0) {
                        performGlobalAction(GLOBAL_ACTION_HOME)
                    } else {
                        performGlobalAction(GLOBAL_ACTION_BACK)
                    }
                    handler.postDelayed(this, 100)
                }
                // Dialog gone (or cap reached): stop. The block screen is taken
                // down by uninstallOverlayHideChecked, not here.
            } catch (_: Exception) { }
        }
    }
    // Build 152 checked auto-hide: the block screen must NOT hide after 3 s
    // while the dialog is still up (the old plain 3 s hide did exactly that,
    // leaving the dialog open and tappable). At 3 s, if the dialog is still
    // there, keep the screen and check again in 500 ms; hide once it is
    // gone, or after 10 s at the latest (the screen must never stay
    // attached indefinitely — see the note above uninstallOverlayHide).
    // Anonymous object form, same reason as uninstallBackRepeat: the
    // re-post uses `this` (lambda self-reference fails, runs #125/#126).
    private var uninstallHideDeadline = 0L
    private val uninstallOverlayHideChecked = object : Runnable {
        override fun run() {
            // build 226: a newer overlay superseded this timer - the
            // screen now up is not the uninstall one, never hide it
            if (blockHideScheduledGen != blockOverlayGen) return
            try {
                val labels = uninstallProtectLabels()
                val stillThere = labels.isNotEmpty() && isUninstallDialogShowing(labels)
                if (stillThere && SystemClock.uptimeMillis() < uninstallHideDeadline) {
                    handler.postDelayed(this, 500)
                } else if (stillThere) {
                    // Batch 2 (item 2): deadline reached but the
                    // dialog is still up on a static screen -
                    // hiding now would leave it tappable with no
                    // event to re-block. Rescan BEFORE hiding: the
                    // uninstall guard re-blocks (new generation +
                    // new checked hide) and this timer dies by
                    // generation. Only if the rescan does not
                    // re-block does the guard pop.
                    val gen = blockOverlayGen
                    rescanForegroundNow()
                    if (blockOverlayGen == gen) popGuardOverlay()
                } else {
                    popGuardOverlay()
                }
            } catch (_: Exception) {
                try { popGuardOverlay() } catch (_: Exception) { }
            }
        }
    }
    private val dnsBack = Runnable { try { performGlobalAction(GLOBAL_ACTION_BACK) } catch (_: Exception) { } }
    private val userBack = Runnable { try { performGlobalAction(GLOBAL_ACTION_BACK) } catch (_: Exception) { } }
    private val installBack = Runnable { try { performGlobalAction(GLOBAL_ACTION_BACK) } catch (_: Exception) { } }
    private val appInfoBack = Runnable { try { performGlobalAction(GLOBAL_ACTION_BACK) } catch (_: Exception) { } }
    // Build 107 "not working" fix (1 of 3): the uninstall block screen
    // auto-hides after 3 s. The screen is a WindowManager overlay, and
    // when Vivo force-stops the app on a Recents swipe the process dies
    // abruptly (no onDestroy, no cleanup) with the overlay still attached
    // — Android then marks the service "malfunctioning" and the app's
    // work stops. A 3 s auto-hide means the overlay is never attached
    // for long, so there is normally nothing to leak when the app is
    // swiped away.
    private val uninstallOverlayHide = Runnable {
        // build 226: only hide the overlay this timer was armed for
        if (blockHideScheduledGen == blockOverlayGen) {
            try {
                // Batch 2 (item 2): rescan BEFORE the 3 s hide. A
                // guard page that is still open on a static screen
                // (Back failed, split pane, dialog pre-opened)
                // re-blocks during the rescan - new generation, new
                // hide timer - and this timer then does nothing.
                // If nothing re-blocks, pop only the guard entry:
                // a persistent block underneath is restored, never
                // uncovered by a guard timer.
                val gen = blockOverlayGen
                rescanForegroundNow()
                if (blockOverlayGen == gen) popGuardOverlay()
            } catch (_: Exception) {
                try { popGuardOverlay() } catch (_: Exception) { }
            }
        }
    }

    /** Batch 2 (item 8): checked hide for a Play Store install
     *  session block. The overlay stays while the blocked session
     *  still exists (abandon may be refused and the download may
     *  still be running): every 3 s the session list is re-read,
     *  abandon is retried (throttled inside), and only when the
     *  session is gone - or the lock/guard ended, or the target
     *  became an allowed update/allowlisted - does the guard pop,
     *  followed by a rescan so a static Store/installer page or a
     *  newly staged session is re-checked at once. Generation-
     *  guarded like the other hide timers. */
    private val installSessionHideChecked = object : Runnable {
        override fun run() {
            if (blockHideScheduledGen != blockOverlayGen) return
            try {
                val sessionId = installSessionOverlayId
                if (sessionId < 0 || !installGuardOn || !protectingOrArmed()) {
                    installSessionOverlayId = -1
                    popGuardOverlay()
                    return
                }
                // Abandon EVERY abandonable session, not only
                // the one this overlay is holding for (item 8).
                val allSessions = installSessions()
                    .filter { playSessionAbandonable(it) }
                for (other in allSessions) abandonPlaySession(other)
                val sessions = allSessions
                    .filter { playSessionBlockable(it) }
                val session = sessions.firstOrNull {
                    it.sessionId == sessionId
                }
                if (session == null) {
                    installSessionOverlayId = -1
                    popGuardOverlay()
                    scheduleRescanForeground()
                    return
                }
                // Verification edges (item 8): freshness/trap. A
                // session that is no longer fresh AND whose
                // updated stamp has stopped advancing (paused /
                // abandoned download, abandon refused) must not
                // hold the block screen forever. After ~30 s up
                // with 3 unchanged stale checks, pop and re-check
                // in 30 s instead - abandon keeps being retried
                // on every session check, and a session that
                // starts moving again re-blocks at once. A fresh
                // or advancing session keeps the screen, however
                // long the download takes.
                val updated = sessionUpdatedMillis(session)
                if (updated != installSessionSeenUpdated) {
                    installSessionSeenUpdated = updated
                    installSessionStaleChecks = 0
                } else if (!installSessionFresh(session)) {
                    installSessionStaleChecks++
                } else {
                    installSessionStaleChecks = 0
                }
                if (installSessionStaleChecks >= 3 &&
                    SystemClock.uptimeMillis() -
                        installSessionOverlaySince >= 30_000
                ) {
                    // Suppress THIS unchanged session: the old
                    // 30 s recheck re-blocked it, popped again,
                    // and cycled the overlay forever (item 8).
                    // Abandon keeps being retried by every
                    // session check; a stamp advance un-suppresses.
                    sessionStaleSuppressed[sessionId] = updated
                    sessionStaleSuppressedAt[sessionId] =
                        SystemClock.uptimeMillis()
                    if (sessionStaleSuppressed.size > 64) {
                        sessionStaleSuppressed.clear()
                        sessionStaleSuppressed[sessionId] = updated
                        sessionStaleSuppressedAt[sessionId] =
                            SystemClock.uptimeMillis()
                    }
                    installSessionOverlayId = -1
                    installSessionStaleChecks = 0
                    popGuardOverlay()
                    return
                }
                // still staged: keep the screen, check again in 3 s
                handler.postDelayed(this, 3000)
            } catch (_: Exception) {
                try { popGuardOverlay() } catch (_: Exception) { }
            }
        }
    }

    private fun sessionUpdatedMillis(
        s: PackageInstaller.SessionInfo
    ): Long {
        return try {
            when {
                Build.VERSION.SDK_INT >= 30 ->
                    maxOf(s.createdMillis, s.updatedMillis)
                Build.VERSION.SDK_INT >= 29 -> s.updatedMillis
                else -> {
                    val seen = sessionFirstSeenAt[s.sessionId]
                    if (seen != null) seen else {
                        if (sessionFirstSeenAt.size > 64) {
                            sessionFirstSeenAt.clear()
                        }
                        val nowWall = Store.realNow(this)
                        sessionFirstSeenAt[s.sessionId] = nowWall
                        nowWall
                    }
                }
            }
        } catch (_: Exception) {
            0L
        }
    }

    /** Batch 2 (item 8): arm the session-checked hide (call AFTER
     *  showBlockOverlay for a Play Store session block). */
    private fun scheduleInstallSessionHideChecked(sessionId: Int) {
        overlayStack.lastOrNull()?.let {
            if (it.guard) it.hideKind = "session"
        }
        if (installSessionOverlayId != sessionId) {
            installSessionOverlaySince = SystemClock.uptimeMillis()
            installSessionSeenUpdated = -1L
            installSessionStaleChecks = 0
        }
        installSessionOverlayId = sessionId
        blockHideScheduledGen = blockOverlayGen
        handler.removeCallbacks(uninstallOverlayHide)
        handler.removeCallbacks(uninstallOverlayHideChecked)
        handler.removeCallbacks(installSessionHideChecked)
        handler.postDelayed(installSessionHideChecked, 3000)
    }

    /** Build 226: arm the plain 3 s guard-overlay auto-hide for the
     * overlay generation currently up (call AFTER showBlockOverlay). */
    private fun scheduleBlockOverlayHide() {
        overlayStack.lastOrNull()?.let {
            if (it.guard) it.hideKind = "plain"
        }
        installSessionOverlayId = -1
        blockHideScheduledGen = blockOverlayGen
        handler.removeCallbacks(uninstallOverlayHide)
        handler.removeCallbacks(uninstallOverlayHideChecked)
        handler.removeCallbacks(installSessionHideChecked)
        handler.postDelayed(uninstallOverlayHide, 3000)
    }

    /** Build 226: arm the checked 3 s uninstall auto-hide, same rule. */
    private fun scheduleBlockOverlayHideChecked() {
        overlayStack.lastOrNull()?.let {
            if (it.guard) it.hideKind = "checked"
        }
        installSessionOverlayId = -1
        blockHideScheduledGen = blockOverlayGen
        handler.removeCallbacks(uninstallOverlayHide)
        handler.removeCallbacks(uninstallOverlayHideChecked)
        handler.removeCallbacks(installSessionHideChecked)
        handler.postDelayed(uninstallOverlayHideChecked, 3000)
    }

    // ---------- Batch 2 (item 3): per-window throttle + recheck ----------

    /** Window id a guard scan belongs to: the override root's
     *  window on a rescan, else the event's window. -1 = unknown
     *  (throttle then keys on package alone, as before). */
    private fun guardWindowId(
        e: AccessibilityEvent, rootOverride: AccessibilityNodeInfo?
    ): Int {
        if (rootOverride != null) return rootWindowId(rootOverride)
        return eventWindowId(e)
    }

    /** AccessibilityEvent.windowId / node windowId exist only on
     *  API 30+; minSdk is 26, and on API 26-29 touching them
     *  throws NoSuchMethodError - an Error, NOT an Exception, so
     *  the old catch (Exception) could not save the service.
     *  SDK-gate first, catch Throwable as belt and braces. */
    private fun eventWindowId(e: AccessibilityEvent): Int {
        if (Build.VERSION.SDK_INT < 30) return -1
        return try { e.windowId } catch (_: Throwable) { -1 }
    }

    /** Stamp a guard scan for [pkg]/[windowId] without throttling
     *  (window-state events always scan at once, but the content
     *  burst right after them is still throttled per window). */
    private fun stampGuardScan(guard: String, pkg: String, windowId: Int) {
        val now = SystemClock.uptimeMillis()
        pruneGuardScanAt(now)
        guardScanAt["$guard|$pkg|$windowId"] = now
    }

    /** Verification edges (item 3): the throttle map is pruned on
     *  every stamp/scan path (the force path and stamp path used
     *  to grow it without bound), and hard-capped. */
    private fun pruneGuardScanAt(now: Long) {
        if (guardScanAt.size <= 200) return
        val it = guardScanAt.entries.iterator()
        while (it.hasNext()) {
            if (now - it.next().value > 10000) it.remove()
        }
        while (guardScanAt.size > 200) {
            val first = guardScanAt.keys.firstOrNull() ?: break
            guardScanAt.remove(first)
        }
    }

    /** True when this scan is throttled away for THIS window.
     *  A drop is never final: one bounded delayed recheck of the
     *  same guard on the same window is scheduled for just after
     *  the throttle expires, so the last event on a static page
     *  is still checked. A pending recheck is not postponed by
     *  later drops, so a content-event storm cannot push the
     *  recheck out forever. [force] (the recheck itself, rescan
     *  passes) always scans and re-stamps. */
    private fun guardThrottled(
        guard: String, pkg: String, windowId: Int, intervalMs: Long,
        force: Boolean, cls: String = ""
    ): Boolean {
        val key = "$guard|$pkg|$windowId"
        val now = SystemClock.uptimeMillis()
        if (force) {
            pruneGuardScanAt(now)
            guardScanAt[key] = now
            return false
        }
        val last = guardScanAt[key] ?: 0L
        if (now - last < intervalMs) {
            scheduleGuardRecheck(guard, pkg, windowId, intervalMs - (now - last) + 20, cls)
            return true
        }
        pruneGuardScanAt(now)
        guardScanAt[key] = now
        return false
    }

    /** Schedule the one pending recheck for a guard+window.
     *  Verification edges (item 3): a later drop whose class is
     *  more informative (dialog / search / accessibility) UPGRADES
     *  a pending generic recheck - the old dedup kept the first
     *  class, so a dialog recheck could run as a plain page (or a
     *  search list lose its exemption) and misjudge the screen.
     *  The upgraded recheck keeps the earlier of the two deadlines.
     *  The pending map is capped: the eldest pending recheck is
     *  dropped rather than growing without bound. */
    private fun scheduleGuardRecheck(
        guard: String, pkg: String, windowId: Int, delayMs: Long, cls: String = ""
    ) {
        val key = "$guard|$pkg|$windowId"
        val now = SystemClock.uptimeMillis()
        // Cap must cover the 5 s background-session throttle
        // (+50 ms) and the 3.2 s visible-under-guard recheck;
        // a 3 s cap fired both early and lost their spacing.
        val delay = delayMs.coerceIn(20, 6000)
        val existing = guardRecheckPending[key]
        if (existing != null) {
            val oldCls = guardRecheckCls[key] ?: ""
            // Rank classes: dialog/accessibility outrank search.
            // A later search class must never downgrade a pending
            // dialog recheck into a search-list exemption.
            fun clsRank(c: String): Int = when {
                c.contains("dialog", ignoreCase = true) ||
                    c.contains("accessibility", ignoreCase = true) -> 3
                c.contains("search", ignoreCase = true) -> 2
                c.isNotEmpty() -> 1
                else -> 0
            }
            val upgrades = cls.isNotEmpty() && cls != oldCls &&
                clsRank(cls) > clsRank(oldCls)
            if (!upgrades) return
            handler.removeCallbacks(existing)
            val remaining = ((guardRecheckAt[key] ?: now) - now)
                .coerceIn(20, 6000)
            postGuardRecheck(key, guard, pkg, windowId,
                minOf(remaining, delay), cls)
            return
        }
        while (guardRecheckPending.size >= 64) {
            val eldest = guardRecheckPending.keys.firstOrNull() ?: break
            guardRecheckPending.remove(eldest)?.let {
                handler.removeCallbacks(it)
            }
            guardRecheckCls.remove(eldest)
            guardRecheckAt.remove(eldest)
        }
        postGuardRecheck(key, guard, pkg, windowId, delay, cls)
    }

    private fun postGuardRecheck(
        key: String, guard: String, pkg: String, windowId: Int,
        delayMs: Long, cls: String
    ) {
        val runnable = Runnable {
            guardRecheckPending.remove(key)
            guardRecheckCls.remove(key)
            guardRecheckAt.remove(key)
            try {
                runGuardRecheck(guard, pkg, windowId, cls)
            } catch (ex: Exception) {
                Log.e(TAG, "guard recheck failed", ex)
            }
        }
        guardRecheckPending[key] = runnable
        guardRecheckCls[key] = cls
        guardRecheckAt[key] = SystemClock.uptimeMillis() + delayMs
        handler.postDelayed(runnable, delayMs)
    }

    /** Root of [windowId] if it is still that package's window,
     *  else (unknown id) the first window of [pkg]. Null when the
     *  window is gone - the page left, nothing to re-check.
     *  Caller recycles. */
    private fun windowRootByIdOrPkg(
        windowId: Int, pkg: String
    ): AccessibilityNodeInfo? {
        try {
            for (w in windows ?: emptyList()) {
                var wr: AccessibilityNodeInfo? = null
                try {
                    if (windowId >= 0 && w.id != windowId) continue
                    wr = try { w.root } catch (_: Exception) { null }
                    if (wr != null && wr.packageName?.toString() == pkg) return wr
                    try { wr?.recycle() } catch (_: Exception) { }
                    wr = null
                    if (windowId >= 0) return null
                } catch (_: Exception) {
                } finally {
                    try { w.recycle() } catch (_: Exception) { }
                }
            }
        } catch (_: Exception) { }
        return null
    }

    /** Run one throttled-away guard again on its own window with a
     *  synthetic content event (force = the throttle cannot drop
     *  the recheck itself). The original event class is kept when
     *  known, so a search activity stays a search activity. */
    private fun runGuardRecheck(guard: String, pkg: String, windowId: Int, cls: String) {
        when (guard) {
            "bgsession" -> {
                if (installGuardOn && protectingOrArmed()) {
                    lastBgInstallCheck = SystemClock.uptimeMillis()
                    checkPlayStoreSessions(background = true)
                }
                return
            }
            "rescan" -> {
                // Verification edges (item 3): no protecting gate -
                // the always-on guards (uninstall/DNS/user) and
                // daily limits gate themselves inside the rescan,
                // and a guard pop with no lock running still needs
                // its re-check.
                rescanForegroundNow()
                return
            }
            "browser" -> {
                onBrowserWindowChanged(pkg, force = true, windowId = windowId)
                return
            }
            "addrbar" -> {
                scanAddressBarWindow(pkg, windowId, force = true)
                return
            }
            "visible" -> {
                if (protecting() && siteKwOn) {
                    scanVisibleTextForKeywords(pkg, attempt = 0, forceThrottle = true)
                }
                return
            }
            "typed" -> {
                scanForegroundTypedFields(pkg, force = true, windowId = windowId)
                return
            }
            "power", "powerwin" -> {
                // Batch 2 re-verify (item 3): "powerwin" had NO
                // handler - its throttled drop fell through to
                // the generic guard dispatch and did nothing, so
                // a static power menu was never re-checked. Both
                // now re-scan; not-yet-protecting goes through
                // the provisional location path, not just block().
                if (scanWindows(true)) {
                    if (protecting()) {
                        block()
                    } else {
                        val e = AccessibilityEvent.obtain(
                            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                        )
                        try {
                            e.packageName = pkg
                            onSystemUi(e)
                        } finally {
                            try { e.recycle() } catch (_: Exception) { }
                        }
                    }
                }
                return
            }
            "focus" -> {
                if (protecting() && focusOn && focusApps.contains(pkg)) {
                    val e = AccessibilityEvent.obtain(
                        AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                    )
                    try {
                        e.packageName = pkg
                        onFocusApp(e)
                    } finally {
                        try { e.recycle() } catch (_: Exception) { }
                    }
                }
                return
            }
        }
        // Verification edges (item 3): an unknown window id (-1)
        // must not collapse to the FIRST window of the package -
        // in split-screen that is the innocent pane, and the
        // dangerous pane was never re-checked (or the innocent
        // one false-blocked). Unknown id = every window of the
        // package, each judged on its own root.
        val roots = if (windowId >= 0) {
            val r = windowRootByIdOrPkg(windowId, pkg) ?: return
            listOf(r)
        } else {
            windowRootsFor(pkg)
        }
        for (root in roots) {
            var event: AccessibilityEvent? = null
            try {
                val e = AccessibilityEvent.obtain(
                    AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
                )
                event = e
                e.packageName = pkg
                if (cls.isNotEmpty()) {
                    e.className = cls
                } else {
                    val rootCls = root.className?.toString() ?: ""
                    val dialogCls = dialogLikeClass(root)
                    e.className = if (dialogCls != null) "$rootCls $dialogCls" else rootCls
                }
                when (guard) {
                    "guarded" -> if (protectingOrArmed()) onGuarded(e, root, force = true)
                    "a11y" -> if (protectingOrArmed()) onAccessibilityGuard(e, root, force = true)
                    "uninstall" -> onUninstallAttempt(e, root, force = true)
                    "dns" -> onDnsGuard(e, root, force = true)
                    "user" -> onUserGuard(e, root, force = true)
                    "install" -> onInstallGuard(e, root, force = true)
                    "appinfo" -> onAppInfoGuard(e, root, force = true)
                    "reels" -> if (protecting()) onReelsApp(e, root, force = true)
                    "msg" -> if (protecting()) onMsgSearchApp(e, root, force = true)
                }
            } finally {
                try { event?.recycle() } catch (_: Exception) { }
                try { root.recycle() } catch (_: Exception) { }
            }
        }
    }

    // Crash catcher: if the service process ever dies from an uncaught
    // exception, Android shows "This service is malfunctioning" / "Not
    // working" and the block stops. Record the crash in the Diagnostics
    // log (kind "crash") so the exact cause is visible, then let Android
    // handle the crash as usual. Installed once.
    private fun installCrashCatcher() {
        // Build 205 (audit B): process-wide flag — a service rebind
        // creates a new instance, and the old instance flag let each
        // rebind wrap the crash handler again.
        if (crashCatcherInstalledStatic) return
        crashCatcherInstalledStatic = true
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val detail = (throwable::class.java.simpleName + ": " + (throwable.message ?: "")).take(120)
                Extra.logAttempt(this, "crash", packageName, detail)
            } catch (_: Exception) { }
            prev?.uncaughtException(thread, throwable)
        }
    }
    private var receiverOn = false


    // The system announces "globalactions" the instant the power button is long-pressed,
    // before the menu is even drawn - the earliest possible trigger.
    private val closeDialogsReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) {
            try {
                if (i?.getStringExtra("reason") == "globalactions" && protecting()) block()
            } catch (ex: Exception) {
                Log.e(TAG, "close-dialogs receiver failed", ex)
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        try {
            installCrashCatcher() // record any future crash in Diagnostics (kind "crash")
            L.load(this)
            Store.resumeAfterReboot(this) // build 193 (A8): re-anchor before cached state is read
            readState()
            NtpTime.sync(this) // fresh network-time offset after a boot (build 111)
            refreshBrowsers() // discover this phone's browsers before events flow
            loadUsage()
            Store.lock(this).registerOnSharedPreferenceChangeListener(prefsListener)
            Store.settings(this).registerOnSharedPreferenceChangeListener(prefsListener)
            ensureOverlay() // pre-build the shield so it can appear instantly
            ensureBlockOverlay() // pre-build the block screen too: it must appear instantly
            registerCloseDialogs()
            registerSiteBlocked()
            // Batch 1 (build 229): re-bind rescan. readState above
            // already schedules one on the protecting/armed/guard
            // transitions, but the window list may not be ready
            // during onServiceConnected - this delayed pass covers
            // a page/dialog/app that was already open when the
            // service came back, whatever the lock state (the
            // always-on guards and daily limits gate themselves).
            handler.postDelayed(rescanRunnable, 1500)
            Store.kickService(this)
            Scheduler.onAlarm(this)
            handler.removeCallbacks(limitTicker)
            handler.postDelayed(limitTicker, 30_000)
        } catch (e: Exception) {
            Log.e(TAG, "onServiceConnected failed", e)
        }
    }


    @Suppress("DEPRECATION")
    private fun registerCloseDialogs() {
        try {
            val f = IntentFilter(Intent.ACTION_CLOSE_SYSTEM_DIALOGS)
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(closeDialogsReceiver, f, Context.RECEIVER_EXPORTED)
            } else {
                registerReceiver(closeDialogsReceiver, f)
            }
            receiverOn = true
        } catch (ex: Exception) {
            Log.e(TAG, "register close-dialogs failed", ex)
        }
    }

    /** The VPN's blocked-site broadcast is ours only (setPackage), so it is not exported. */
    private fun registerSiteBlocked() {
        try {
            val f = IntentFilter(SiteBlockService.ACTION_SITE_BLOCKED)
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(siteBlockedReceiver, f, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(siteBlockedReceiver, f)
            }
            siteReceiverOn = true
        } catch (ex: Exception) {
            Log.e(TAG, "register site-blocked failed", ex)
        }
    }

    private fun readState() {
        val p = Store.lock(this)
        active = Store.safeBool(p, "active", false)
        endAt = Store.safeLong(p, "end", 0)
        endElapsedAt = Store.safeLong(p, "endElapsed", 0)
        startElapsedAt = Store.safeLong(p, "startElapsed", 0)
        locProtecting = Store.safeBool(p, "loc_protecting", false)
        sessionLocked = Store.sessionLocked(this)
        // the guard follows the session while one runs (locked at its start); otherwise it
        // follows the live "App settings protection" switch in Settings
        val sessionOn = active && sessionTimeLeft()
        guardOn = if (sessionOn) Store.safeBool(p, "s_guard", true)
        else Store.safeBool(Store.settings(this), "guard", true)
        val st = Store.settings(this)
        focusOn = Store.safeBool(st, "focus_on", false)
        dnsGuardOn = Store.safeBool(st, "dns_guard", true) // DNS change block (build 108): always-on
        userGuardOn = Store.safeBool(st, "user_guard", true) // Guest user block (build 111): always-on
        installGuardOn = Store.safeBool(st, "install_guard", true) // Install block (build 120): lock-gated
        focusApps = (Store.safeString(st, "focus_apps", "") ?: "").split(",").filter { it.isNotEmpty() }.toSet()
        abOn = Store.safeBool(st, "ab_on", true)
        abFull = Extra.appBlockFull(this)
        abReels = Extra.appBlockReels(this)
        abMsg = Extra.appBlockMsg(this)
        wlOn = Store.safeBool(st, "whitelist_on", false) // Whitelist mode (build 116)
        wlApps = Extra.whitelistApps(this)
        limitMap = Extra.dailyLimits(this)
        blockMsg = Extra.blockMessage(this)
        siteUrlOn = Store.safeBool(st, "site_url_on", false)
        if (siteUrlOn) SiteBlockService.preloadBlocklist(this)
        siteKwOn = Store.safeBool(st, "site_kw_on", true) // default ON: hard fallback
        if (siteKwOn) KeywordBlock.preload(this) // built-in keywords load in the background
        // lock just started? scan the foreground window at once: a page
        // already open before the lock (or a keyword already sitting in
        // a text field) must still be caught — no event fires for it.
        // readState runs on every lock-pref write
        // (heartbeats included), so only the false→true transition — or a
        // new start time — triggers a scan. Posted to the main thread: the
        // prefs listener can fire off-thread, and the scan needs the
        // service's window access.
        val start = Store.safeLong(p, "start", 0)
        // Batch 1 (build 229): ANY transition into protecting or
        // armed - timer start, armed engaging, location-only
        // engaging (locProtecting with no session), a new session
        // after expiry, service re-bind mid-lock - rescans EVERY
        // visible window with EVERY guard, not only the Settings
        // guard and the browser. A page/dialog/app already open
        // when the lock engages fires no event, so without this it
        // stayed usable until the user navigated. Strengthening a
        // guard toggle while its page is already open (split-screen
        // pane included) rescans too; weakening never does (the
        // guards themselves decide, this only re-checks).
        val nowProtecting = protecting()
        val nowArmed = armed()
        val engaged = nowProtecting &&
            (!lastProtectingState || start != lastLockStart || !lastSessionLocked)
        val armedBegan = nowArmed &&
            (!lastArmedState || start != lastLockStart || lastSessionLocked)
        val strengthened = (guardOn && !lastGuardOnState) ||
            (installGuardOn && !lastInstallGuardOnState) ||
            (dnsGuardOn && !lastDnsGuardOnState) ||
            (userGuardOn && !lastUserGuardOnState) ||
            // Verification edges (item 3): turning site/keyword
            // block ON over an already-open page rescans too, and
            // the dedup keys from before the toggle must not
            // poison that first check.
            (siteUrlOn && !lastSiteUrlOnState) ||
            (siteKwOn && !lastSiteKwOnState)
        if ((siteUrlOn && !lastSiteUrlOnState) ||
            (siteKwOn && !lastSiteKwOnState)
        ) resetSiteCheckDedup()
        // A domain/keyword added while its page is already open
        // must not be poisoned by the earlier clean dedup key.
        val siteListKey = try {
            Extra.siteDomains(this).joinToString(",") + "|" +
                Extra.siteKeywords(this).joinToString(",")
        } catch (_: Exception) {
            lastSiteListKey
        }
        val siteListChanged = lastSiteListKey != null &&
            siteListKey != lastSiteListKey
        lastSiteListKey = siteListKey
        if (siteListChanged) resetSiteCheckDedup()
        lastSiteUrlOnState = siteUrlOn
        lastSiteKwOnState = siteKwOn
        val lockJustEnded = lastProtectingState && !nowProtecting
        lastLockActive = active
        lastLockStart = start
        lastSessionLocked = sessionLocked
        lastProtectingState = nowProtecting
        lastArmedState = nowArmed
        lastGuardOnState = guardOn
        lastInstallGuardOnState = installGuardOn
        lastDnsGuardOnState = dnsGuardOn
        lastUserGuardOnState = userGuardOn
        if (engaged) {
            // a new lock: re-discover the browsers on this phone
            // first (a browser installed since the service started
            // must be covered too); the rescan is posted async, so
            // it sees the refreshed set
            refreshBrowsers()
        }
        if (engaged || armedBegan || strengthened ||
            (siteListChanged && protecting())
        ) {
            scheduleRescanForeground()
        }
        // Lock end uncovers whatever static page was under the
        // block screen: always-on guards (uninstall/DNS/user) and
        // a daily-limit app must re-check at once, not wait for
        // an event/ticker that may never come on a static screen.
        if (lockJustEnded) {
            scheduleGuardRecheck("rescan", "", -1, 300)
        }
    }

    /** Same real-time check as Store.sessionTimeLeft, from the cached fields:
     * the elapsed clock never jumps when the phone's date/time is changed.
     * Build 142: after a reboot with NTP on and no trusted offset for this
     * boot, the wall clock cannot be trusted — hold the lock on (the NTP
     * sync is already triggered on service connect and retried by the
     * KeepAlive heartbeat via finalizeIfExpired, so no sync call is made
     * here on every accessibility event. When a trusted offset exists,
     * the NTP-corrected wall clock decides — not the raw clock the old
     * fallback used. NTP OFF or old-build sessions keep the wall clock. */
    private fun sessionTimeLeft(): Boolean {
        if (endElapsedAt > 0 && startElapsedAt > 0) {
            val nowElapsed = SystemClock.elapsedRealtime()
            // Build 173: boot-count reboot check, same as Store
            if (!Store.rebootedSinceStart(this) && nowElapsed >= startElapsedAt) return nowElapsed < endElapsedAt
            if (Store.needsNtpCheck(this)) return true
            return Store.realNow(this) < endAt
        }
        // Build 147: anchor-less sessions (older builds) used the raw wall
        // clock here while Store.sessionTimeLeft uses the NTP-corrected
        // realNow() — use the same corrected clock. With NTP off, realNow()
        // is the wall clock, so nothing changes there.
        return Store.realNow(this) < endAt
    }

    private fun protecting(): Boolean = (active && sessionTimeLeft() && sessionLocked) || locProtecting

    /** Armed: a location session is given but not engaging yet. It is
     *  not protecting (apps stay open), but weakening it is frozen
     *  (snapshot ratchet), so turning Accessibility off while armed
     *  must be blocked too - otherwise the lock engages with no
     *  enforcement. Only the Accessibility guard uses this; normal
     *  Settings and the search list stay open (guard exclusions). */
    private fun armed(): Boolean = active && sessionTimeLeft() && !sessionLocked

    /** Batch 1 (build 229): armed counts like protecting for the
     *  routes that would remove/weaken the coming lock - App info
     *  (clear data / force stop / admin removal), the guarded
     *  Settings pages naming PowerLock (device-admin list included),
     *  and installs (a new app, or a PowerLock update replacing the
     *  armed lock). Normal apps and normal Settings stay open while
     *  armed; the existing guard/install toggles still decide, the
     *  same as while protecting. */
    private fun protectingOrArmed(): Boolean = protecting() || armed()

    /** Post the full foreground rescan now, again at 700 ms and
     *  2.2 s: on engage/re-bind the window list can lag the state
     *  change, and a dialog can finish drawing after the first
     *  pass. Re-scheduling replaces pending passes. Bounded: three
     *  passes per transition, never a poll. */
    private fun scheduleRescanForeground() {
        handler.removeCallbacks(rescanRunnable)
        handler.post(rescanRunnable)
        handler.postDelayed(rescanRunnable, 700)
        handler.postDelayed(rescanRunnable, 2200)
    }

    /** Focus state of one window: 1 = focused/active (Back reaches
     *  it), 0 = known non-focused pane/PiP (Back would hit the
     *  OTHER pane), -1 = unknown (no window list match; callers
     *  keep the old Back behaviour for the normal single-window
     *  case). */
    /** Ids of windows Back would reach: input-focused windows,
     *  falling back to active windows only when none reports
     *  focus. In split-screen both panes can report active, so
     *  active alone must not mark the non-focused pane focused. */
    private fun focusedWindowIds(): Set<Int> {
        val focused = HashSet<Int>()
        val active = HashSet<Int>()
        try {
            for (w in windows ?: emptyList()) {
                try {
                    if (w.isFocused) focused.add(w.id)
                    if (w.isActive) active.add(w.id)
                } catch (_: Exception) {
                } finally {
                    try { w.recycle() } catch (_: Exception) { }
                }
            }
        } catch (_: Exception) { }
        return if (focused.isNotEmpty()) focused else active
    }

    private fun windowFocusState(windowId: Int): Int {
        if (windowId < 0) return -1
        var seen = false
        try {
            for (w in windows ?: emptyList()) {
                try {
                    if (w.id == windowId) seen = true
                } catch (_: Exception) {
                } finally {
                    try { w.recycle() } catch (_: Exception) { }
                }
            }
        } catch (_: Exception) { }
        if (!seen) return -1
        return if (focusedWindowIds().contains(windowId)) 1 else 0
    }

    private fun rootWindowId(root: AccessibilityNodeInfo?): Int {
        if (root == null) return -1
        if (Build.VERSION.SDK_INT < 30) return -1
        return try { root.windowId } catch (_: Throwable) { -1 }
    }

    /** Best-effort dismiss of a small floating/PiP window (the
     *  dangerous page or feed sits in it, Back cannot reach it).
     *  Only for windows far smaller than a split pane; a split
     *  pane is never dismissed this way. Returns true when the
     *  dismiss action was accepted - the caller still presses
     *  Home, so a refused dismiss cannot leave the page usable
     *  in front. */
    private fun tryDismissFloatingWindow(windowId: Int): Boolean {
        if (windowId < 0) return false
        var dismissed = false
        try {
            val screenW = resources.displayMetrics.widthPixels
            val screenH = resources.displayMetrics.heightPixels
            for (w in windows ?: emptyList()) {
                var wr: AccessibilityNodeInfo? = null
                try {
                    if (w.id == windowId &&
                        w.type == AccessibilityWindowInfo.TYPE_APPLICATION
                    ) {
                        val bounds = Rect()
                        try { w.getBoundsInScreen(bounds) } catch (_: Exception) { }
                        val floating = screenW > 0 && screenH > 0 &&
                            bounds.width() in 1 until (screenW * 3 / 5) &&
                            bounds.height() in 1 until (screenH * 2 / 5)
                        if (floating) {
                            wr = try { w.root } catch (_: Exception) { null }
                            if (wr != null) {
                                dismissed = try {
                                    wr.performAction(
                                        AccessibilityNodeInfo.ACTION_DISMISS
                                    )
                                } catch (_: Exception) { false }
                            }
                        }
                    }
                } catch (_: Exception) {
                } finally {
                    try { wr?.recycle() } catch (_: Exception) { }
                    try { w.recycle() } catch (_: Exception) { }
                }
            }
        } catch (_: Exception) { }
        return dismissed
    }

    /** Back for a guard that fired on [windowId]. Focused or
     *  unknown window: plain Back (unchanged single-window
     *  behaviour). Known non-focused split pane / PiP: Back would
     *  navigate the innocent focused pane and leave the dangerous
     *  page open behind the overlay, so dismiss a floating window
     *  if that is what it is and press Home instead - Home leaves
     *  split-screen, and returning to the app fires a fresh window
     *  event that re-blocks the page in the focused pane. */
    private fun pressBackForWindow(windowId: Int) {
        try {
            if (windowFocusState(windowId) == 0) {
                tryDismissFloatingWindow(windowId)
                performGlobalAction(GLOBAL_ACTION_HOME)
            } else {
                performGlobalAction(GLOBAL_ACTION_BACK)
            }
        } catch (_: Exception) { }
    }

    /** Back for a guard that knows only the package (site/keyword,
     *  reels, installer sessions): Back when a window of [pkg] is
     *  focused, or when focus is unknown; Home when [pkg] is only
     *  in a non-focused pane/PiP beside a focused other app. */
    private fun pressBackForPkg(pkg: String?) {
        try {
            if (pkg == null) {
                performGlobalAction(GLOBAL_ACTION_BACK)
                return
            }
            var pkgWindowId = -1
            var pkgFocused = false
            var otherFocused = false
            val focusedIds = focusedWindowIds()
            try {
                for (w in windows ?: emptyList()) {
                    var wr: AccessibilityNodeInfo? = null
                    try {
                        wr = try { w.root } catch (_: Exception) { null }
                        val wpkg = wr?.packageName?.toString()
                        val focused = focusedIds.contains(w.id)
                        if (wpkg == pkg) {
                            if (pkgWindowId < 0) pkgWindowId = w.id
                            if (focused) pkgFocused = true
                        } else if (focused && wpkg != null &&
                            wpkg != packageName &&
                            !wpkg.contains("systemui") &&
                            !wpkg.contains("inputmethod") &&
                            !wpkg.contains("keyboard")
                        ) {
                            otherFocused = true
                        }
                    } catch (_: Exception) {
                    } finally {
                        try { wr?.recycle() } catch (_: Exception) { }
                        try { w.recycle() } catch (_: Exception) { }
                    }
                }
            } catch (_: Exception) { }
            if (!pkgFocused && pkgWindowId >= 0 && otherFocused) {
                tryDismissFloatingWindow(pkgWindowId)
                performGlobalAction(GLOBAL_ACTION_HOME)
            } else {
                performGlobalAction(GLOBAL_ACTION_BACK)
            }
        } catch (_: Exception) { }
    }

    /** Delayed guard Back (overlay first, Back 100 ms later) that
     *  still targets the pane the guard fired on, even if focus
     *  moved in between. */
    private fun scheduleGuardBack(windowId: Int, delayMs: Long = 100) {
        handler.postDelayed({ pressBackForWindow(windowId) }, delayMs)
    }

    /**
     * The system re-binds this service after the process dies, so it is the one
     * watchdog the system itself brings back: if the keep-alive service has not
     * written a heartbeat for 90s while protection should be on, bring it back.
     */
    private fun maybeReviveKeepAlive() {
        try {
            val now = SystemClock.uptimeMillis()
            if (now - lastKeepAliveCheck < 30_000) return
            lastKeepAliveCheck = now
            if (!protecting()) return
            // Build 194 (A8 check): checkpoint here too (throttled to
            // once a minute inside), so the remaining time stays fresh
            // even if the KeepAlive heartbeat is dead — otherwise a
            // reboot could resume from a long-stale checkpoint.
            Store.checkpointSession(this)
            // Build 202 (audit B): monotonic heartbeat first — the wall
            // clock can be moved back to make a dead service look alive.
            val hbElapsed = Store.lock(this).getLong("kas_hb_elapsed", 0)
            val elapsedNow = SystemClock.elapsedRealtime()
            if (hbElapsed > 0 && elapsedNow >= hbElapsed) {
                if (elapsedNow - hbElapsed < 90_000) return
            } else {
                val hb = Store.lock(this).getLong("kas_heartbeat", 0)
                if (System.currentTimeMillis() - hb < 90_000) return
            }
            Store.kickService(this)
            KeepAliveService.restartSoon(this, 1000)
        } catch (e: Exception) {
            Log.e(TAG, "revive keep-alive failed", e)
        }
    }

    override fun onAccessibilityEvent(e: AccessibilityEvent?) {
        if (e == null) return
        val pkg = e.packageName?.toString() ?: return
        try {
            maybeReviveKeepAlive() // the system re-binds this service, so it revives the keep-alive service
            // Batch 1 (build 229): split-screen focus change / PiP
            // appearing fires windows-changed, often with no window
            // state/content event for the newly focused pane - a
            // static dangerous page there would never be re-checked.
            // One throttled rescan pass (not the triple engage
            // schedule) while protecting/armed.
            if (e.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED &&
                protectingOrArmed()
            ) {
                val nowW = SystemClock.uptimeMillis()
                if (nowW - lastWindowsChangedRescan >= 2000) {
                    lastWindowsChangedRescan = nowW
                    handler.postDelayed(rescanRunnable, 250)
                } else {
                    // Batch 2 (item 3): a throttled windows-changed
                    // pass is rescheduled once, not dropped - the
                    // newly focused static pane still gets checked.
                    scheduleGuardRecheck(
                        "rescan", pkg, -1,
                        2000 - (nowW - lastWindowsChangedRescan) + 250
                    )
                }
            }
            // daily limits work without a lock: track foreground time on every app switch
            if (e.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) trackUsage(pkg)
            if (e.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && pkg != packageName) {
                lastForegroundPkg = pkg
            }
            // Uninstall protection: runs before the lock-gated routing below —
            // a protected app's uninstall must be blocked instantly even with
            // no lock running.
            // Build 237: a hit already showed the block screen;
            // running every later guard on this event only delays
            // the Back-repeat loop.
            if (onUninstallAttempt(e)) return
            // DNS change block (build 108): always-on, like uninstall
            // protection — changing Private DNS would bypass the filter.
            onDnsGuard(e)
            // Guest user block (build 111): always-on, like DNS — a Guest
            // profile has no PowerLock, so switching to it bypasses every block.
            onUserGuard(e)
            // New-app install block (build 120): lock-gated — during a lock
            // a new app cannot be installed and PowerLock itself cannot be
            // updated (updating it mid-lock would remove the lock). Build
            // 195: Play Store new installs are blocked too; updates to
            // other apps are allowed.
            onInstallGuard(e)
            // Build 222 (A1): a new Play Store install can be staged in
            // the background (web install, another device, auto-install)
            // while the user is in another app - no Store event fires.
            // Throttled session check on any event during a lock.
            maybeCheckBackgroundInstallSessions()
            // App-info guard (build 141): lock-gated — during a lock the
            // Settings App info page for PowerLock itself is blocked, so
            // Clear storage / Clear cache / Force stop cannot end the lock.
            onAppInfoGuard(e)
            // URL detection (site block, second option) and keyword block
            // (third option): the browser address bar changed, a browser
            // window just opened, or a page loaded in an already-open tab.
            // In-tab navigation fires content-changed, NOT state-changed —
            // without that trigger a page load in an open tab is never
            // scanned, which is how a blocked site slipped through.
            // Either switch enables the watching.
            if ((siteUrlOn || siteKwOn) && protecting() && isBrowser(pkg)) {
                when (e.eventType) {
                    AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> onBrowserTextChanged(e)
                    AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ->
                        onBrowserWindowChanged(pkg, windowId = guardWindowId(e, null))
                    AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED ->
                        onBrowserWindowChanged(pkg, windowId = guardWindowId(e, null))
                }
            }
            // Batch 2 (item 6): Custom Tab / in-app WebView address
            // bars live in NON-browser packages (the host app, or a
            // browser that discovery missed) and were never checked.
            // An address-bar-shaped node (url/location/omnibar view
            // id, any package) is checked on text change at once
            // and by a per-window throttled scan on window/content
            // changes. Ordinary app text is not touched here - the
            // visible/typed keyword scans already cover that.
            if ((siteUrlOn || siteKwOn) && protecting() && !isBrowser(pkg) &&
                pkg != packageName && !pkg.contains("systemui")
            ) {
                when (e.eventType) {
                    AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> onAddressBarTextChanged(e)
                    AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ->
                        scanAddressBarWindow(pkg, guardWindowId(e, null))
                    AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED ->
                        scanAddressBarWindow(pkg, guardWindowId(e, null))
                }
            }
            // Keyword block on typing: text typed in ANY editable field,
            // in ANY app — browsers, search, WhatsApp/Messenger/Telegram —
            // is keyword-checked as it is typed. The user asked for
            // keywords to block wherever they are typed on the phone, so
            // there is no app exclusion here. Password fields are never
            // read (see onTypedTextChanged), and our own app is excluded:
            // typing a keyword in Settings (to add it) must not block.
            if (siteKwOn && protecting() && pkg != packageName &&
                e.eventType == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
            ) {
                onTypedTextChanged(e)
            }
            // Keyword block on return: coming back to an app (a window
            // change) fires no typing event, so a keyword still sitting
            // in a text field would otherwise never be re-checked —
            // scan the foreground window's text fields once. Browsers
            // are covered by onBrowserWindowChanged above; this branch
            // is for every other app. State changes only, not content
            // changes — those fire constantly while scrolling a chat.
            if (siteKwOn && protecting() && pkg != packageName && !isBrowser(pkg) &&
                e.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
            ) {
                scanForegroundTypedFields(pkg, windowId = guardWindowId(e, null))
            }
            // ScreenGuard-style full-text block: keywords anywhere in the
            // VISIBLE text — posts, captions, titles, messages — not just
            // typed text or URLs. Same KeywordBlock matcher (built-in +
            // custom) and the same shared block screen. Lock-gated like
            // the other keyword checks; throttled, and content changes
            // are included so a feed that loads while scrolling is caught.
            if (siteKwOn && protecting() && pkg != packageName && !pkg.contains("systemui") &&
                (e.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
                    e.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
            ) {
                scanVisibleTextForKeywords(pkg)
            }
            // the block screen follows the foreground app: hide it once protection ends,
            // or once a real window change shows another app in front. Our own package
            // is excluded: taps on the overlay itself must not dismiss it. A daily-limit
            // block stays up without a lock — only leaving the app dismisses it.
            if (isBlockOverlayAttached() && !protecting() && !limitBlockActive) {
                hideBlockOverlay()
            } else if (isBlockOverlayAttached() && e.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
                !pkg.contains("systemui") && pkg != packageName && pkg != blockedPkg
            ) {
                if (!isLauncherPkg(pkg) && blockedPkgStillVisible()) {
                    // Split-screen: the tap landed in the OTHER pane, but
                    // the blocked app is still on screen in its own pane.
                    // Hiding here uncovered it while it stayed open. Keep
                    // the screen up; it hides once the blocked window is
                    // really gone (event below, or the 30 s ticker check).
                } else if (isLauncherPkg(pkg)) {
                    // Build 226: Recents is usually the launcher - an
                    // instant hide here dropped the block screen the
                    // moment Recents opened, and returning to the
                    // blocked app from its card did not always fire a
                    // fresh window event to re-block. Keep the screen
                    // up briefly: if the user comes back to the
                    // blocked app it never left; if they stay on
                    // Home, this check hides it after 1.2 s.
                    val gen = blockOverlayGen
                    val forPkg = blockedPkg
                    handler.postDelayed({
                        if (blockOverlayGen == gen && blockedPkg == forPkg &&
                            isBlockOverlayAttached() && !blockedPkgStillVisible() &&
                            (isLauncherPkg(lastForegroundPkg) ||
                                isSystemUiPkg(lastForegroundPkg))
                        ) hideOrPopGuardOverlay()
                    }, 1200)
                } else {
                    // Batch 2 (item 2): the top (guard) package left
                    // but a persistent block underneath may still
                    // be on screen in its pane - pop, do not uncover.
                    hideOrPopGuardOverlay()
                }
            }
            // Guard FIRST, outside the else-if routing: Settings (or the
            // installer / security centre) can also sit in the search,
            // reels, full-block, focus or limit lists, and those branches
            // used to consume the event so the Accessibility-page guard
            // never ran - the master kill-switch stayed reachable.
            // Non-exclusive: if the guard does not fire (normal Settings
            // page), the routing below still applies its own block.
            if (protectingOrArmed() && isGuarded(pkg)) {
                onAccessibilityGuard(e)
                // Batch 1: armed blocks the guarded pages naming
                // PowerLock too (App info, device-admin list) - the
                // same guardOn snapshot as while protecting.
                onGuarded(e)
            }
            if (pkg.contains("systemui")) {
                // the power menu: even when the flag has not caught up yet, the location lock may apply
                onSystemUi(e)
            } else if (limitReached(pkg)) {
                onLimitBlockedApp(e)
            } else if (!protecting()) {
                return
            } else if (wlOn && !isWhitelisted(pkg)) {
                // Whitelist mode (build 116): during a lock only whitelisted
                // apps open. Checked before the blocklist — it is stricter.
                onWhitelistBlockedApp(e)
            } else if (abOn && abFull.contains(pkg)) {
                onFullBlockedApp(e)
            } else if (abOn && (abReels.contains(pkg) || abMsg.contains(pkg))) {
                // reels and search blocks are independent: an app can have both
                if (abReels.contains(pkg)) onReelsApp(e)
                if (abMsg.contains(pkg)) onMsgSearchApp(e)
            } else if (focusOn && focusApps.contains(pkg)) {
                onFocusApp(e)
            }
            // isGuarded branch removed: the guard now runs before this
            // routing (see above) so no list membership can bypass it.
        } catch (ex: Exception) {
            Log.e(TAG, "onAccessibilityEvent failed", ex)
        }
    }


    // ---------- detection ----------

    private fun onSystemUi(e: AccessibilityEvent) {
        // 1) instant check from the event itself (no IPC at all)
        val menu = looksLikePowerMenu(e) || menuFromNode(e)
        if (!menu) return
        if (protecting()) {
            block()
            return
        }
        // location lock on but the flag has not caught up yet (updates are slow): shield now,
        // verify presence, then keep blocking or release the menu
        if (!Store.settings(this).getBoolean("loc_on", false)) return
        if (!Perm.locationOn(this)) return
        if (provisionalCheckRunning) {
            showOverlay() // keep the shield up while the check runs
            return
        }
        showOverlay()
        // build 226: remember which shield this check raised - if a
        // real power-menu block raised a newer one meanwhile, this
        // callback must not hide that one
        val raisedGen = shieldGen
        provisionalCheckRunning = true
        PlaceWatcher.isAnyPlaceActiveNow(this) { active ->
            provisionalCheckRunning = false
            if (active == true) {
                Store.setLocProtecting(this, true)
                block()
            } else if (shieldGen == raisedGen) {
                hideOverlay()
            }
        }
    }

    /** Node / window scan for the power menu (throttled like before). */
    private fun menuFromNode(e: AccessibilityEvent): Boolean {
        if (e.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            // Batch 2 (item 3): per-window throttle, and a dropped
            // scan schedules a bounded recheck - a static power
            // menu whose last content event was throttled away is
            // still checked just after the throttle expires.
            val pkg = e.packageName?.toString() ?: ""
            val wid = guardWindowId(e, null)
            if (guardThrottled("power", pkg, wid, 60, force = false)) return false
            if (hasPowerMenu(e.source)) return true
            // guardThrottled itself schedules the powerwin
            // recheck (handled in runGuardRecheck now); the old
            // extra manual "power" schedule double-posted.
            if (guardThrottled("powerwin", pkg, wid, 150, force = false)) {
                return false
            }
            return scanWindows(false)
        }
        return hasPowerMenu(e.source) || scanWindows(true)
    }

    /** Batch 2 (item 4): shape of one window in a single bounded
     *  walk - what the Accessibility/guarded guards may exempt.
     *  An editable field alone used to exempt the WHOLE guard, so
     *  any page/dialog with a text field somewhere escaped. Now
     *  only a search shape exempts (a search-box editable at the
     *  top / focused / hinted "search", over a list or focused),
     *  and never when the PowerLock switch row or a dialog shape
     *  is present. [titleNorm] is the first two short non-button
     *  text nodes (the dialog/page title zone): the other-feature
     *  exemption (Bluetooth/Wi-Fi/Location...) counts only there,
     *  never from a description mentioning the feature. */
    private class PageShape {
        var editable = false
        var searchEditable = false
        var searchEditableFocused = false
        // Verification edges (item 4): a weak search candidate -
        // a wide editable at the top of ITS OWN window (split
        // lower pane included), focused, over a real list. A
        // bare near-top or bare focused editable (hostname field,
        // rename field) no longer exempts the guard.
        var weakSearchEditable = false
        var hasList = false
        var dialog = false
        var switchRowPowerLock = false
        var titleNorm = ""
        // Batch 2 re-verify (item 4): topmost short question
        // title ("Turn off Bluetooth?" / Arabic with ؟). It is
        // sentence-shaped so it never enters titleNorm, but as
        // the TOPMOST text it is the dialog title - the
        // other-feature exemption may read it, while a question
        // buried in a description below a real title may not.
        var questionTitleNorm = ""
        val nodeTextsNorm = ArrayList<String>()
        // Top edge of each nodeTextsNorm entry (screen coords),
        // so the install guard can tell a title-zone label from
        // the same word buried in a description list (item 8).
        val nodeTextTops = ArrayList<Int>()
        var rootTop = 0
        var rootHeight = 0
        fun searchShape(): Boolean {
            return (searchEditable && (hasList || searchEditableFocused)) ||
                (weakSearchEditable && hasList)
        }
    }

    /** Switch-like classes across OEMs (item 4): SwitchCompat and
     *  MaterialSwitch contain "Switch"; ToggleButton does not. */
    private fun isSwitchClass(cls: String): Boolean {
        return cls.contains("Switch") || cls.contains("ToggleButton")
    }

    /** Embedded confirmation: a dialog-shaped subtree inside a
     *  larger page (bottom sheet / inline confirm with no dialog
     *  class and no separate window). The flat whole-window shape
     *  misses it (page too big, list present), so a search shape
     *  could exempt a real turn-off/install confirm. Bounded
     *  post-order walk: a non-root subtree of 3..80 nodes with
     *  2..3 clickable text buttons, 1..10 text nodes, no switch
     *  or list, at least half the screen wide and not a thin
     *  list row. */
    private fun hasEmbeddedDialog(root: AccessibilityNodeInfo): Boolean {
        val screenW = try {
            resources.displayMetrics.widthPixels
        } catch (_: Exception) { 0 }
        var budget = 1200
        var found = false
        // returns intArrayOf(used, buttons, texts, flags) flags:
        // 1=switch 2=list
        fun walk(n: AccessibilityNodeInfo, depth: Int): IntArray {
            if (budget-- <= 0 || depth > 40) return intArrayOf(1, 0, 0, 0)
            var used = 1
            var buttons = 0
            var texts = 0
            var flags = 0
            try {
                val cls = n.className?.toString() ?: ""
                if (isSwitchClass(cls)) flags = flags or 1
                if (cls.contains("RecyclerView") ||
                    cls.contains("ListView")
                ) flags = flags or 2
                val t = n.text?.toString()?.trim() ?: ""
                if (t.isNotEmpty()) texts++
                if (cls.endsWith("Button") &&
                    !cls.contains("ImageButton") &&
                    n.isClickable && t.isNotEmpty()
                ) buttons++
                for (i in 0 until n.childCount) {
                    val child = try { n.getChild(i) } catch (_: Exception) { null }
                        ?: continue
                    try {
                        val r = walk(child, depth + 1)
                        used += r[0]; buttons += r[1]
                        texts += r[2]; flags = flags or r[3]
                    } finally {
                        try { child.recycle() } catch (_: Exception) { }
                    }
                }
                if (!found && depth > 0 && used in 3..80 &&
                    buttons in 2..3 && texts in 1..10 && flags == 0
                ) {
                    val b = Rect()
                    try { n.getBoundsInScreen(b) } catch (_: Exception) { }
                    val wideEnough = screenW <= 0 || b.isEmpty ||
                        b.width() >= screenW / 2
                    val tallEnough = b.isEmpty || b.height() >= 120
                    if (wideEnough && tallEnough) found = true
                }
            } catch (_: Exception) {
            }
            return intArrayOf(used, buttons, texts, flags)
        }
        try { walk(root, 0) } catch (_: Exception) { }
        return found
    }

    private fun pageShape(root: AccessibilityNodeInfo): PageShape {
        val shape = PageShape()
        val screenH = try { resources.displayMetrics.heightPixels } catch (_: Exception) { 0 }
        val screenW = try { resources.displayMetrics.widthPixels } catch (_: Exception) { 0 }
        // Verification edges (item 4): positions are relative to
        // THIS window's bounds, not the whole screen - a search
        // box at the top of the LOWER split pane sits at half the
        // screen height and was never "near top", so the search
        // list there false-kicked; a dialog title is likewise
        // judged inside its own window.
        val rootBounds = Rect()
        try { root.getBoundsInScreen(rootBounds) } catch (_: Exception) { }
        if (!rootBounds.isEmpty) {
            shape.rootTop = rootBounds.top
            shape.rootHeight = rootBounds.height()
        } else {
            shape.rootTop = 0
            shape.rootHeight = screenH
        }
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        val switches = ArrayList<AccessibilityNodeInfo>()
        // Title candidates: (normalised text, raw length, top).
        val titleParts = ArrayList<Triple<String, Int, Int>>()
        val questionParts = ArrayList<Triple<String, Int, Int>>()
        stack.add(root)
        var used = 0
        var buttons = 0
        var textNodes = 0
        var hasSwitch = false
        var dialogClass = false
        try {
            while (stack.isNotEmpty() && used < 600) {
                val n = stack.removeFirst()
                used++
                var keepNode = false
                try {
                    val cls = n.className?.toString() ?: ""
                    if (cls.contains("dialog", ignoreCase = true)) dialogClass = true
                    // A scrolling page is not a search-results list:
                    // ScrollView alone used to complete the search
                    // shape on ordinary Settings pages (item 4).
                    if (cls.contains("RecyclerView") || cls.contains("ListView")
                    ) shape.hasList = true
                    if (isSwitchClass(cls)) {
                        hasSwitch = true
                        switches.add(n)
                        keepNode = true
                    }
                    val nodeBounds = Rect()
                    try { n.getBoundsInScreen(nodeBounds) } catch (_: Exception) { }
                    if (n.isEditable && !n.isPassword) {
                        shape.editable = true
                        val hint = try {
                            n.hintText?.toString() ?: ""
                        } catch (_: Exception) { "" }
                        val desc = try {
                            n.contentDescription?.toString() ?: ""
                        } catch (_: Exception) { "" }
                        val vid = try {
                            n.viewIdResourceName ?: ""
                        } catch (_: Exception) { "" }
                        val searchWords = listOf(
                            "search", "খুঁজুন", "অনুসন্ধান", "खोज", "بحث"
                        )
                        val strongSearch = searchWords.any { w ->
                            normaliseName(hint).contains(normaliseName(w)) ||
                                normaliseName(desc).contains(normaliseName(w))
                        } || vid.substringAfterLast('/').lowercase()
                            .contains("search")
                        val relTop = nodeBounds.top - shape.rootTop
                        val nearOwnTop = shape.rootHeight <= 0 ||
                            (relTop in 0 until shape.rootHeight / 5)
                        val wide = screenW <= 0 ||
                            nodeBounds.width() > screenW / 2
                        if (strongSearch) {
                            shape.searchEditable = true
                            if (n.isFocused) shape.searchEditableFocused = true
                        } else if (nearOwnTop && wide && n.isFocused) {
                            shape.weakSearchEditable = true
                        }
                    }
                    if (!n.isPassword) {
                        val texts = ArrayList<String>()
                        n.text?.toString()?.trim()?.let { if (it.isNotEmpty()) texts.add(it) }
                        n.contentDescription?.toString()?.trim()?.let {
                            if (it.isNotEmpty() && !texts.contains(it)) texts.add(it)
                        }
                        for (t in texts) {
                            textNodes++
                            val norm = normaliseName(t)
                            if (norm.isNotEmpty() && shape.nodeTextsNorm.size < 300) {
                                shape.nodeTextsNorm.add(norm)
                                shape.nodeTextTops.add(nodeBounds.top)
                            }
                            val isButton = cls.endsWith("Button") &&
                                !cls.contains("ImageButton") && n.isClickable
                            // Title candidates only: short, non-button,
                            // no sentence punctuation (a description
                            // sentence is never a title - item 4).
                            // Arabic ؟ / Urdu ۔ are sentence
                            // punctuation too (item 4): an Arabic
                            // description sentence used to enter
                            // the title zone and exempt the guard.
                            val sentenceLike = t.contains('.') ||
                                t.contains('!') || t.contains('?') ||
                                t.contains('؟') || t.contains('।') ||
                                t.contains('۔')
                            if (!isButton && !sentenceLike &&
                                t.length <= 80 && titleParts.size < 40 &&
                                titleParts.none { it.first == norm }
                            ) {
                                titleParts.add(Triple(norm, t.length, nodeBounds.top))
                            }
                            if (!isButton && t.length <= 80 &&
                                (t.contains('?') || t.contains('؟')) &&
                                questionParts.size < 40 &&
                                questionParts.none { it.first == norm }
                            ) {
                                questionParts.add(
                                    Triple(norm, t.length, nodeBounds.top)
                                )
                            }
                        }
                        if (cls.endsWith("Button") && !cls.contains("ImageButton") &&
                            n.isClickable && texts.isNotEmpty()
                        ) buttons++
                    }
                    for (i in 0 until n.childCount) {
                        try { n.getChild(i)?.let { stack.add(it) } } catch (_: Exception) { }
                    }
                } catch (_: Exception) {
                } finally {
                    if (n !== root && !keepNode) {
                        try { n.recycle() } catch (_: Exception) { }
                    }
                }
            }
        } catch (_: Exception) {
        } finally {
            while (stack.isNotEmpty()) {
                val x = stack.removeFirst()
                if (x !== root && !switches.contains(x)) {
                    try { x.recycle() } catch (_: Exception) { }
                }
            }
        }
        for (sw in switches) {
            try {
                if (switchRowNamesPowerLock(sw)) shape.switchRowPowerLock = true
            } catch (_: Exception) {
            } finally {
                if (sw !== root) {
                    try { sw.recycle() } catch (_: Exception) { }
                }
            }
        }
        // Title zone: the TOPMOST short text inside this window's
        // top third (BFS order put descriptions first on some
        // OEM trees), plus a second short text only when it sits
        // just under a short first label. A description below the
        // title - longer, lower, sentence-shaped - never enters
        // the zone, so it cannot exempt the guard (item 4).
        val zoneLimit = if (shape.rootHeight > 0) {
            shape.rootTop + shape.rootHeight / 3
        } else {
            Int.MAX_VALUE
        }
        val zoned = titleParts
            .filter { it.third in shape.rootTop..zoneLimit }
            .sortedWith(compareBy({ it.third }, { it.second }))
        // No usable bounds on this OEM tree: fall back to the
        // first short non-sentence text in walk order.
        val zone = if (zoned.isNotEmpty()) zoned
            else titleParts.take(1)
        if (zone.isEmpty()) {
            shape.titleNorm = ""
        } else if (zone.size >= 2 && zone[0].second <= 24 &&
            zone[1].second <= 40 &&
            zone[1].third - zone[0].third <=
                (if (shape.rootHeight > 0) shape.rootHeight / 8 else 200)
        ) {
            shape.titleNorm = zone[0].first + " " + zone[1].first
        } else {
            shape.titleNorm = zone[0].first
        }
        // Question title: only the topmost question inside the
        // title zone, and only when no non-question title sits
        // above it (then that title, not a description
        // question, decides).
        val qZoned = questionParts
            .filter { it.third in shape.rootTop..zoneLimit }
            .sortedWith(compareBy({ it.third }, { it.second }))
        if (qZoned.isNotEmpty() &&
            (zoned.isEmpty() || qZoned[0].third <= zoned[0].third)
        ) {
            shape.questionTitleNorm = qZoned[0].first
        }
        // Batch 2 re-verify (item 4): an editable field inside a
        // dialog (rename/hostname/confirm-with-field) no longer
        // vetoes the dialog shape - that veto let a turn-off
        // dialog with a field escape the dialog checks and
        // hide behind a search shape. Small tree + 2-3 buttons
        // + no switch/list is still required.
        shape.dialog = dialogClass ||
            (used <= 80 && buttons in 2..3 && textNodes <= 10 &&
                !hasSwitch && !shape.hasList) ||
            // Embedded confirm inside a larger page: only pay
            // the subtree walk when a search/list exemption is
            // actually at stake.
            ((shape.searchShape() ||
                (shape.hasList && shape.editable)) &&
                hasEmbeddedDialog(root))
        return shape
    }

    /** Batch 2 (item 4): an other-feature name (Bluetooth, Wi-Fi,
     *  Location, hotspot...) in the TITLE zone only. The same word
     *  in a dialog description no longer exempts the guard. */
    private fun otherFeatureInTitle(titleNorm: String): Boolean {
        if (titleNorm.isEmpty()) return false
        val words = listOf(
            "bluetooth", "wifi", "location", "gps", "hotspot",
            "airplane", "aeroplane", "flightmode", "mobiledata",
            "nfc", "flashlight", "torch"
        )
        for (w in words) {
            if (titleNorm.contains(w)) return true
        }
        val localWords = listOf(
            // Bengali feature names (item 4: they were missing, so
            // a Bengali Bluetooth/Wi-Fi/Location turn-off dialog
            // was not recognised as another feature's dialog)
            "ব্লুটুথ", "ওয়াই-ফাই", "ওয়াইফাই", "অবস্থান", "লোকেশন",
            "হটস্পট", "বিমান মোড", "এয়ারপ্লেন মোড", "ফ্লাইট মোড",
            "মোবাইল ডেটা", "টর্চ", "ফ্ল্যাশলাইট", "এনএফসি", "জিপিএস",
            "ब्लूटूथ", "वाई-फ़ाई", "स्थान", "लोकेशन", "हॉटस्पॉट",
            "हवाई जहाज़", "मोबाइल डेटा", "टॉर्च", "फ़्लैशलाइट",
            "بلوتوث", "واي فاي", "الموقع", "نقطة الاتصال",
            "وضع الطيران", "بيانات الهاتف", "بيانات الجوال", "المصباح"
        )
        for (w in localWords) {
            if (titleNorm.contains(normaliseName(w))) return true
        }
        return false
    }

    private fun onGuarded(
        e: AccessibilityEvent, rootOverride: AccessibilityNodeInfo? = null,
        force: Boolean = false
    ) {
        val pkg = e.packageName?.toString() ?: return
        val wid = guardWindowId(e, rootOverride)
        val cls = e.className?.toString() ?: ""
        // Batch 2 (item 3): per-window 120 ms throttle; a dropped
        // content scan is rechecked, never lost on a static page.
        if (e.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            if (guardThrottled("guarded", pkg, wid, 120, force, cls)) return
        } else {
            stampGuardScan("guarded", pkg, wid)
        }
        // Build 173: same search-screen exclusion as the accessibility
        // guard (build 169 missed this one) - searching Settings shows
        // "PowerLock" in results without opening any protected page.
        // A search activity class is a definite search list: no kick.
        val root = rootOverride ?: eventWindowRoot(e) ?: return
        try {
            // Search CLASS alone never exempts: verify the shape.
            // A dialog/switch row embedded in a search-named
            // activity is the real page, not a search list.
            if (cls.contains("search", ignoreCase = true)) {
                val s0 = pageShape(root)
                if (!s0.dialog && !s0.switchRowPowerLock &&
                    (s0.searchShape() || s0.editable)
                ) return
            }
            val plNodes = try { root.findAccessibilityNodeInfosByText("PowerLock") } catch (_: Exception) { emptyList<AccessibilityNodeInfo>() }
            val plFound = plNodes.isNotEmpty()
            for (n in plNodes) { try { n.recycle() } catch (_: Exception) { } } // build 205: recycle
            if (!plFound) return
            // Build 247 (user correction): with the app-settings
            // toggle OFF, own App info opens normally during a
            // lock so permissions can be given - Uninstall /
            // Force stop / Clear storage words no longer kick
            // Home (the uninstall confirm dialog still blocks).
            // Only the device-admin deactivation page still
            // kicks: removing the admin mid-lock is not a
            // permission grant, it removes the uninstall wall.
            if (!guardOn) {
                val gsb = StringBuilder()
                collectVisibleText(root, gsb)
                val gt = normaliseName(gsb.toString())
                val danger = gt.contains("deviceadmin") ||
                    gt.contains("deviceadministrator") ||
                    gt.contains(normaliseName("ডিভাইস অ্যাডমিন"))
                if (!danger) return
            }
            // Batch 2 (item 4): an editable field alone no longer
            // exempts the whole guard. Only a search shape (search
            // box over a list / focused) exempts, and never when
            // the PowerLock switch row or a dialog naming it is
            // present - that is the real page/dialog, whatever
            // editable field sits elsewhere on it.
            val shape = pageShape(root)
            if (shape.searchShape() && !shape.switchRowPowerLock &&
                !shape.dialog
            ) return
            val now = SystemClock.uptimeMillis()
            if (now - lastAction < 300) {
                // action throttle drop: recheck, do not lose it
                scheduleGuardRecheck(
                    "guarded", pkg, wid, 300 - (now - lastAction) + 20, cls
                )
                return
            }
            lastAction = now
            Extra.logAttempt(this, "settings", pkg)
            performGlobalAction(GLOBAL_ACTION_HOME)
        } finally {
            if (rootOverride == null) {
                try { root.recycle() } catch (_: Exception) { }
            }
        }
    }

    /**
     * Build 151: dedicated fast path for the Accessibility service
     * details page (Settings → Accessibility → PowerLock 2) — the
     * master kill-switch. [onGuarded] is gated on the app-settings
     * guard snapshot and waits 300 ms between HOME presses, so a fast
     * tap can switch the service off; this path runs whenever ANY lock
     * is running (timer session OR location lock) and presses HOME at
     * once, with only a 100 ms action throttle (the same as the power
     * menu block). After HOME the Settings window is gone, so the
     * presses cannot loop. No lock running: this never runs, so the
     * page opens normally and the toggle works.
     * Detection: the Settings window shows "PowerLock" plus an
     * Accessibility signal — the word "Accessibility"/"অ্যাক্সেসিবিলিটি",
     * an Accessibility activity class, or the service on/off Switch
     * (build 154: the Switch only counts when its own row names
     * PowerLock — the old any-Switch check fired on the Wi-Fi/Bluetooth
     * toggles at the top of Settings while "powerlock" sat in the
     * search box).
     * The App info page is excluded by its own markers (Force stop /
     * Clear storage / Clear data / Clear cache), so the build-143
     * decision — App info stays open when the guard was OFF at lock
     * start — is not affected.
     * Residual gaps (not fixed here): the Accessibility shortcut
     * (volume keys) toggles the service without opening Settings at
     * all, and only a Device Owner closes every route.
     */
    /** Root of the window the event came from. In split-screen the
     *  event can belong to the non-focused pane, while
     *  rootInActiveWindow is the OTHER pane - scanning that misses
     *  the Accessibility page (or scans the wrong app). Match by
     *  window id first (API 30+), then climb from the event source
     *  to its window root, and only fall back to the active window
     *  when its package matches the event package. Caller recycles. */
    private fun eventWindowRoot(e: AccessibilityEvent): AccessibilityNodeInfo? {
        val eventWid = eventWindowId(e)
        try {
            if (Build.VERSION.SDK_INT >= 30 && eventWid >= 0) {
                var matched: AccessibilityNodeInfo? = null
                for (w in windows ?: emptyList()) {
                    try {
                        if (w.id == eventWid && matched == null) {
                            matched = try { w.root } catch (_: Exception) { null }
                        }
                    } catch (_: Exception) {
                    } finally {
                        try { w.recycle() } catch (_: Exception) { }
                    }
                }
                if (matched != null) return matched
            }
        } catch (_: Exception) { }
        try {
            var node = try { e.source } catch (_: Exception) { null }
            if (node != null) {
                var guard = 0
                while (guard < 40) {
                    guard++
                    val parent = try { node!!.parent } catch (_: Exception) { null } ?: break
                    try { node!!.recycle() } catch (_: Exception) { }
                    node = parent
                }
                val pkg = e.packageName?.toString()
                val rootPkg = try { node!!.packageName?.toString() } catch (_: Exception) { null }
                // Batch 1: the climbed root must be the EVENT's
                // window. Two panes of the same package (Settings
                // beside Settings) pass a package-only check, and
                // scanning the wrong pane both misses the dangerous
                // page and can false-block the innocent one.
                val rootWid = rootWindowId(node)
                val widOk = eventWid < 0 || rootWid < 0 || rootWid == eventWid
                if (widOk && (pkg == null || rootPkg == null || rootPkg == pkg)) return node
                try { node!!.recycle() } catch (_: Exception) { }
            }
        } catch (_: Exception) { }
        return try {
            val r = rootInActiveWindow
            val pkg = e.packageName?.toString()
            val rootPkg = try { r?.packageName?.toString() } catch (_: Exception) { null }
            val rootWid = rootWindowId(r)
            val widOk = eventWid < 0 || rootWid < 0 || rootWid == eventWid
            if (r != null && (!widOk ||
                    (pkg != null && rootPkg != null && rootPkg != pkg))
            ) {
                try { r.recycle() } catch (_: Exception) { }
                null
            } else r
        } catch (_: Exception) { null }
    }

    private fun onAccessibilityGuard(
        e: AccessibilityEvent, rootOverride: AccessibilityNodeInfo? = null,
        force: Boolean = false
    ) {
        if (rootOverride != null) {
            onAccessibilityGuardInner(e, rootOverride, force)
            return
        }
        val root = eventWindowRoot(e) ?: return
        try {
            onAccessibilityGuardInner(e, root, force)
        } finally {
            try { root.recycle() } catch (_: Exception) { }
        }
    }

    private fun onAccessibilityGuardInner(
        e: AccessibilityEvent, rootOverride: AccessibilityNodeInfo? = null,
        force: Boolean = false
    ) {
        val type = e.eventType
        if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            type != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        ) return
        val pkg = e.packageName?.toString() ?: return
        val wid = guardWindowId(e, rootOverride)
        val clsEarly = e.className?.toString() ?: ""
        // Batch 2 (item 3): per-window 120 ms throttle; a dropped
        // content scan is rechecked, never lost on a static page.
        if (type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            if (guardThrottled("a11y", pkg, wid, 120, force, clsEarly)) return
        } else {
            stampGuardScan("a11y", pkg, wid)
        }
        // Build 169: the Settings SEARCH screen is not the Accessibility
        // page. Searching shows "powerlock" in the search box and
        // "accessibility" in a suggestion row below it, which used to
        // kick Home even though the user never opened the service page.
        // A search activity class is a definite search list: never
        // kick. Batch 2 (item 4): any editable field on screen no
        // longer exempts the whole guard - only a search shape
        // does, and never over the PowerLock switch row or a
        // turn-off dialog (see below).
        val root = rootOverride ?: rootInActiveWindow ?: return
        val sb = StringBuilder()
        collectVisibleText(root, sb)
        if (sb.isEmpty()) return
        val text = normaliseName(sb.toString())
        // Batch 1 (item 10): Hindi/Arabic Accessibility words too -
        // a Hindi/Arabic Settings page named none of the old words,
        // so only the PowerLock-row switch could catch it and the
        // generic turn-off dialog escaped entirely.
        val a11yWordEarly = text.contains("accessibility") ||
            text.contains(normaliseName("অ্যাক্সেসিবিলিটি")) ||
            text.contains(normaliseName("सुलभता")) ||
            text.contains(normaliseName("एक्सेसिबिलिटी")) ||
            text.contains(normaliseName("अभिगम्यता")) ||
            text.contains(normaliseName("إمكانية الوصول")) ||
            text.contains(normaliseName("تسهيلات الاستخدام"))
        // Confirmation dialog pre-opened before the lock engaged: it may
        // not name PowerLock or Accessibility ("Turn off this service?"
        // + Cancel/Turn off buttons). During a lock, a guarded-package
        // dialog offering to turn a service off is blocked either way.
        val turnOffWord = text.contains("turnoff") || text.contains("disable") ||
            text.contains(normaliseName("বন্ধ করুন")) || text.contains(normaliseName("বন্ধ করো")) ||
            text.contains(normaliseName("बंद करें")) || text.contains(normaliseName("बंद करो")) ||
            text.contains(normaliseName("अक्षम")) ||
            text.contains(normaliseName("إيقاف")) ||
            text.contains(normaliseName("تعطيل")) ||
            text.contains(normaliseName("إلغاء تفعيل"))
        // A bare "Disable / Turn off" dialog is NOT enough: Settings
        // shows those for other apps and features too ("Disable this
        // app?", "Turn off notifications?"), and the old gate kicked
        // HOME for every one of them in a guarded package. Require a
        // service signal as well - the real confirmation either names
        // PowerLock, names Accessibility, or says "service" ("Turn off
        // this service?"). Dialog shape alone proves nothing about
        // WHAT is being turned off, so it no longer counts here.
        val serviceWord = text.contains("service") ||
            text.contains(normaliseName("সার্ভিস")) ||
            text.contains(normaliseName("सेवा")) ||
            text.contains(normaliseName("خدمة"))
        // Batch 2 (item 4): shape decides the exemptions. A search
        // shape (search box over a list / focused) is the search
        // list - no kick - UNLESS the PowerLock switch row or a
        // turn-off dialog shape is present: that is the real page
        // or confirmation, and an editable field elsewhere on it
        // must not exempt it.
        val shape = pageShape(root)
        // Search class + real search shape exempts; a dialog or
        // PowerLock switch row under a search-named class does not.
        if (clsEarly.contains("search", ignoreCase = true) &&
            !shape.dialog && !shape.switchRowPowerLock &&
            (shape.searchShape() || shape.editable)
        ) return
        val a11yClassEarly = clsEarly.contains("accessibility", ignoreCase = true)
        val dialogTurnOff = shape.dialog && turnOffWord &&
            (serviceWord || a11yWordEarly || a11yClassEarly ||
                text.contains("powerlock"))
        if (shape.searchShape() && !shape.switchRowPowerLock &&
            !dialogTurnOff
        ) return
        // A turn-off dialog for another feature (Bluetooth, Wi-Fi,
        // Location, hotspot...) is not the Accessibility service
        // confirmation: it names that feature IN ITS TITLE and
        // never PowerLock / Accessibility. Batch 2 (item 4): the
        // feature word counts only in the title zone - a service
        // confirmation whose DESCRIPTION mentions location/Wi-Fi/
        // Bluetooth (what the service can access) used to be
        // exempted by that mention and escaped. "Location
        // service" as a title still counts as the other feature,
        // so the service word does not veto this exclusion.
        val otherFeatureDialog = !text.contains("powerlock") && !a11yWordEarly &&
            !a11yClassEarly && !shape.switchRowPowerLock &&
            (otherFeatureInTitle(shape.titleNorm) ||
                otherFeatureInTitle(shape.questionTitleNorm))
        if (otherFeatureDialog) return
        if (!text.contains("powerlock")) {
            if (!(turnOffWord && (a11yWordEarly || serviceWord ||
                    clsEarly.contains("accessibility", ignoreCase = true)))) return
        }
        // App info page, not the Accessibility page: it carries its own
        // dangerous-action words and must stay open when the guard is off.
        if (!shape.switchRowPowerLock &&
            (text.contains("forcestop") || text.contains("clearstorage") ||
            text.contains("cleardata") || text.contains("clearcache") ||
            text.contains(normaliseName("बलपूर्वक रोकें")) ||
            text.contains(normaliseName("स्टोरेज साफ़")) ||
            text.contains(normaliseName("कैश साफ़")) ||
            text.contains(normaliseName("فرض الإيقاف")) ||
            text.contains(normaliseName("مسح مساحة التخزين")) ||
            text.contains(normaliseName("مسح ذاكرة التخزين")))
        ) return
        val a11yWord = a11yWordEarly
        val cls = e.className?.toString() ?: ""
        val a11yClass = cls.contains("accessibility", ignoreCase = true)
        if (!a11yWord && !a11yClass && !shape.switchRowPowerLock &&
            !(turnOffWord && (serviceWord || text.contains("powerlock")))) return
        val now = SystemClock.uptimeMillis()
        if (now - lastA11yAction < 100) {
            // Batch 2 (item 3): action-throttle drop is rechecked,
            // not lost on a static page.
            scheduleGuardRecheck(
                "a11y", pkg, wid, 100 - (now - lastA11yAction) + 20, clsEarly
            )
            return
        }
        lastA11yAction = now
        Extra.logAttempt(this, "accessibility", pkg)
        performGlobalAction(GLOBAL_ACTION_HOME)
    }

    /**
     * Build 190: a synthetic dialog class when [root]'s tree is a
     * dialog, else null. AccessibilityWindowInfo carries no class and
     * a dialog window's root is often a plain FrameLayout, so the
     * rescan lost the dialog signal and a pre-opened
     * generic "Turn off this service?" confirmation could escape.
     * Two signals, either is enough: a descendant node whose class
     * names a dialog (AlertDialog and friends), or a tight
     * confirmation structure — a small tree (at most 80 nodes, at most
     * 10 text nodes) with 2-3 clickable text Buttons and no Switch,
     * editable field, or scrolling list. A full Settings page is far
     * bigger and carries switches/lists, so it never matches the
     * structure signal. Bounded walk, nodes recycled as it goes.
     */
    private fun dialogLikeClass(root: AccessibilityNodeInfo): String? {
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.add(root)
        var used = 0
        var buttons = 0
        var textNodes = 0
        var hasSwitch = false
        var hasEditable = false
        var hasList = false
        try {
            while (stack.isNotEmpty() && used < 300) {
                val n = stack.removeFirst()
                used++
                try {
                    val cls = n.className?.toString() ?: ""
                    if (cls.contains("dialog", ignoreCase = true) ||
                        cls.contains("alertdialog", ignoreCase = true)
                    ) return "android.app.AlertDialog"
                    if (isSwitchClass(cls)) hasSwitch = true
                    if (n.isEditable) hasEditable = true
                    if (cls.contains("RecyclerView") || cls.contains("ListView") ||
                        cls.contains("ScrollView")
                    ) hasList = true
                    val nodeText = n.text?.toString()?.trim() ?: ""
                    if (nodeText.isNotEmpty()) textNodes++
                    if (cls.endsWith("Button") && !cls.contains("ImageButton") &&
                        n.isClickable && nodeText.isNotEmpty()
                    ) buttons++
                    for (i in 0 until n.childCount) {
                        try { n.getChild(i)?.let { stack.add(it) } } catch (_: Exception) { }
                    }
                } catch (_: Exception) {
                } finally {
                    if (n !== root) {
                        try { n.recycle() } catch (_: Exception) { }
                    }
                }
            }
        } catch (_: Exception) {
        } finally {
            while (stack.isNotEmpty()) {
                val x = stack.removeFirst()
                if (x !== root) {
                    try { x.recycle() } catch (_: Exception) { }
                }
            }
        }
        // Editable inside the dialog does not veto (item 4).
        if (used <= 80 && buttons in 2..3 && textNodes <= 10 &&
            !hasSwitch && !hasList
        ) return "android.app.AlertDialog"
        // Embedded confirm in a larger page (no dialog class,
        // no separate window) still counts as a dialog.
        if (hasEmbeddedDialog(root)) return "android.app.AlertDialog"
        return null
    }

    /** True when the row holding this Switch names PowerLock. Walks up at
     *  most 2 levels: the Switch's parent is usually its row, or a bare
     *  widget frame holding only the Switch — in that case the row is the
     *  grandparent. A level only counts as the row when its subtree text
     *  names PowerLock (checkRowText); a wrapper level (no text at all)
     *  falls through to the next level, a real row with another label
     *  stops the walk so a big container above it is never consulted. */
    private fun switchRowNamesPowerLock(sw: AccessibilityNodeInfo): Boolean {
        try {
            // The switch's own label/description may name the app
            // ("PowerLock, On") with no separate row text at all.
            val own = normaliseName(
                (sw.text?.toString() ?: "") + " " +
                    (sw.contentDescription?.toString() ?: "")
            )
            if (own.contains("powerlock")) return true
            // Verification edges (item 4): walk up to 4 ancestors -
            // some OEM rows nest the switch two wrapper frames
            // deep - but a level only counts as THE row when its
            // subtree holds exactly this one switch; a list
            // container naming PowerLock in another row (several
            // switches) never counts, and a real other-labelled
            // single-switch row stops the walk.
            var node: AccessibilityNodeInfo? =
                try { sw.parent } catch (_: Exception) { null }
            var level = 0
            while (node != null && level < 4) {
                level++
                val current: AccessibilityNodeInfo = node
                var next: AccessibilityNodeInfo? = null
                try {
                    val r = checkRowText(current)
                    if (r == 1) return true
                    if (r != 2) return false
                    next = try { current.parent } catch (_: Exception) { null }
                } finally {
                    try { current.recycle() } catch (_: Exception) { }
                }
                node = next
            }
            if (node != null) {
                try { node.recycle() } catch (_: Exception) { }
            }
        } catch (_: Exception) {
        }
        return false
    }

    /** Checks one level's subtree text. Returns 1 when it names
     *  PowerLock (or the app's own label/package) AND holds
     *  exactly one switch, 2 when the subtree is only a wrapper
     *  (few nodes, no text, one switch) so the walk may continue
     *  upward, 0 otherwise. A subtree bigger than 40 nodes is
     *  never a row. A Switch's own On/Off text is state, not a
     *  label, and is ignored; its description is not. */
    private fun checkRowText(node: AccessibilityNodeInfo): Int {
        val sb = StringBuilder()
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.add(node)
        var seen = 0
        var switches = 0
        var hasText = false
        try {
            while (stack.isNotEmpty()) {
                val n = stack.removeFirst()
                seen++
                if (seen > 40) return 0
                try {
                    val cls = n.className?.toString() ?: ""
                    if (isSwitchClass(cls)) {
                        switches++
                        if (switches > 1) return 0
                        n.contentDescription?.let {
                            if (it.isNotEmpty()) {
                                hasText = true
                                sb.append(it).append(' ')
                            }
                        }
                    } else if (!n.isPassword) {
                        n.text?.let { if (it.isNotEmpty()) { hasText = true; sb.append(it).append(' ') } }
                        n.contentDescription?.let { if (it.isNotEmpty()) { hasText = true; sb.append(it).append(' ') } }
                    }
                    for (i in 0 until n.childCount) {
                        try { n.getChild(i)?.let { stack.add(it) } } catch (_: Exception) { }
                    }
                } catch (_: Exception) {
                } finally {
                    if (n !== node) {
                        try { n.recycle() } catch (_: Exception) { }
                    }
                }
            }
        } catch (_: Exception) {
        } finally {
            while (stack.isNotEmpty()) {
                val x = stack.removeFirst()
                if (x !== node) {
                    try { x.recycle() } catch (_: Exception) { }
                }
            }
        }
        if (switches != 1) return 0
        val norm = normaliseName(sb.toString())
        if (norm.contains("powerlock") ||
            norm.contains(normaliseName(packageName))
        ) return 1
        val ownLabel = normaliseName(appLabel(packageName))
        if (ownLabel.length >= 3 && norm.contains(ownLabel)) return 1
        if (!hasText && seen <= 8) return 2
        return 0
    }

    /** Protected apps' labels, cached and rebuilt when the list changes or
     *  when the cache is older than 60 s (build 153). */
    private fun uninstallProtectLabels(): Map<String, String> {
        val pkgs = Extra.uninstallProtectApps(this)
        // Build 153: a label lookup that failed at cache-build time (app not
        // installed yet, or mid-update) used to stay wrong forever — the set
        // never changed, so the cache never rebuilt. The 60 s expiry bounds
        // staleness to one minute. This runs only on uninstall attempts and
        // the 100 ms repeat ticks, so there is no background timer here and
        // no battery or heat cost.
        if (pkgs == uninstallProtectPkgs &&
            SystemClock.uptimeMillis() - uninstallProtectLabelsBuiltAt < 60000
        ) return uninstallProtectLabels
        uninstallProtectPkgs = pkgs
        val pm = packageManager
        val map = HashMap<String, String>()
        for (pkg in pkgs) {
            val label = try {
                pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
            } catch (_: Exception) {
                ""
            }
            if (label.isNotBlank()) map[pkg] = label
        }
        // Build 121: PowerLock itself is always protected — uninstalling it
        // must be blocked even if device admin is off and even if the user
        // never added it to the list. The own-package skip in
        // onUninstallAttempt only skips PowerLock's OWN screens (the
        // confirm dialog lives in the launcher / installer / Play Store,
        // never inside PowerLock), so adding the own label cannot false-fire
        // on the app's own Settings pages.
        try {
            val ownLabel = pm.getApplicationLabel(pm.getApplicationInfo(packageName, 0)).toString()
            if (ownLabel.isNotBlank()) map[packageName] = ownLabel
        } catch (_: Exception) { }
        uninstallProtectLabels = map
        uninstallProtectLabelsBuiltAt = SystemClock.uptimeMillis()
        return map
    }

    /**
     * Finds the protected app whose uninstall dialog is showing, or null.
     * Two gates in one pass over the nodes that mention "Uninstall":
     *  - a real Uninstall button: a Button, a clickable node, or a TextView
     *    inside a clickable row/container (how Vivo draws its dialog buttons
     *    and long-press menu items). The node's text must be exactly
     *    "Uninstall" — a chat message that merely mentions the word has a
     *    much longer text and never matches, so plain words on the screen
     *    can no longer trigger the block (that used to kick the user out of
     *    the Muse app itself). The one-level parent walk is safe because of
     *    that exact-text gate: a message bubble may be clickable, but its
     *    text is never exactly "Uninstall".
     *  - the dialog title naming the app: a node whose text starts with
     *    "Uninstall"/"আনইনস্টল" and contains a protected label, e.g.
     *    Uninstall "BlockP"? This is the gate that stops the false fires:
     *    a home-screen icon label, a chat message or an app list can show
     *    the same name anywhere on the screen, but only the uninstall
     *    dialog titles it "Uninstall <name>?". So an app NOT in the list is
     *    never blocked — its dialog title names it, not the protected app.
     * The label is read from the title node directly, so no full-window
     * text collection is needed here (that was the slow part).
     */
    // Normalise for text matching: lowercase, letters and digits only.
    // "X Browser -Light & Super fast" becomes "xbrowserlightsuperfast",
    // so the installed label "XBrowser" matches the Store listing name.
    private fun normaliseName(s: String): String {
        val sb = StringBuilder()
        for (ch in s) {
            if (ch.isLetterOrDigit()) sb.append(ch.lowercaseChar())
        }
        return sb.toString()
    }

    // Protected app whose name appears anywhere in the normalised page text,
    // or null. Used to REMEMBER which protected app's Store page is open,
    // so the generic "Uninstall this app?" dialog can be blocked later.
    private fun playStorePagePkg(pageText: String, labels: Map<String, String>): String? {
        for ((pkg, label) in labels) {
            val normLabel = normaliseName(label)
            if (normLabel.length >= 3 && pageText.contains(normLabel)) return pkg
        }
        return null
    }

    // ---- Batch 1 (items 10/11): uninstall words in Hindi/Arabic ----
    // Exact button texts only for the button gate: a chat message or
    // article mentioning the word never has a node whose whole text
    // is exactly the button label inside a clickable row. Arabic
    // cancel is a prefix of the Arabic uninstall phrase, so exact
    // matching is what keeps the two apart.
    private fun isUninstallExactText(text: String): Boolean {
        val t = text.trim()
        return t.equals("Uninstall", ignoreCase = true) ||
            t == "আনইনস্টল" || t == "আনইনস্টল করুন" || t == "আনইনস্টল করো" ||
            t == "अनइंस्टॉल" || t == "अनइंस्टॉल करें" || t == "अनइंस्टॉल करो" ||
            t == "हटाएं" || t == "हटाएँ" ||
            t == "إلغاء التثبيت" || t == "إلغاء تثبيت" || t == "حذف"
    }

    /** Build 246: exact launcher-menu "App info" item texts.
     *  Exact only, like the Uninstall gate - a page merely
     *  mentioning app info never matches. */
    private fun isAppInfoExactText(text: String): Boolean {
        val t = text.trim()
        return t.equals("App info", ignoreCase = true) ||
            t.equals("Application info", ignoreCase = true) ||
            t == "অ্যাপের তথ্য" || t == "অ্যাপ তথ্য" ||
            t == "ऐप जानकारी" || t == "ऐप की जानकारी" ||
            t == "एप्लिकेशन जानकारी" ||
            t == "معلومات التطبيق" || t == "معلومات حول التطبيق"
    }

    private fun isCancelExactText(text: String): Boolean {
        val t = text.trim()
        return t.equals("Cancel", ignoreCase = true) || t == "বাতিল" ||
            t == "रद्द करें" || t == "रद्द" || t == "إلغاء"
    }

    /** Confirm buttons some managers use instead of an Uninstall
     *  button ("Uninstall X?" + OK/Cancel). Only ever trusted
     *  together with a title naming a protected app, or the generic
     *  phrase plus a protected label. */
    private fun isConfirmExactText(text: String): Boolean {
        val t = text.trim()
        return t.equals("OK", ignoreCase = true) ||
            t.equals("Yes", ignoreCase = true) ||
            t == "ঠিক আছে" || t == "হ্যাঁ" ||
            t == "ठीक है" || t == "हाँ" ||
            t == "موافق" || t == "نعم"
    }

    /** True when [text] carries an uninstall term in any covered
     *  language (normalised, so punctuation/spacing/vowel signs
     *  cannot break it). */
    private fun containsUninstallTerm(text: String): Boolean {
        val norm = normaliseName(text)
        if (norm.isEmpty()) return false
        return norm.contains("uninstall") ||
            norm.contains(normaliseName("আনইনস্টল")) ||
            norm.contains(normaliseName("अनइंस्टॉल")) ||
            norm.contains(normaliseName("إلغاء التثبيت")) ||
            norm.contains(normaliseName("إلغاء تثبيت")) ||
            norm.contains(normaliseName("حذف")) ||
            norm.contains(normaliseName("हटाएं")) ||
            norm.contains(normaliseName("हटाएँ"))
    }

    /** The generic "uninstall this app?" phrase in any covered
     *  language, on normalised text. Word-order variants count:
     *  an uninstall term plus the word for app in the same text. */
    private fun hasGenericUninstallPhrase(normText: String): Boolean {
        if (normText.contains("uninstallthisapp")) return true
        val bn = normText.contains(normaliseName("আনইনস্টল")) &&
            normText.contains(normaliseName("অ্যাপ"))
        val hi = normText.contains(normaliseName("अनइंस्टॉल")) &&
            normText.contains(normaliseName("ऐप"))
        val ar = (normText.contains(normaliseName("إلغاء تثبيت")) ||
            normText.contains(normaliseName("إلغاء التثبيت"))) &&
            normText.contains(normaliseName("التطبيق"))
        return bn || hi || ar
    }

    private fun hasCancelWord(normText: String): Boolean {
        return normText.contains("cancel") ||
            normText.contains(normaliseName("বাতিল")) ||
            normText.contains(normaliseName("रद्द")) ||
            normText.contains(normaliseName("إلغاء"))
    }

    /** Protected label inside [text], normalised on both sides so
     *  a renamed/punctuated label ("X-Browser!" vs "XBrowser")
     *  still matches; very short labels fall back to exact
     *  containment so a 1-2 letter label cannot match everywhere. */
    private fun labelInText(text: String, labels: Map<String, String>): String? {
        val normText = normaliseName(text)
        for ((pkg, label) in labels) {
            val normLabel = normaliseName(label)
            if (normLabel.length >= 3 && normText.contains(normLabel)) return pkg
            if (normLabel.length in 1..2 && text.contains(label)) return pkg
        }
        return null
    }

    private fun nodeClickableLike(n: AccessibilityNodeInfo): Boolean {
        if (n.isClickable) return true
        val cn = n.className?.toString()
        if (cn == "android.widget.Button" || cn == "android.widget.ImageButton") return true
        // Vivo/manager dialog buttons are often a TextView inside a
        // clickable row - the parent counts. Safe only because the
        // caller gates on exact button text first.
        val parent = try { n.parent } catch (_: Exception) { null }
        if (parent != null) {
            val clickable = try { parent.isClickable } catch (_: Exception) { false }
            try { parent.recycle() } catch (_: Exception) { }
            if (clickable) return true
        }
        return false
    }

    /**
     * Build 151: the uninstall-confirm dialog names no app, and the
     * dialog window is the active root — so the protected app's Store
     * page behind the dialog is invisible to the active-root scan.
     * Scan every window instead (flagRetrieveInteractiveWindows): the
     * underlying Store/installer page still lists the protected app's
     * label, so a fast tap on Uninstall — before the 10 ms page poll
     * could remember the page — is still caught. Returns the protected
     * package, or null when no window names one (then the dialog is
     * NOT blocked: a non-protected app must still uninstall normally).
     * Only windows of the SAME package as the dialog ([dialogPkg])
     * count. Batch 1 (item 13): when the dialog window is known,
     * the candidate page must also OVERLAP it on screen - the page
     * behind a dialog overlaps it, the other split-screen pane of
     * the same package does not, so a protected label listed in
     * that pane no longer blocks this pane's uninstall. Unknown
     * bounds keep the old same-package behaviour.
     */
    private fun findProtectedLabelInAllWindows(
        labels: Map<String, String>, dialogPkg: String, dialogWindowId: Int = -1
    ): String? {
        val wins = try { windows } catch (_: Exception) { return null } ?: return null
        var dialogBounds: Rect? = null
        if (dialogWindowId >= 0) {
            for (w in wins) {
                try {
                    if (w.id == dialogWindowId) {
                        val b = Rect()
                        try { w.getBoundsInScreen(b) } catch (_: Exception) { }
                        if (!b.isEmpty) dialogBounds = b
                    }
                } catch (_: Exception) { }
            }
        }
        for (w in wins) {
            val wr = try { w.root } catch (_: Exception) { null }
            if (wr == null) {
                try { w.recycle() } catch (_: Exception) { }
                continue
            }
            try {
                if (dialogWindowId >= 0 && w.id == dialogWindowId) continue
                if (wr.packageName?.toString() != dialogPkg) continue
                if (dialogBounds != null) {
                    val b = Rect()
                    try { w.getBoundsInScreen(b) } catch (_: Exception) { }
                    if (!b.isEmpty && !Rect.intersects(b, dialogBounds)) continue
                }
                val sb = StringBuilder()
                collectVisibleText(wr, sb)
                if (sb.isNotEmpty()) {
                    val hit = playStorePagePkg(normaliseName(sb.toString()), labels)
                    if (hit != null) return hit
                }
            } catch (_: Exception) {
            } finally {
                try { wr.recycle() } catch (_: Exception) { }
                try { w.recycle() } catch (_: Exception) { }
            }
        }
        return null
    }

    /**
     * Build 152: is the protected app's uninstall CONFIRM dialog still on
     * screen (any window)? The dialog text is the generic phrase +
     * Cancel (Store / installer / manager, any covered language), or
     * its title names the protected app. The page behind the dialog
     * also names the label, so a bare label check would keep firing
     * Back on the page itself — only the dialog counts here.
     * Returns the dialog window's focus state (1 focused, 0 known
     * non-focused pane/PiP), or -1 when no dialog is showing, so
     * the repeat-Back loop presses Back only into the pane that
     * actually holds the dialog (batch 1, item 13).
     */
    private fun uninstallDialogFocusState(labels: Map<String, String>): Int {
        val wins = try { windows } catch (_: Exception) { return -1 } ?: return -1
        val focusedIds = focusedWindowIds()
        var result = -1
        for (w in wins) {
            val wr = try { w.root } catch (_: Exception) { null }
            if (wr == null) {
                try { w.recycle() } catch (_: Exception) { }
                continue
            }
            try {
                var isDialog = false
                val sb = StringBuilder()
                collectVisibleText(wr, sb)
                if (sb.isNotEmpty()) {
                    val t = normaliseName(sb.toString())
                    if (hasGenericUninstallPhrase(t) && hasCancelWord(t)) isDialog = true
                }
                if (!isDialog && findUninstallTarget(wr, labels) != null) isDialog = true
                if (isDialog) {
                    val state = if (focusedIds.contains(w.id)) 1 else 0
                    if (state == 1) return 1
                    result = 0
                }
            } catch (_: Exception) {
            } finally {
                try { wr.recycle() } catch (_: Exception) { }
                try { w.recycle() } catch (_: Exception) { }
            }
        }
        return result
    }

    private fun isUninstallDialogShowing(labels: Map<String, String>): Boolean {
        return uninstallDialogFocusState(labels) >= 0
    }

    /** Title-named uninstall confirm: a node whose text carries an
     *  uninstall term AND a protected label (any word order, any
     *  covered language - Hindi puts the label first, Arabic asks
     *  a full question), plus a real exact Uninstall/OK/Yes button.
     *  The title node is length-capped so a long article/chat text
     *  naming both cannot count. */
    /** Build 245: an exact clickable Uninstall item/button in
     *  [root], targeted search only (fast path). */
    private fun hasExactUninstallButton(root: AccessibilityNodeInfo): Boolean {
        for (word in listOf("Uninstall", "আনইনস্টল", "अनइंस्टॉल", "إلغاء", "حذف")) {
            val nodes = try {
                root.findAccessibilityNodeInfosByText(word)
            } catch (_: Exception) { continue }
            for (n in nodes) {
                try {
                    val texts = ArrayList<String>()
                    n.text?.toString()?.trim()?.let { texts.add(it) }
                    n.contentDescription?.toString()?.trim()?.let { texts.add(it) }
                    if (texts.any { isUninstallExactText(it) } &&
                        nodeClickableLike(n)) return true
                } catch (_: Exception) {
                } finally {
                    try { n.recycle() } catch (_: Exception) { }
                }
            }
        }
        return false
    }

    /** Build 246: an exact clickable "App info" menu item in
     *  [root], targeted search only (fast path, same shape as
     *  hasExactUninstallButton). */
    private fun hasExactAppInfoItem(root: AccessibilityNodeInfo): Boolean {
        for (word in listOf("App info", "অ্যাপের তথ্য", "ऐप जानकारी",
            "معلومات التطبيق")) {
            val nodes = try {
                root.findAccessibilityNodeInfosByText(word)
            } catch (_: Exception) { continue }
            for (n in nodes) {
                try {
                    val texts = ArrayList<String>()
                    n.text?.toString()?.trim()?.let { texts.add(it) }
                    n.contentDescription?.toString()?.trim()?.let { texts.add(it) }
                    if (texts.any { isAppInfoExactText(it) } &&
                        nodeClickableLike(n)) return true
                } catch (_: Exception) {
                } finally {
                    try { n.recycle() } catch (_: Exception) { }
                }
            }
        }
        return false
    }

    private fun findUninstallTarget(root: AccessibilityNodeInfo, labels: Map<String, String>): String? {
        var buttonFound = false
        var hitPkg: String? = null
        // Uninstall terms first; the OK/Yes words (substring
        // searches match half the dictionary) are only searched
        // when a title already named a protected app and no
        // Uninstall button was found - manager scrolling must not
        // pay for them on every content event.
        val searchWords = listOf(
            "Uninstall", "আনইনস্টল", "अनइंस्टॉल", "إلغاء",
            "حذف", "हटाएं", "हटाएँ"
        )
        val confirmWords = listOf("OK", "Yes", "ठीक है", "हाँ", "موافق", "نعم")
        for (word in searchWords + confirmWords) {
            if (word in confirmWords && (hitPkg == null || buttonFound)) continue
            val nodes = try { root.findAccessibilityNodeInfosByText(word) } catch (_: Exception) { continue }
            for (n in nodes) {
                try {
                    val candidates = ArrayList<String>()
                    n.text?.toString()?.trim()?.let { if (it.isNotEmpty()) candidates.add(it) }
                    n.contentDescription?.toString()?.trim()?.let {
                        if (it.isNotEmpty() && !candidates.contains(it)) candidates.add(it)
                    }
                    for (text in candidates) {
                        if (hitPkg == null && text.length <= 160 &&
                            containsUninstallTerm(text)
                        ) {
                            val m = labelInText(text, labels)
                            if (m != null) hitPkg = m
                        }
                        if (!buttonFound &&
                            (isUninstallExactText(text) || isConfirmExactText(text)) &&
                            nodeClickableLike(n)
                        ) {
                            buttonFound = true
                        }
                    }
                } catch (_: Exception) {
                } finally {
                    try { n.recycle() } catch (_: Exception) { }
                }
            }
            if (buttonFound && hitPkg != null) return hitPkg
        }
        return if (buttonFound && hitPkg != null) hitPkg else null
    }

    /** Build 222 + batch 1: strict generic-confirm shape for OEM and
     *  third-party managers/stores: an exact clickable Uninstall (or
     *  OK/Yes) button, an exact Cancel button and the generic
     *  phrase, in any covered language, found by targeted text
     *  search only - no 600-node collect on every app event. */
    private fun hasUninstallConfirmShape(root: AccessibilityNodeInfo): Boolean {
        var actionBtn = false
        var cancelBtn = false
        var phrase = false
        val searchWords = listOf(
            "Uninstall", "আনইনস্টল", "अनइंस्टॉल", "إلغاء",
            "حذف", "हटाएं", "हटाएँ",
            "Cancel", "বাতিল", "रद्द"
        )
        val confirmWords = listOf("OK", "Yes", "ठीक है", "हाँ", "موافق", "نعم")
        for (word in searchWords + confirmWords) {
            // OK/Yes substring searches are expensive and noisy:
            // only when phrase+cancel already matched and no
            // Uninstall button did.
            if (word in confirmWords && !(phrase && cancelBtn && !actionBtn)) continue
            val nodes = try { root.findAccessibilityNodeInfosByText(word) } catch (_: Exception) { continue }
            for (n in nodes) {
                try {
                    val candidates = ArrayList<String>()
                    n.text?.toString()?.trim()?.let { if (it.isNotEmpty()) candidates.add(it) }
                    n.contentDescription?.toString()?.trim()?.let {
                        if (it.isNotEmpty() && !candidates.contains(it)) candidates.add(it)
                    }
                    for (text in candidates) {
                        if (hasGenericUninstallPhrase(normaliseName(text))) phrase = true
                        val exactAction = isUninstallExactText(text) ||
                            isConfirmExactText(text)
                        val exactCancel = isCancelExactText(text)
                        if ((exactAction || exactCancel) && nodeClickableLike(n)) {
                            if (exactAction) actionBtn = true
                            if (exactCancel) cancelBtn = true
                        }
                    }
                } catch (_: Exception) {
                } finally {
                    try { n.recycle() } catch (_: Exception) { }
                }
            }
        }
        return actionBtn && cancelBtn && phrase
    }

    /**
     * Uninstall protection (instant, no lock needed): the installer — or a
     * system screen such as App info — is showing an uninstall confirmation
     * for a protected app: a real clickable "Uninstall" button plus the
     * dialog title naming the app (Uninstall "BlockP"?). The block fires the
     * moment the dialog appears: no 300 ms wait like [onGuarded], only a
     * 1 s dedup against repeats. The user asked for this to be instant
     * because uninstall is the sensitive one. The title gate means an app
     * NOT in the list is never blocked — its dialog names it, not the
     * protected app. Runs for ANY foreground package: on Vivo the long-press
     * uninstall sheet comes from the launcher itself, not the installer, so a
     * guarded-package check never sees it.
     */
    private fun onUninstallAttempt(
        e: AccessibilityEvent, rootOverride: AccessibilityNodeInfo? = null,
        force: Boolean = false
    ): Boolean {
        val type = e.eventType
        // Build 245: long-press on our own launcher icon. The event
        // text/description carries the icon label ("PowerLock 2").
        // service_config now requests typeViewLongClicked - before,
        // this event never reached the service at all.
        if (type == AccessibilityEvent.TYPE_VIEW_LONG_CLICKED) {
            val lpPkg = e.packageName?.toString() ?: return false
            if (lpPkg == packageName) return false
            val lpText = StringBuilder()
            for (t in e.text) lpText.append(t).append(' ')
            e.contentDescription?.let { lpText.append(it) }
            try {
                e.source?.let { src ->
                    src.text?.let { lpText.append(' ').append(it) }
                    src.contentDescription?.let {
                        lpText.append(' ').append(it)
                    }
                    src.recycle()
                }
            } catch (_: Exception) { }
            val lpNorm = normaliseName(lpText.toString())
            // Own icon first, no label-cache rebuild on the race path.
            val lpLabels = if (lpNorm.contains("powerlock")) {
                mapOf(packageName to "PowerLock 2")
            } else {
                uninstallProtectLabels()
            }
            val lpTarget = if (lpNorm.contains("powerlock")) {
                packageName
            } else {
                lpLabels.entries.firstOrNull { (pkg2, label) ->
                    pkg2 != packageName &&
                        normaliseName(label).length >= 3 &&
                        lpNorm.contains(normaliseName(label))
                }?.key
            }
            if (lpTarget == packageName) {
                lastOwnIconLongPressAt = SystemClock.uptimeMillis()
            }
            if (lpTarget != null) {
                lastProtectedIconLongPressAt =
                    SystemClock.uptimeMillis()
                lastProtectedIconLongPressPkg = lpTarget
            } else if (resolveHomePkgs().contains(lpPkg)) {
                // A named non-protected icon long-pressed: its
                // menu must not inherit the protected stamp.
                lastProtectedIconLongPressAt = 0L
                lastProtectedIconLongPressPkg = null
            }
            // Build 245 race fix: the block used to land at the
            // confirm dialog, and a fast long-press -> Uninstall
            // -> OK sequence beat it. During a lock the long-press
            // on a protected icon itself is the trigger: overlay +
            // Back before the menu can even be tapped.
            // Build 247 (user correction): this early block only
            // runs while the "Protect app settings" toggle
            // (অ্যাপ সেটিংস সুরক্ষা) is ON. Toggle OFF: the menu
            // opens normally so App info / permissions stay
            // reachable during a lock; the uninstall confirm
            // dialog below still blocks.
            if (guardOn && lpTarget != null && protectingOrArmed() &&
                resolveHomePkgs().contains(lpPkg)
            ) {
                return showUninstallBlock(
                    lpTarget, lpPkg, guardWindowId(e, null), -1,
                    lpLabels)
            }
            return false
        }
        // Build 245: tap on an exact Uninstall item in the launcher /
        // installer / Settings shortly after long-pressing our icon:
        // cover + Home at once, before the confirm dialog can be
        // tapped. Build 246: the same for an exact "App info" item
        // in the launcher menu after long-pressing our own OR any
        // protected icon - that page holds Uninstall / Force stop /
        // Clear storage, so it is the same bypass one step later.
        // Lock/armed only - with no lock the menu works normally
        // (the confirm-dialog guard below still applies as before),
        // and another app's App info is never touched: no recent
        // protected long-press, no block.
        if (type == AccessibilityEvent.TYPE_VIEW_CLICKED) {
            val cPkg = e.packageName?.toString() ?: return false
            // Build 247: early menu-item block follows the
            // app-settings toggle; OFF = menu taps work, only
            // the confirm dialog blocks (below).
            if (!guardOn) return false
            if (cPkg == packageName || !protectingOrArmed()) return false
            val clickNow = SystemClock.uptimeMillis()
            val recentOwn = clickNow - lastOwnIconLongPressAt < 30000
            val recentProtectedPkg =
                if (clickNow - lastProtectedIconLongPressAt < 30000)
                    lastProtectedIconLongPressPkg else null
            if (!recentOwn && recentProtectedPkg == null) return false
            val parts = ArrayList<String>()
            for (t in e.text) parts.add(t.toString().trim())
            e.contentDescription?.let { parts.add(it.toString().trim()) }
            try {
                e.source?.let { src ->
                    src.text?.toString()?.trim()?.let { parts.add(it) }
                    src.contentDescription?.toString()?.trim()
                        ?.let { parts.add(it) }
                    src.recycle()
                }
            } catch (_: Exception) { }
            val uninstallTap = parts.any { isUninstallExactText(it) }
            val appInfoTap = parts.any { isAppInfoExactText(it) }
            if (!uninstallTap && !appInfoTap) return false
            val fromLauncher = resolveHomePkgs().contains(cPkg)
            // App info fast-block only from the launcher menu;
            // Settings pages keep their existing guards/toggle.
            if (appInfoTap && !uninstallTap && !fromLauncher)
                return false
            if (!fromLauncher &&
                !cPkg.contains("packageinstaller") &&
                !cPkg.contains("installer") &&
                !cPkg.contains("settings")) return false
            val clickTarget = recentProtectedPkg ?: packageName
            try { performGlobalAction(GLOBAL_ACTION_HOME) }
            catch (_: Exception) { }
            return showUninstallBlock(
                clickTarget, cPkg, guardWindowId(e, null), -1,
                uninstallProtectLabels())
        }
        if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            type != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        ) return false
        // Never scan our own screens: an uninstall is confirmed in the launcher
        // or the installer, never inside PowerLocksss. Scanning our own huge
        // Settings tree on every scroll event is what made scrolling stutter
        // after the any-package change — so our own package is skipped here.
        val pkg = e.packageName?.toString() ?: return false
        if (pkg == packageName) return false
        val now = SystemClock.uptimeMillis()
        val wid = guardWindowId(e, rootOverride)
        // Batch 2 (item 3): per-window 50 ms throttle + recheck.
        if (type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            // Build 237: dialog-class events scan after 10 ms,
            // not 50 - the confirm dialog is the block trigger
            // and every ms is tap time for the user.
            // Build 245 race fix: no throttle at all for launcher /
            // installer / Settings windows during a lock - the
            // menu/dialog scan must run on the first event.
            val zeroThrottle = protectingOrArmed() &&
                (resolveHomePkgs().contains(pkg) ||
                    pkg.contains("packageinstaller") ||
                    pkg.contains("installer") ||
                    pkg.contains("settings"))
            val uninstallInterval =
                if ((e.className?.toString() ?: "")
                        .contains("dialog", ignoreCase = true)) 10L else 50L
            if (!zeroThrottle &&
                guardThrottled("uninstall", pkg, wid, uninstallInterval, force,
                    e.className?.toString() ?: "")) return false
        } else {
            stampGuardScan("uninstall", pkg, wid)
        }
        val labels = uninstallProtectLabels()
        if (labels.isEmpty()) return false
        val root = rootOverride ?: eventWindowRoot(e) ?: return false
        val dialogWindowId = rootWindowId(root)
        // Forget the Play Store page once the user has left the Store and
        // is not in an installer dialog. A rescan (rootOverride) walks
        // every window with synthetic events - the other pane's event
        // must not forget the remembered Store page before the Store
        // window itself is scanned.
        if (rootOverride == null &&
            type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && pkg != "com.android.vending" &&
            !pkg.contains("packageinstaller") && !pkg.contains("installer")
        ) {
            lastPlayStoreProtectedPkg = null
        }
        var hitPkg: String? = null
        // Build 245 fast path (launcher long-press menu / drag-to-
        // uninstall zone / generic confirm after our icon long-
        // press): targeted exact-Uninstall search only, no full
        // text collect, so the overlay lands before a fast tap.
        // Lock/armed only for the menu itself; the generic confirm
        // naming no app also counts right after our long-press.
        val recentOwnLongPress =
            SystemClock.uptimeMillis() - lastOwnIconLongPressAt < 30000
        // Build 246: recent protected-icon long-press target, for
        // the App info menu item (own icon stamps this too).
        val recentProtectedTarget =
            if (SystemClock.uptimeMillis() -
                    lastProtectedIconLongPressAt < 30000)
                lastProtectedIconLongPressPkg else null
        // Build 247: menu/drag/App-info-item early paths follow
        // the app-settings toggle. OFF: they stay open for
        // permissions; the confirm-dialog paths further down
        // (generic phrase / findUninstallTarget) still block.
        if (guardOn && protectingOrArmed() &&
            (resolveHomePkgs().contains(pkg) ||
                pkg.contains("packageinstaller") ||
                pkg.contains("installer") ||
                pkg.contains("settings"))
        ) {
            if (hasExactUninstallButton(root) &&
                (recentOwnLongPress || run {
                    val nameSb = StringBuilder()
                    collectVisibleText(root, nameSb)
                    normaliseName(nameSb.toString())
                        .contains("powerlock")
                })
            ) {
                hitPkg = packageName
            } else if (resolveHomePkgs().contains(pkg) &&
                hasExactAppInfoItem(root)
            ) {
                // Build 246: launcher menu showing an exact
                // "App info" item for our own / a protected app:
                // block at menu-open, before the tap can reach
                // the Settings page. Identified by the recent
                // protected long-press, or by the protected
                // name in the menu window itself. A menu for
                // any other app matches neither and stays free.
                if (recentProtectedTarget != null) {
                    hitPkg = recentProtectedTarget
                } else {
                    val menuSb = StringBuilder()
                    collectVisibleText(root, menuSb)
                    val menuText = normaliseName(menuSb.toString())
                    // Name-only path only for a menu-sized window:
                    // a whole home screen (icons behind the menu)
                    // would name protected apps that are not the
                    // menu's target. The recent-long-press path
                    // above has no such limit.
                    hitPkg = if (menuSb.length > 400) {
                        null
                    } else if (menuText.contains("powerlock")) {
                        packageName
                    } else {
                        playStorePagePkg(menuText, labels)
                    }
                }
            }
            if (hitPkg == null && recentOwnLongPress &&
                resolveHomePkgs().contains(pkg)) {
                // Drag-to-uninstall drop zone: a bare Uninstall
                // label, not a button, while our icon is dragged.
                val dragSb = StringBuilder()
                collectVisibleText(root, dragSb)
                if (containsUninstallTerm(dragSb.toString())) {
                    hitPkg = packageName
                }
            }
        }
        if (hitPkg == null && pkg == "com.android.vending") {
            // User's trick (build 92): on a protected app's Store page the
            // screen reads "Uninstall" + "Open"; on the confirm dialog it
            // reads "Uninstall this app?" + "Cancel" + "Uninstall". Text
            // only — no node/button hunting, which is what kept missing
            // the Store's Compose buttons. Scanned every 10 ms (was 100 ms:
            // 100 ms stopped the stutter but the user wants the block as
            // fast as possible; 5 ms caused the stutter, 10 ms is the
            // compromise — fast enough to catch the page the instant its
            // Uninstall button appears, light enough not to lag the Store).
            val playKey = "playuninstall|$pkg|$wid"
            val playLast = guardScanAt[playKey] ?: 0L
            if (force || type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
                now - playLast >= 10
            ) {
                guardScanAt[playKey] = now
                val sb = StringBuilder()
                collectVisibleText(root, sb)
                if (sb.isNotEmpty()) {
                    val pageText = normaliseName(sb.toString())
                    val pagePkg = playStorePagePkg(pageText, labels)
                    if (pagePkg != null) {
                        lastPlayStoreProtectedPkg = pagePkg
                        lastPlayStoreProtectedAt = now
                        // The app's page: its name + Uninstall + Open
                        // (any covered language).
                        val uninstallWord = pageText.contains("uninstall") ||
                            pageText.contains(normaliseName("আনইনস্টল")) ||
                            pageText.contains(normaliseName("अनइंस्टॉल")) ||
                            pageText.contains(normaliseName("إلغاء التثبيت")) ||
                            pageText.contains(normaliseName("إلغاء تثبيت"))
                        val openWord = pageText.contains("open") ||
                            pageText.contains(normaliseName("খুলুন")) ||
                            pageText.contains(normaliseName("खोलें")) ||
                            pageText.contains(normaliseName("فتح"))
                        if (uninstallWord && openWord) {
                            hitPkg = pagePkg
                        }
                    } else if (!hasGenericUninstallPhrase(pageText)) {
                        // Build 153: a Store page with no protected label
                        // clears the remembered page, so a stale memory can
                        // never block a different app's uninstall. The
                        // confirm dialog is excluded: its text names no app,
                        // and it is the remembered page that blocks it.
                        lastPlayStoreProtectedPkg = null
                        lastPlayStoreProtectedAt = 0L
                    }
                    // The confirm dialog: "Uninstall this app?" + "Cancel".
                    // It names no app, so it is blocked from the remembered
                    // page — or, if the user tapped Uninstall before the page
                    // scan could remember the label, from the label right
                    // here in the current text.
                    if (hitPkg == null && hasGenericUninstallPhrase(pageText) &&
                        hasCancelWord(pageText)
                    ) {
                        val fresh = lastPlayStoreProtectedPkg != null &&
                            now - lastPlayStoreProtectedAt < 60000
                        hitPkg = if (fresh) lastPlayStoreProtectedPkg
                            else playStorePagePkg(pageText, labels)
                                // Build 151: fast tap — the poll never
                                // remembered the page, and the dialog names
                                // no app. The Store page behind the dialog
                                // still lists the protected label.
                                ?: findProtectedLabelInAllWindows(labels, pkg, dialogWindowId)
                    }
                }
            } else {
                // 10 ms Store-scan drop: recheck, never lose it
                scheduleGuardRecheck("uninstall", pkg, wid, 30,
                    e.className?.toString() ?: "")
            }
        } else if (pkg.contains("packageinstaller") || pkg.contains("installer") ||
            (pkg.contains("settings") && isSystemApp(pkg)) || resolveHomePkgs().contains(pkg)
        ) {
            // Build 205 (audit B): the confirm-dialog words are only
            // trusted from the installer / system Settings / launcher —
            // an article or help page quoting "Uninstall this app?" in
            // another app no longer false-blocks. The dialog can come
            // from the installer instead of the Store — same words,
            // blocked from the remembered page, or from the label in
            // the current text if the page was never remembered.
            val sb = StringBuilder()
            collectVisibleText(root, sb)
            val pageText = normaliseName(sb.toString())
            if (hasGenericUninstallPhrase(pageText) && hasCancelWord(pageText)) {
                val fresh = lastPlayStoreProtectedPkg != null &&
                    now - lastPlayStoreProtectedAt < 60000
                hitPkg = if (fresh) lastPlayStoreProtectedPkg
                    else playStorePagePkg(pageText, labels)
                        // Build 151: fast tap — the dialog names no app, so
                        // look for the label in the windows behind it.
                        ?: findProtectedLabelInAllWindows(labels, pkg, dialogWindowId)
            }
            // System uninstall dialog / App info: the dialog title names
            // the app (Uninstall "BlockP"?).
            if (hitPkg == null) {
                hitPkg = findUninstallTarget(root, labels)
            }
        } else if (!pkg.contains("systemui") && !pkg.contains("inputmethod") &&
            !pkg.contains("keyboard") && !isBrowser(pkg)
        ) {
            // Build 222 + batch 1 (item 11): OEM managers/stores AND
            // third-party (non-system) app managers, cleaners, file
            // managers and alternative stores show their own confirm
            // from their own package - the old branch required a
            // system app, so a downloaded manager's confirm was
            // missed until (unless) the system installer dialog
            // appeared. Strict gates keep ordinary apps safe: a
            // title naming a protected app plus an exact action
            // button, or the generic phrase shape plus a protected
            // label (this window, a same-package window behind it,
            // or the remembered Store page). A help/article/chat
            // page quoting the words has no such button pair and no
            // title gate, so it cannot false-block; a non-protected
            // app's confirm names no protected label.
            // Cost gate: system apps and manager/store-like packages
            // are checked on state changes (content too for
            // manager-like names); any other app only when the event
            // itself looks like a dialog (dialog class, dialog-like
            // tree on a state change, or event text carrying an
            // uninstall term) - scrolling a chat never pays the
            // targeted searches.
            val managerLike = listOf(
                "appstore", "appmarket", "market", "store", "manager",
                "samsungapps", "mipicks", "securitycenter", "phonemanager",
                "cleaner", "booster", "uninstaller", "appmanager",
                "filemanager", "explorer", "aurora", "fdroid",
                "apkpure", "aptoide", "uptodown", "apkcombo"
            ).any { pkg.contains(it) }
            val cls = e.className?.toString() ?: ""
            val eventText = StringBuilder()
            for (t in e.text) eventText.append(t).append(' ')
            e.contentDescription?.let { eventText.append(it) }
            val dialogEvent = cls.contains("dialog", ignoreCase = true) ||
                containsUninstallTerm(eventText.toString())
            val worthChecking = when {
                managerLike -> true
                isSystemApp(pkg) ->
                    type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED || dialogEvent
                dialogEvent -> true
                // Batch 2 re-verify (item 3): a dedup/throttle
                // recheck is a SYNTHETIC content event with no
                // event text and often a plain activity class,
                // so worthChecking was false and the recheck of
                // a static confirm dialog did nothing. A forced
                // recheck/rescan pays the dialog-shape walk
                // (bounded, occasional) instead.
                force -> dialogLikeClass(root) != null
                type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ->
                    dialogLikeClass(root) != null
                else -> false
            }
            if (worthChecking) {
                hitPkg = findUninstallTarget(root, labels)
                if (hitPkg == null && hasUninstallConfirmShape(root)) {
                    val fresh = lastPlayStoreProtectedPkg != null &&
                        now - lastPlayStoreProtectedAt < 60000
                    if (fresh) {
                        hitPkg = lastPlayStoreProtectedPkg
                    } else {
                        // The dialog window itself may carry the
                        // label (icon + name above the phrase), then
                        // the same-package page behind it.
                        val sb = StringBuilder()
                        collectVisibleText(root, sb)
                        hitPkg = playStorePagePkg(normaliseName(sb.toString()), labels)
                            ?: findProtectedLabelInAllWindows(labels, pkg, dialogWindowId)
                    }
                }
            }
        }
        val target = hitPkg ?: return false
        return showUninstallBlock(target, pkg, wid, dialogWindowId, labels)
    }

    /** Build 245: the uninstall block action itself (overlay at
     *  once + Back at once + repeat), shared by the window scan
     *  and the launcher-menu click fast path. */
    private fun showUninstallBlock(
        target: String, pkg: String, wid: Int, dialogWindowId: Int,
        labels: Map<String, String>
    ): Boolean {
        val now = SystemClock.uptimeMillis()
        // 200 ms dedup (was 1000 ms): a fast re-tap must be blocked too.
        // Batch 2 (item 3): a dedup drop is rechecked after the
        // dedup expires, so a static dialog is not lost.
        if (now - lastUninstallBlock < 200) {
            scheduleGuardRecheck("uninstall", pkg, wid,
                200 - (now - lastUninstallBlock) + 20,
                "")
            return true
        }
        lastUninstallBlock = now
        // Build 237: log AFTER overlay+Back (logAttempt rebuilds a
        // 1000-entry JSON; it used to delay the block screen).
        // Instant block screen, like the power-menu shield: the screen covers
        // the uninstall UI at once, with the protected app's name and a
        // "হোমে ফিরুন" button. Back is pressed at once (0 ms, build 152)
        // and repeated while the dialog is still there, so a fast Uninstall
        // tap can never win — the Play Store page / dialog goes back behind
        // the overlay. No automatic Home — that would hide the screen at
        // once; the user taps the button to go Home.
        // limitBlockActive keeps the screen up without a lock (same as a
        // daily-limit block). The whole block action is try-caught: a throw
        // here would kill the service and Android would show
        // "This service is malfunctioning" — the block must never crash.
        limitBlockActive = true
        try {
            showBlockOverlay(pkg, L.t("Uninstall is blocked", "আনইনস্টল ব্লক করা আছে"), labels[target] ?: target, guard = true)
        } catch (ex: Exception) {
            Log.e(TAG, "uninstall block overlay failed", ex)
            // overlay failed: still block so the uninstall cannot complete
            pressBackForWindow(dialogWindowId)
            Extra.logAttempt(this, "uninstall", target, labels[target] ?: target)
            return true
        }
        // Build 152: Back at once (0 ms, was 300 ms) and again every 100 ms
        // while the dialog is still there; the screen hides only once the
        // dialog is gone (checked 3 s hide, see uninstallOverlayHideChecked).
        // Batch 1: pressBackForWindow - Home instead of Back when the
        // dialog sits in the non-focused split pane.
        uninstallBackTries = 0
        uninstallBackDeadline = now + 5000
        uninstallHideDeadline = now + 10000
        handler.removeCallbacks(uninstallBack)
        handler.removeCallbacks(uninstallBackRepeat)
        pressBackForWindow(dialogWindowId)
        handler.postDelayed(uninstallBackRepeat, 100)
        scheduleBlockOverlayHideChecked() // build 226: generation-armed
        Extra.logAttempt(this, "uninstall", target, labels[target] ?: target)
        return true
    }

    /**
     * DNS change block (build 108, the user's request): if the user opens
     * the Private DNS settings page — or the Wi-Fi static-IP DNS fields —
     * block it and go Back. The phone's Private DNS is the Kahf Guard
     * filter; changing it to Off/Automatic (or another hostname) would
     * bypass the website block. Always-on, like uninstall protection
     * (no lock needed). Toggle: "dns_guard" in Settings.
     */
    /** Batch 1 (item 10): language-independent Private DNS detail
     *  shape - the acronym DNS stays Latin in Hindi/Arabic Settings,
     *  and the detail page is the one with 2+ radio options (Off /
     *  Automatic / provider) plus the editable hostname field. The
     *  Network list and the Settings search list have the bare DNS
     *  row but no radios, so they stay open; a Bluetooth/Wi-Fi
     *  dialog has no DNS text. Wi-Fi static-IP form: several
     *  editable fields with DNS + gateway/IP words. Bounded walk. */
    private fun dnsDetailStructure(root: AccessibilityNodeInfo, pageText: String): Boolean {
        val hasDns = pageText.contains("dns") ||
            pageText.contains(normaliseName("डीएनएस"))
        if (!hasDns) return false
        var radios = 0
        var editables = 0
        var used = 0
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.add(root)
        try {
            while (stack.isNotEmpty() && used < 300) {
                val n = stack.removeFirst()
                used++
                try {
                    val cls = n.className?.toString() ?: ""
                    if (cls.contains("RadioButton")) radios++
                    if (n.isEditable) editables++
                    for (i in 0 until n.childCount) {
                        try { n.getChild(i)?.let { stack.add(it) } } catch (_: Exception) { }
                    }
                } catch (_: Exception) {
                } finally {
                    if (n !== root) {
                        try { n.recycle() } catch (_: Exception) { }
                    }
                }
            }
        } catch (_: Exception) {
        } finally {
            while (stack.isNotEmpty()) {
                val x = stack.removeFirst()
                if (x !== root) {
                    try { x.recycle() } catch (_: Exception) { }
                }
            }
        }
        // Title/field words in any covered language, so a VPN or
        // SIM page that merely mentions DNS beside radios and a
        // search field is not misread as the detail page.
        val privateOrHost = pageText.contains("private") ||
            pageText.contains("hostname") ||
            pageText.contains(normaliseName("প্রাইভেট")) ||
            pageText.contains(normaliseName("হোস্টনেম")) ||
            pageText.contains(normaliseName("निजी")) ||
            pageText.contains(normaliseName("होस्टनाम")) ||
            pageText.contains(normaliseName("الخاص")) ||
            pageText.contains(normaliseName("مضيف"))
        if (radios >= 2 && editables >= 1 && privateOrHost) return true
        val gatewayWord = pageText.contains("gateway") ||
            pageText.contains(normaliseName("गेटवे")) ||
            pageText.contains(normaliseName("البوابة")) ||
            pageText.contains(normaliseName("গেটওয়ে"))
        return editables >= 3 && gatewayWord
    }

    private fun onDnsGuard(
        e: AccessibilityEvent, rootOverride: AccessibilityNodeInfo? = null,
        force: Boolean = false
    ) {
        if (!dnsGuardOn) return
        val pkg = e.packageName?.toString() ?: return
        if (!pkg.contains("settings")) return
        if (pkg == packageName) return
        val type = e.eventType
        if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            type != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        ) return
        val now = SystemClock.uptimeMillis()
        // content-changed fires constantly while scrolling the Settings
        // tree — throttle it to 10 ms (was 120 ms: the page content loads
        // after the state change, and 120 ms was enough time to tap the
        // DNS radio before the block fired). State-changed always runs
        // at once.
        val wid = guardWindowId(e, rootOverride)
        if (type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            if (guardThrottled("dns", pkg, wid, 50, force,
                    e.className?.toString() ?: "")) return
        } else {
            stampGuardScan("dns", pkg, wid)
        }
        // Search screen exclusion, same as the other Settings
        // guards: searching shows the DNS row, it is not the
        // detail page.
        val clsDns = e.className?.toString() ?: ""
        // No search-class exemption here: the detail-page words /
        // structure below decide, so a DNS detail page under a
        // search-named class cannot escape, and the bare search
        // row (no provider words/radios) still stays open.
        val root = rootOverride ?: eventWindowRoot(e) ?: return
        val sb = StringBuilder()
        collectVisibleText(root, sb)
        if (sb.isEmpty()) return
        val pageText = normaliseName(sb.toString())
        // Match detail-page-only text. The bare "Private DNS" row also sits
        // on the Network & internet list — matching it would block the
        // whole list page. Provider/hostname words only appear on the
        // detail page, in English, Bengali, Hindi and Arabic (batch 1,
        // item 10); "dns1" (and its Hindi/Arabic-digit forms) only on
        // the Wi-Fi static-IP form. The structure check covers OEM
        // wording none of the word lists know.
        val providerWord = pageText.contains("privatednsprovider") ||
            pageText.contains(normaliseName("প্রাইভেট DNS প্রদানকারী")) ||
            pageText.contains(normaliseName("निजी DNS प्रदाता")) ||
            pageText.contains(normaliseName("प्रदाता होस्टनाम")) ||
            pageText.contains(normaliseName("موفر DNS الخاص")) ||
            pageText.contains(normaliseName("اسم مضيف موفر"))
        val staticDnsField = pageText.contains("dns1") ||
            pageText.contains("dns١") ||
            pageText.contains(normaliseName("डीएनएस 1")) ||
            pageText.contains(normaliseName("डीएनएस1"))
        val isDnsPage = providerWord || staticDnsField ||
            dnsDetailStructure(root, pageText)
        if (!isDnsPage) return
        // 200 ms dedup (same as uninstall): a fast re-tap must be blocked too
        if (now - lastDnsBlock < 200) {
            scheduleGuardRecheck("dns", pkg, wid,
                200 - (now - lastDnsBlock) + 20, e.className?.toString() ?: "")
            return
        }
        lastDnsBlock = now
        Extra.logAttempt(this, "dns", pkg, "Private DNS")
        // block screen first, Back 100 ms later
        limitBlockActive = true
        try {
            showBlockOverlay(pkg, L.t("DNS change is blocked", "DNS পরিবর্তন ব্লক করা আছে"), "Private DNS", guard = true)
        } catch (ex: Exception) {
            Log.e(TAG, "dns block overlay failed", ex)
            pressBackForWindow(rootWindowId(root))
            return
        }
        handler.removeCallbacks(dnsBack)
        scheduleGuardBack(rootWindowId(root)) // Back into the DNS pane only
        // auto-hide after 3 s (same as the uninstall block screen): the
        // overlay must not stay attached indefinitely, or a Recents swipe
        // leaks it and Android marks the service malfunctioning.
        scheduleBlockOverlayHide() // build 226: generation-armed
    }

    /**
     * Guest / second-user block (build 111): a Guest profile has no
     * PowerLock, so switching to it bypasses every block. The Multiple
     * users page (Settings) is where a Guest is added — block it, and the
     * user switcher that shows the same list. Match detail-page-only
     * text: the bare "Multiple users" row on the System list page has no
     * Guest entry or Add-user button, so it is NOT blocked. Runs for any
     * package (the switcher lives in SystemUI, not Settings).
     */
    private fun onUserGuard(
        e: AccessibilityEvent, rootOverride: AccessibilityNodeInfo? = null,
        force: Boolean = false
    ) {
        if (!userGuardOn) return
        val pkg = e.packageName?.toString() ?: return
        if (pkg == packageName) return
        // Build 222 (A3): scope first - the Multiple users page lives in
        // Settings and the user switcher in SystemUI. Every other app's
        // events used to pay a 600-node text collect every 50 ms.
        if (!pkg.contains("settings") && !pkg.contains("systemui")) return
        val type = e.eventType
        if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            type != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        ) return
        val now = SystemClock.uptimeMillis()
        val wid = guardWindowId(e, rootOverride)
        if (type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            if (guardThrottled("user", pkg, wid, 50, force,
                    e.className?.toString() ?: "")) return
        } else {
            stampGuardScan("user", pkg, wid)
        }
        val root = rootOverride ?: eventWindowRoot(e) ?: return
        // Build 222 (A3): targeted node searches instead of collecting
        // up to 600 nodes. State-changed still runs at once and content
        // keeps the 50 ms throttle, so the block is no later than before.
        // Bengali markers included (normalised comparison, like the
        // install guard) so a Bengali Settings page is caught too.
        val hasUsers = hasMarkerNode(root, listOf("Multiple users", "একাধিক ব্যবহারকারী"))
        if (!hasUsers) return
        val hasGuestOrAdd = hasMarkerNode(
            root, listOf("Guest", "Add user", "অতিথি", "ব্যবহারকারী যোগ")
        )
        if (!hasGuestOrAdd) return
        if (now - lastUserBlock < 200) {
            scheduleGuardRecheck("user", pkg, wid,
                200 - (now - lastUserBlock) + 20, e.className?.toString() ?: "")
            return
        }
        lastUserBlock = now
        Extra.logAttempt(this, "user", pkg, "Guest user")
        limitBlockActive = true
        try {
            showBlockOverlay(pkg, L.t("Guest user is blocked", "Guest ইউজার ব্লক করা আছে"), L.t("Multiple users", "Multiple users"), guard = true)
        } catch (ex: Exception) {
            Log.e(TAG, "user block overlay failed", ex)
            pressBackForWindow(rootWindowId(root))
            return
        }
        handler.removeCallbacks(userBack)
        scheduleGuardBack(rootWindowId(root))
        scheduleBlockOverlayHide() // build 226: generation-armed
    }

    /** Build 222 (A3): true when a node text/contentDescription contains
     * one of [markers] (normalised, so Bengali vowel signs cannot break
     * the match). Targeted search - no full-window collect. */
    private fun hasMarkerNode(root: AccessibilityNodeInfo, markers: List<String>): Boolean {
        for (marker in markers) {
            val normMarker = normaliseName(marker)
            if (normMarker.isEmpty()) continue
            val nodes = try { root.findAccessibilityNodeInfosByText(marker) } catch (_: Exception) { continue }
            var found = false
            for (n in nodes) {
                try {
                    val t = normaliseName(
                        (n.text?.toString() ?: "") + " " + (n.contentDescription?.toString() ?: "")
                    )
                    if (t.contains(normMarker)) found = true
                } catch (_: Exception) {
                } finally {
                    try { n.recycle() } catch (_: Exception) { }
                }
            }
            if (found) return true
        }
        return false
    }

    /**
     * Build 195 (audit A1, user choice: block only NEW Play Store
     * installs, updates keep running). The Store never shows the
     * system installer screen, so the generic guard below cannot see
     * it. Two signals, both lock-gated by the caller:
     * 1. The Install button tap itself (typeViewClicked, added to
     *    service_config): block at once and re-check the staged
     *    sessions a few times as the download starts. An Update tap
     *    is not blocked.
     * 2. Install sessions staged by the Store, checked on every Store
     *    window/content event (throttled 100 ms): a session whose
     *    target package is not installed yet is a new install — try
     *    to abandon the session and block. An already-installed
     *    target is an update and runs. PowerLock itself is blocked
     *    even as an update; allowlisted packages run.
     * Honest limit: the session belongs to the Store, so abandon may
     * be refused and a download already started may still finish —
     * this is best-effort, not the hard wall that blocking the Store
     * outright would be. Browsing the Store is never blocked.
     */
    private fun onPlayStoreInstall(e: AccessibilityEvent, force: Boolean = false) {
        // Build 241 (user order): ALL Play Store install blocking
        // removed - browse/list/app page/Install/update are free
        // during a lock. Only the sideload (third-party APK)
        // guard below remains. Body kept unreachable.
        return
        if (!installGuardOn || !protectingOrArmed()) return
        when (e.eventType) {
            AccessibilityEvent.TYPE_VIEW_CLICKED -> {
                // Build 222 (A1): exact / tightly-limited Install-button
                // match only. The old contains("install") also fired on
                // "Installed" and "1M+ installs" taps - a block + Back
                // for merely touching those labels. Each text part is
                // checked separately so text+description duplication
                // cannot invent a match.
                val parts = ArrayList<String>()
                for (t in e.text) parts.add(normaliseName(t.toString()))
                e.contentDescription?.let { parts.add(normaliseName(it.toString())) }
                if (parts.none { isInstallButtonText(it) }) return
                // Build 222 (A1): an allowlisted app's Install tap is not
                // blocked. The tap itself names no package, so the page
                // is checked for an allowlisted app's label; the staged
                // session is still re-checked by package below, so a
                // same-named different app is abandoned + blocked there.
                if (!playStorePageNamesAllowlisted(
                        eventWindowId(e)
                    )) {
                    blockInstall("com.android.vending", "New app (Play Store)")
                }
                // The session is staged after the tap: re-check as it
                // appears so abandon gets its chance early.
                // Batch 2 (item 8): staging can take longer than
                // 8 s on a slow download - keep re-checking for
                // the session (bounded) so the session-checked
                // overlay can take over when it appears.
                for (delay in longArrayOf(300, 1000, 3000, 8000, 15000, 30000)) {
                    handler.postDelayed(
                        {
                            // Tap rechecks must honour the install
                            // toggle too (item 8), not only the lock.
                            if (installGuardOn && protectingOrArmed()) {
                                checkPlayStoreSessions()
                            }
                        }, delay
                    )
                }
            }
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                // Batch 2 (item 3): per-window 100 ms throttle; a
                // dropped check is rechecked, not lost.
                if (guardThrottled("install", "com.android.vending",
                        guardWindowId(e, null), 100, force,
                        e.className?.toString() ?: "")) return
                // Build 237 (phone test + user choice: Store stays
                // open, only the Install button is blocked). The tap
                // path reacted AFTER the tap and abandonSession is
                // refused for Store-owned sessions, so the download
                // finished under the overlay. Now the button itself
                // is the trigger: a visible exact Install button
                // (and no Update button - an update page stays
                // usable) blocks + Backs before it can be tapped.
                // Browsing pages without an Install button, Open/
                // Uninstall pages and Update pages are untouched.
                val storeRoot = eventWindowRoot(e)
                if (storeRoot != null &&
                    !installOverlayUp("com.android.vending")
                ) {
                    // Build 239 (phone report): a list/search page
                    // shows many Install buttons - browsing it must
                    // stay free, so only a page with exactly ONE
                    // Install button (a single app's page) and no
                    // Update button is pre-blocked. An Install tap
                    // on a list page is still caught by the click
                    // backup above (honest limit: that download
                    // may already have started).
                    val btns = playStoreButtonCounts(storeRoot)
                    if (btns.first == 1 && btns.second == 0 &&
                        !playStorePageNamesAllowlisted(
                            guardWindowId(e, null))
                    ) {
                        blockInstall(
                            "com.android.vending",
                            "New app (Play Store)")
                        return
                    }
                }
                checkPlayStoreSessions()
            }
        }
    }

    /** Build 222 (A1): is this normalised label the real Install button?
     * "install" / "Install app" / "Install now" / "Install <app name>"
     * and the Bengali forms count; "Installed", "installs",
     * "installing", "installation" and the Bengali "installed" form do
     * not. Update/Uninstall never match (different words). */
    private fun isInstallButtonText(norm: String): Boolean {
        if (norm.isEmpty()) return false
        if (norm == normaliseName("ইনস্টল") ||
            norm == normaliseName("ইনস্টল করুন") ||
            norm == normaliseName("ইনস্টল করো") ||
            norm == normaliseName("इंस्टॉल") ||
            norm == normaliseName("इंस्टॉल करें") ||
            norm == normaliseName("इंस्टॉल करो") ||
            norm == normaliseName("تثبيت") ||
            norm == normaliseName("تثبيت التطبيق")
        ) return true
        if (!norm.startsWith("install")) return false
        val rest = norm.substring("install".length)
        if (rest.isEmpty()) return true
        if (rest == "ed" || rest == "s" || rest == "ing" ||
            rest == "ation" || rest == "er" || rest == "ers"
        ) return false
        return true
    }

    /** Build 237/239/240: (visible exact Install buttons, visible
     *  Update buttons) on this Store screen. Build 240 (phone
     *  video: single app page not blocked): one Compose button
     *  exposes BOTH the button node and its child text node with
     *  the same "Install" label, so per-node counting made one
     *  button count 2 and the page looked like a list. Buttons
     *  are now deduped by bounds: nodes whose centres coincide
     *  (parent button + child label) count once; list buttons
     *  sit far apart and still count separately. Bounded walk;
     *  a button-sized node is required when bounds are known,
     *  so a stray "Install" word in body text does not block. */
    private fun playStoreButtonCounts(
        root: AccessibilityNodeInfo
    ): Pair<Int, Int> {
        val installRects = ArrayList<Rect>()
        val updateRects = ArrayList<Rect>()
        var used = 0
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.add(root)
        try {
            while (stack.isNotEmpty() && used < 1500) {
                // Decision already known: list (>=2 Install) or
                // update page - no need to walk the rest.
                if (installRects.size >= 2 ||
                    (installRects.isNotEmpty() &&
                        updateRects.isNotEmpty())
                ) break
                val n = stack.removeFirst()
                used++
                try {
                    if (n.isVisibleToUser) {
                        val texts = listOfNotNull(
                            n.text?.toString(),
                            n.contentDescription?.toString())
                        val norms = texts.map { normaliseName(it) }
                        val nodeInstall = norms.any {
                            isInstallButtonText(it)
                        }
                        val nodeUpdate = !nodeInstall && norms.any {
                            it == "update" ||
                                it == normaliseName("আপডেট") ||
                                it == normaliseName("अपडेट") ||
                                it == normaliseName("تحديث")
                        }
                        if (nodeInstall || nodeUpdate) {
                            val r = Rect()
                            try { n.getBoundsInScreen(r) }
                            catch (_: Exception) { }
                            val sized = r.width() == 0 ||
                                (r.width() >= 70 && r.height() >= 30)
                            if (sized) {
                                val rects = if (nodeInstall) {
                                    installRects
                                } else updateRects
                                // Build 240: same button seen as
                                // parent + child label (centres
                                // coincide) counts once. Unknown
                                // bounds count once per type.
                                val dup = rects.any { o ->
                                    (o.width() == 0 && r.width() == 0) ||
                                        (o.width() > 0 && r.width() > 0 &&
                                            kotlin.math.abs(
                                                o.centerX() - r.centerX()
                                            ) <= 40 &&
                                            kotlin.math.abs(
                                                o.centerY() - r.centerY()
                                            ) <= 40)
                                }
                                if (!dup) rects.add(Rect(r))
                            }
                        }
                    }
                    for (i in 0 until n.childCount) {
                        try { n.getChild(i)?.let { stack.add(it) } }
                        catch (_: Exception) { }
                    }
                } catch (_: Exception) {
                } finally {
                    if (n !== root) {
                        try { n.recycle() } catch (_: Exception) { }
                    }
                }
            }
        } catch (_: Exception) {
        } finally {
            while (stack.isNotEmpty()) {
                val x = stack.removeFirst()
                if (x !== root) {
                    try { x.recycle() } catch (_: Exception) { }
                }
            }
        }
        return installRects.size to updateRects.size
    }

    /** Build 237: an install guard overlay for [pkg] is already
     *  the visible top - do not re-show/re-log every content event. */
    private fun installOverlayUp(pkg: String): Boolean {
        val top = overlayStack.lastOrNull() ?: return false
        return top.guard && top.pkg == pkg && isBlockOverlayAttached()
    }

    /** Build 222 (A1): does any window's text name an install-allowlisted
     * app (remembered label, installed label, or package)? Used only to
     * spare the Install TAP block; the session check by package remains
     * the authority. PowerLock itself is never allowlisted here. */
    private fun playStorePageNamesAllowlisted(tapWindowId: Int = -1): Boolean {
        val allow = Extra.installAllowApps(this).filter { it != packageName }
        if (allow.isEmpty()) return false
        val needles = ArrayList<String>()
        for (pkg in allow) {
            Extra.installAllowLabel(this, pkg)?.let { needles.add(normaliseName(it)) }
            try {
                val ai = packageManager.getApplicationInfo(pkg, 0)
                needles.add(normaliseName(packageManager.getApplicationLabel(ai).toString()))
            } catch (_: Exception) { }
            needles.add(normaliseName(pkg))
        }
        val valid = needles.filter { it.length >= 3 }
        if (valid.isEmpty()) return false
        val wins = try { windows } catch (_: Exception) { null } ?: return false
        // Batch 1 (item 13): only the tapped pane counts - an
        // allowlisted label in the other split pane must not spare
        // this pane's Install tap. Unknown tap window: focused
        // Store windows only, falling back to any Store window
        // when none reports focus (single-window behaviour).
        val focusedIds = focusedWindowIds()
        var anyFocusedStore = false
        for (w in wins) {
            var wr0: AccessibilityNodeInfo? = null
            try {
                wr0 = try { w.root } catch (_: Exception) { null }
                if (focusedIds.contains(w.id) &&
                    wr0?.packageName?.toString() == "com.android.vending"
                ) anyFocusedStore = true
            } catch (_: Exception) {
            } finally {
                try { wr0?.recycle() } catch (_: Exception) { }
            }
        }
        for (w in wins) {
            val wr = try { w.root } catch (_: Exception) { null }
            if (wr == null) {
                try { w.recycle() } catch (_: Exception) { }
                continue
            }
            try {
                if (wr.packageName?.toString() != "com.android.vending") continue
                if (tapWindowId >= 0 && w.id != tapWindowId) continue
                if (tapWindowId < 0 && anyFocusedStore &&
                    !focusedIds.contains(w.id)
                ) continue
                val sb = StringBuilder()
                collectVisibleText(wr, sb)
                val pageText = normaliseName(sb.toString())
                if (valid.any { pageText.contains(it) }) return true
            } catch (_: Exception) {
            } finally {
                try { wr.recycle() } catch (_: Exception) { }
                try { w.recycle() } catch (_: Exception) { }
            }
        }
        return false
    }

    /** Build 222 (A1): background-staged Play Store installs. Called on
     * accessibility events (any app) and from the 30 s ticker; throttled
     * to once per 5 s, lock + install-guard gated, so battery cost is one
     * small session-list IPC per 5 s only while a lock runs. */
    private fun maybeCheckBackgroundInstallSessions() {
        // Build 241: no background Play Store session checks.
        return
        if (!installGuardOn) return
        if (!protectingOrArmed()) return
        val now = SystemClock.uptimeMillis()
        if (now - lastBgInstallCheck < 5000) {
            // Batch 2 (items 3/8): reschedule once at expiry - a
            // session staged on a static screen must not wait for
            // the next event or the 30 s ticker.
            scheduleGuardRecheck("bgsession", "com.android.vending", -1,
                5000 - (now - lastBgInstallCheck) + 50)
            return
        }
        lastBgInstallCheck = now
        checkPlayStoreSessions(background = true)
    }

    /** Batch 2 (item 8): is this Play Store session one the lock
     *  blocks? New installs and a PowerLock update, yes; an update
     *  of another installed app and allowlisted packages, no.
     *  Browsing the Store is never blocked - only the staged
     *  session is. */
    /** Session the lock tries to abandon: Play-staged new
     *  install or PowerLock update, whatever its age. */
    private fun playSessionAbandonable(
        session: PackageInstaller.SessionInfo
    ): Boolean {
        if (session.installerPackageName != "com.android.vending") return false
        val target = session.appPackageName ?: return false
        if (target != packageName && target in Extra.installAllowApps(this)) {
            return false
        }
        if (target == packageName) return true
        val alreadyInstalled = try {
            packageManager.getApplicationInfo(target, 0); true
        } catch (_: Exception) { false }
        return !alreadyInstalled
    }

    /** Session that may raise/hold the overlay: abandonable
     *  and not a stale-suppressed unchanged session (item 8
     *  freshness cycle). A stamp advance clears suppression. */
    private fun playSessionBlockable(
        session: PackageInstaller.SessionInfo
    ): Boolean {
        if (!playSessionAbandonable(session)) return false
        val suppressedAt = sessionStaleSuppressed[session.sessionId]
            ?: return true
        if (sessionUpdatedMillis(session) != suppressedAt) {
            sessionStaleSuppressed.remove(session.sessionId)
            sessionStaleSuppressedAt.remove(session.sessionId)
            return true
        }
        // API 26-28 stamp never advances (first-seen): expire the
        // suppression after 10 min and re-check from a fresh
        // first-seen, instead of suppressing the session forever.
        if (Build.VERSION.SDK_INT < 29) {
            val at = sessionStaleSuppressedAt[session.sessionId] ?: 0L
            if (SystemClock.uptimeMillis() - at >= 600_000) {
                sessionStaleSuppressed.remove(session.sessionId)
                sessionStaleSuppressedAt.remove(session.sessionId)
                sessionFirstSeenAt.remove(session.sessionId)
                return true
            }
        }
        return false
    }

    /** Batch 2 re-verify (item 8): a labelled session only
     *  identifies the target when its OWNER matches the
     *  foreground installer - the same package staged it, or
     *  both are system-installer packages. A Play/Aurora
     *  background update session whose label happens to be on
     *  a sideload screen no longer exempts that install as a
     *  known update (fail closed instead). */
    private fun sessionOwnerMatches(
        session: PackageInstaller.SessionInfo, foregroundPkg: String
    ): Boolean {
        val owner = session.installerPackageName ?: return false
        if (owner == foregroundPkg) return true
        // Strict: a ".installer"/".packageinstaller" name is
        // only trusted for a SYSTEM package - a downloaded
        // com.evil.installer staging a session must not match
        // the real system installer in front (or vice versa).
        fun installerLike(p: String) =
            (p.endsWith(".packageinstaller") ||
                p.endsWith(".installer")) && isSystemApp(p)
        return installerLike(owner) && installerLike(foregroundPkg)
    }

    /** Abandon a Play Store session, at most once per 3 s per
     *  session (the Store owns it, so this may be refused - the
     *  overlay-while-session-exists check is the other half). */
    private fun abandonPlaySession(session: PackageInstaller.SessionInfo) {
        val now = SystemClock.uptimeMillis()
        val last = sessionAbandonAt[session.sessionId] ?: 0L
        if (now - last < 3000) return
        if (sessionAbandonAt.size > 100) {
            val it = sessionAbandonAt.entries.iterator()
            while (it.hasNext()) {
                if (now - it.next().value > 60000) it.remove()
            }
        }
        sessionAbandonAt[session.sessionId] = now
        try {
            packageManager.packageInstaller.abandonSession(session.sessionId)
        } catch (ex: Exception) {
            Log.e(TAG, "abandon Play Store session failed", ex)
        }
    }

    /** Build 195: one pass over Store-staged install sessions.
     *  Batch 2 (item 8): no 30 s silent window any more. The old
     *  background path showed the overlay for 3 s, then suppressed
     *  re-overlay for 30 s while the session (and download) lived
     *  on. Now the overlay stays while the session exists (see
     *  installSessionHideChecked), and a repeat check that finds
     *  its own session overlay already up leaves it - and its
     *  checked-hide timer - exactly as it is. */
    private fun checkPlayStoreSessions(background: Boolean = false) {
        // Build 241: Play Store sessions are never blocked/abandoned.
        return
        if (!installGuardOn || !protectingOrArmed()) return
        // Abandon ALL abandonable sessions in one pass (even
        // stale-suppressed ones); only blockable ones overlay.
        val all = installSessions()
            .filter { playSessionAbandonable(it) }
        for (session in all) abandonPlaySession(session)
        val blockable = all.filter { playSessionBlockable(it) }
        if (blockable.isEmpty()) return
        val top = overlayStack.lastOrNull()
        if (top != null && top.guard && top.installSessionId >= 0 &&
            blockable.any { it.sessionId == top.installSessionId } &&
            installSessionOverlayId == top.installSessionId &&
            isBlockOverlayAttached()
        ) return // its checked-hide timer owns the screen
        val session = blockable.first()
        blockInstall(
            "com.android.vending",
            session.appLabel?.toString()?.takeIf { it.isNotEmpty() }
                ?: session.appPackageName ?: "New app",
            pressBack = !background,
            sessionId = session.sessionId
        )
    }

    /**
     * New-app install block (build 120): during a lock, a new app cannot be
     * installed and PowerLock itself cannot be updated — updating it mid-lock
     * would remove the lock (the user caught this hole: build a lock-free
     * PowerLock update and the lock is gone). Build 195 (audit A1, user
     * choice): Play Store NEW installs are blocked too, updates still
     * run — see onPlayStoreInstall. Updates to
     * other already-installed apps are allowed — the user's GitHub APKs are
     * updates — and packages on the install allowlist can be installed or
     * updated. Lock-gated: only fires while protecting(). Toggle:
     * "install_guard" in Settings. Build 154: uninstall dialogs are
     * excluded — "uninstall" contains "install", so they were blocked as
     * installs even for apps outside the uninstall-protection list.
     */
    private fun onInstallGuard(
        e: AccessibilityEvent, rootOverride: AccessibilityNodeInfo? = null,
        force: Boolean = false
    ) {
        if (!installGuardOn) return
        // Batch 1 (item 1): armed blocks installs like protecting -
        // a new app or a PowerLock update while armed would remove
        // the coming lock. Known updates and allowlisted packages
        // still run, exactly as while protecting.
        if (!protectingOrArmed()) return
        val pkg = e.packageName?.toString() ?: return
        if (pkg == packageName) return
        // Build 195 (audit A1): the Play Store gets its own session-
        // based guard (new installs blocked, updates allowed) instead
        // of the old always-allowed return, and never runs the generic
        // text logic below — a Store browsing page must not false-block.
        // The Google package installer (com.google.android.
        // packageinstaller) is NOT the Play Store and stays guarded below.
        if (pkg == "com.android.vending") {
            // Build 241 (user order): Play Store fully free.
            return
        }
        // Not only the system installer: Aurora/F-Droid-style stores
        // stage their own sessions and show their own screens. Any
        // package may trigger, but the session relevance check below
        // decides - ordinary apps with no install session are ignored.
        val type = e.eventType
        // Build 237: backup click catch. If the confirmation
        // screen was missed, an Install/Update tap in an
        // installer/store package still blocks at once (the
        // window scan below remains the main path; an allowed
        // update's screen is identified there before any tap).
        if (type == AccessibilityEvent.TYPE_VIEW_CLICKED) {
            val clickInstaller = pkg.contains("packageinstaller") ||
                pkg.contains(".installer") || pkg.contains("store") ||
                pkg.contains("market")
            if (clickInstaller) {
                val parts = ArrayList<String>()
                for (t in e.text) parts.add(normaliseName(t.toString()))
                e.contentDescription?.let {
                    parts.add(normaliseName(it.toString()))
                }
                if (parts.any { isInstallButtonText(it) } &&
                    !installOverlayUp(pkg)
                ) {
                    // Build 239: some installers label an UPDATE
                    // button "Install". If this screen is positively
                    // an installed app's update, let the tap run.
                    val clickRoot = eventWindowRoot(e)
                    val clickUpdate = if (clickRoot == null) null else {
                        val csb = StringBuilder()
                        collectVisibleText(clickRoot, csb)
                        installerAllowlistTarget(
                            clickRoot, normaliseName(csb.toString()))
                            ?: installerUpdateTarget(
                                clickRoot,
                                normaliseName(csb.toString()))
                    }
                    if (clickUpdate == null) {
                        blockInstall(pkg, "New app")
                    }
                }
            }
            return
        }
        if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            type != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        ) return
        // System installer under its vendor names: com.android /
        // com.google.android / com.vivo .packageinstaller, and other
        // "*.installer" packages. A plain app that merely has
        // "installer" in its name still has to show a confirmation
        // structure (or install words) before anything blocks.
        val installerPkg = pkg.contains("packageinstaller") || pkg.contains(".installer")
        // Batch 2 (item 3): per-window throttle (10 ms installer,
        // 500 ms other stores); a dropped scan is rechecked.
        val wid = guardWindowId(e, rootOverride)
        if (type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            val interval = if (installerPkg) 10L else 500L
            if (guardThrottled("install", pkg, wid, interval, force,
                    e.className?.toString() ?: "")) return
        } else {
            stampGuardScan("install", pkg, wid)
        }
        // Ordinary apps: only a window change, or a session this very
        // package staged, is worth scanning (no per-scroll IPC/text).
        val sessions = installSessions()
        val ownSession = sessions.filter { it.installerPackageName == pkg }
        if (!installerPkg && ownSession.isEmpty() &&
            type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val root = rootOverride ?: eventWindowRoot(e)
        if (root == null) {
            // Build 237: window event beat the tree - recheck
            // instead of losing this screen forever. Build 242:
            // keep rechecking through the allowlist grace window
            // (a forced recheck that still finds no tree used to
            // give up, and the title never got recognised).
            if (installerPkg && (!force || installGraceActive(pkg, wid))) {
                scheduleGuardRecheck("install", pkg, wid, 200,
                    e.className?.toString() ?: "")
            }
            return
        }
        val sb = StringBuilder()
        collectVisibleText(root, sb)
        if (sb.isEmpty()) {
            if (installerPkg && (!force || installGraceActive(pkg, wid))) {
                scheduleGuardRecheck("install", pkg, wid, 200,
                    e.className?.toString() ?: "")
            }
            return
        }
        val pageText = normaliseName(sb.toString())
        // Build 154/184: a pure uninstall dialog is the uninstall
        // guard's job. But a label containing "uninstall" must not
        // exempt an install/update screen: strip uninstall words and
        // only return when no install/update action remains.
        // Build 220 (serious batch 3): Bengali literals must go
        // through normaliseName like the Play Store path - pageText
        // is normalised (letters/digits only, so Bengali vowel signs
        // are stripped) and the raw literals could never match, so
        // the Bengali install/update words were dead and a Bengali
        // installer screen relied on structure alone.
        val stripped = pageText.replace("uninstall", " ")
            .replace(normaliseName("আনইনস্টল"), " ")
            .replace(normaliseName("अनइंस्टॉल"), " ")
            .replace(normaliseName("إلغاء التثبيت"), " ")
            .replace(normaliseName("إلغاء تثبيت"), " ")
        val isUpdateWord = stripped.contains("update") ||
            stripped.contains(normaliseName("আপডেট")) ||
            stripped.contains(normaliseName("अपडेट")) ||
            stripped.contains(normaliseName("تحديث"))
        val isInstallWord = stripped.contains("install") ||
            stripped.contains(normaliseName("ইনস্টল")) ||
            stripped.contains(normaliseName("इंस्टॉल")) ||
            stripped.contains(normaliseName("تثبيت"))
        // Language-independent signal: an install/update stages a
        // PackageInstaller session whose label is on screen, whatever
        // the phone language. A pure uninstall dialog stages none.
        // Batch 2 (item 8): label-session match is mandatory and
        // tight. A session counts as labelled only when its label
        // is a title-sized node on THIS screen (exact node, or a
        // short title containing it) - not a substring anywhere in
        // the page text, where a description mentioning an
        // installed app let an old update session exempt a new
        // app's install screen.
        val shapeForLabels = if (sessions.isEmpty()) null else pageShape(root)
        val labelled = sessions.filter { session ->
            // Owner must match the foreground installer (item 8).
            if (!sessionOwnerMatches(session, pkg)) return@filter false
            val l = session.appLabel?.toString()
            val labelShape = shapeForLabels
            if (l.isNullOrEmpty() || labelShape == null) {
                false
            } else {
                val labelNorm = normaliseName(l)
                // Verification edges (item 8): EXACT title-zone
                // node only. The old contains+24 allowance let a
                // renamed copy ("Calculator Update") match the
                // installed app's session and exempt itself as a
                // known update. In exchange the node search is no
                // longer capped at the first 30 texts (a title
                // below a permission list false-blocked known
                // updates): every collected node counts, but only
                // in the window's top half, where an installer
                // title sits - the same word in a description
                // list below does not label a session.
                labelNorm.length >= 2 &&
                    labelShape.nodeTextsNorm.indices.any { i ->
                        val top = labelShape.nodeTextTops
                            .getOrElse(i) { labelShape.rootTop }
                        val inTitleZone = labelShape.rootHeight <= 0 ||
                            top - labelShape.rootTop <
                                labelShape.rootHeight / 2
                        inTitleZone &&
                            labelShape.nodeTextsNorm[i] == labelNorm
                    }
            }
        }
        // Build 190: a sideload confirmation in another language (e.g.
        // Hindi) has NO session yet — the session is only staged after
        // the Install tap commits — and its words match nothing, so it
        // used to slip through and the tap installed the app. Detect
        // the confirmation by STRUCTURE instead: installer package,
        // app icon + label, 2-4 clickable text buttons low on screen,
        // no editable field (see installerConfirmationLike). Such a
        // screen with no positively identified target fails closed
        // below; a known update is still allowed, but only when the
        // target is positively identified by a labelled session —
        // never by the on-screen label alone, which a new app can
        // spoof by copying an installed app's name. Trade-off: a
        // sideload update confirmation with no session yet, in a
        // language whose words do not match, is blocked too.
        // Only walk for the structure when words/a labelled session do
        // not already decide relevance (installer content events fire
        // every 10 ms; the walk is not free).
        val needStructure = !isInstallWord && !isUpdateWord &&
            (installerPkg || ownSession.isNotEmpty()) &&
            (labelled.isEmpty() || !installerPkg)
        val confirmationLike = needStructure && installerConfirmationLike(root)
        // Relevance: an installer screen counts when it carries install
        // words, a labelled session, or the confirmation structure. A
        // session this package staged counts only with words or the
        // structure — a stale own session must not make every screen
        // of a store app relevant (browsing would block as a new app).
        // A labelled session in an ordinary app counts only with words
        // or structure, so merely mentioning an app's name in a chat
        // never blocks.
        // Build 237 (phone test): an installer-package window
        // fails closed. The old relevance gate (words / labelled
        // session / strict confirmation shape) let one-button
        // sheets, Compose buttons and long permission lists
        // through. Pure uninstall dialogs still return to the
        // uninstall guard below, and a positively identified
        // update/allowlisted target still runs.
        val relevant = if (installerPkg) {
            true
        } else {
            (ownSession.isNotEmpty() || labelled.isNotEmpty()) &&
                (isInstallWord || isUpdateWord || confirmationLike)
        }
        if (!relevant) return
        // Pure uninstall dialog (any language signal absent, or the
        // uninstall word with no install/update word): leave it to the
        // uninstall guard unless the labelled target is PowerLock or a
        // not-yet-installed app (that is an install screen in disguise).
        val uninstallWord = pageText.contains("uninstall") ||
            pageText.contains(normaliseName("আনইনস্টল")) ||
            pageText.contains(normaliseName("अनइंस्टॉल")) ||
            pageText.contains(normaliseName("إلغاء التثبيت")) ||
            pageText.contains(normaliseName("إلغاء تثبيت"))
        if (uninstallWord && !isInstallWord && !isUpdateWord) {
            // ALL labelled sessions decide, not just the first:
            // one installed target must not exempt a second
            // labelled PowerLock/new-app session on the same
            // screen (install in uninstall disguise).
            val targets = labelled.mapNotNull { it.appPackageName }
            val disguised = targets.any { lt ->
                lt == packageName || try {
                    packageManager.getApplicationInfo(lt, 0); false
                } catch (_: Exception) { true }
            }
            if (!disguised) return
        }
        // The label is NOT trusted for any decision (renamed PowerLock,
        // allowlist-name spoof, "Calculator Update" new app). Identify
        // the target by PACKAGE from the staged install session.
        val targetPkg = installerTargetPackage(pkg, pageText, sessions, labelled)
        val isPowerLock = pageText.contains("powerlock") ||
            pageText.contains(normaliseName(packageName)) ||
            targetPkg == packageName
        if (isPowerLock) {
            blockInstall(pkg, "PowerLock")
            return
        }
        // Allowlist by package from a labelled session.
        if (targetPkg != null && targetPkg in Extra.installAllowApps(this)) {
            installGraceFirstSeen.remove("$pkg|$wid")
            return
        }
        // Build 242 (NetSpeed still blocked on 241): explicit
        // allowlist recognised from the screen itself, checked
        // BEFORE the session target can block - a stale/mislabelled
        // session proving a different package must not override
        // the user's own allowlist entry whose exact name is on
        // this installer screen. Own package already blocked
        // above and never qualifies in the matcher.
        if (installerPkg &&
            installerAllowlistTarget(root, pageText) != null
        ) {
            installGraceFirstSeen.remove("$pkg|$wid")
            return
        }
        // Update vs new install by reality, not wording: an update
        // target is already installed. Positively identified other
        // package + already installed = allowed update. Everything
        // else (new app, unidentified target) fails closed.
        if (targetPkg != null) {
            val alreadyInstalled = try {
                packageManager.getApplicationInfo(targetPkg, 0); true
            } catch (_: Exception) { false }
            if (alreadyInstalled) {
                installGraceFirstSeen.remove("$pkg|$wid")
                return
            }
        }
        // Build 239 (phone report: updates could not install at
        // all): a sideload confirmation has NO session yet, so
        // targetPkg is null for a genuine update too and the old
        // fail-closed blocked it. Identify the update from the
        // screen itself: title-zone label exactly matching ONE
        // installed app (or an allowlisted label), plus update
        // wording or the small confirmation-dialog shape. A
        // session-identified new app above still blocks; only
        // the unidentified case can be spared this way.
        if (targetPkg == null && installerPkg) {
            val updPkg = installerUpdateTarget(root, pageText)
            if (updPkg != null && updPkg != packageName) {
                installGraceFirstSeen.remove("$pkg|$wid")
                return
            }
            // Build 242 grace: target not yet identified and the
            // allowlist is non-empty - the installer title may
            // not have loaded when this first scan ran, and the
            // old instant block + Back closed the installer
            // before any rescan could recognise the allowlisted
            // app. Wait out ~1.2 s of rescans (200 ms steps);
            // an Install tap inside the grace still hits the
            // click backup above, which by then sees the loaded
            // title. After the grace, still-unknown blocks.
            if (installGraceActive(pkg, wid)) {
                scheduleGuardRecheck("install", pkg, wid, 200,
                    e.className?.toString() ?: "")
                return
            }
            installGraceFirstSeen.remove("$pkg|$wid")
        }
        blockInstall(pkg, if (isUpdateWord) "Update" else "New app")
    }

    /** Build 239: normalised label -> package for installed
     *  apps whose label is unique (ambiguous labels dropped, so
     *  a same-named copy cannot borrow another app's identity).
     *  Cached 60 s; built only when an installer screen needs
     *  identifying. Own package excluded - its update blocks. */
    private fun installedLabelMap(): Map<String, String> {
        val now = SystemClock.uptimeMillis()
        if (installedLabelPkgs.isNotEmpty() &&
            now - installedLabelPkgsBuiltAt < 60000
        ) return installedLabelPkgs
        val map = HashMap<String, String>()
        val ambiguous = HashSet<String>()
        try {
            for (ai in packageManager.getInstalledApplications(0)) {
                if (ai.packageName == packageName) continue
                val label = try {
                    packageManager.getApplicationLabel(ai).toString()
                } catch (_: Exception) { "" }
                val norm = normaliseName(label)
                if (norm.length < 3) continue
                if (map.containsKey(norm)) ambiguous.add(norm)
                else map[norm] = ai.packageName
            }
        } catch (_: Exception) { }
        for (a in ambiguous) map.remove(a)
        installedLabelPkgs = map
        installedLabelPkgsBuiltAt = now
        return map
    }


    /** Build 242: true while an unidentified installer window
     *  is inside its allowlist grace (~1.2 s from first sight,
     *  rescanned every 200 ms by the caller). Only when the
     *  install allowlist is non-empty: with no allowlist there
     *  is nothing to recognise late, so the fail-closed block
     *  stays instant. Starts the clock on first call; a stale
     *  entry (>5 s, a previous screen on a reused window id)
     *  restarts it. */
    private fun installGraceActive(pkg: String, wid: Int): Boolean {
        if (Extra.installAllowApps(this).none { it != packageName }) {
            return false
        }
        val key = "$pkg|$wid"
        val now = SystemClock.uptimeMillis()
        val first = installGraceFirstSeen[key]
        if (first == null || now - first > 5000) {
            if (installGraceFirstSeen.size > 64) {
                installGraceFirstSeen.clear()
            }
            installGraceFirstSeen[key] = now
            return true
        }
        return now - first < 1200
    }

    /** Build 241 (phone video: allowlisted NetSpeed Indicator
     *  APK still blocked as "New app"): package this installer
     *  screen may install because the user EXPLICITLY put it on
     *  the install allowlist before the lock. The remembered
     *  label (or the installed label, or the package name
     *  itself) is enough - the Build 239 update-wording /
     *  confirmation-shape proof is for recognising updates, and
     *  must not gate an explicit allowlist entry (a NEW
     *  allowlisted app's screen says "Install", not "Update",
     *  and a long permission list fails the small-dialog shape
     *  - that was the 241 miss's first half).
     *  Build 242 (still blocked on 241): the match is no longer
     *  confined to the window's top half. An installer
     *  confirmation is often a bottom sheet / lower-half dialog,
     *  so its title node sits below the old title zone and the
     *  exact label never matched. Now an exact normalised node
     *  ANYWHERE in the installer window counts, and so does the
     *  exact normalised label/package inside the whole-window
     *  text (covers a title node merged with version text).
     *  Normalisation already folds case, spaces and
     *  punctuation. Own package never qualifies. */
    private fun installerAllowlistTarget(
        root: AccessibilityNodeInfo, pageText: String = ""
    ): String? {
        val allow = Extra.installAllowApps(this)
            .filter { it != packageName }
        if (allow.isEmpty()) return null
        val nodeTexts = HashSet(pageShape(root).nodeTextsNorm)
        for (pkg in allow) {
            val needles = ArrayList<String>()
            needles.add(normaliseName(pkg))
            Extra.installAllowLabel(this, pkg)?.let {
                needles.add(normaliseName(it))
            }
            try {
                needles.add(normaliseName(
                    packageManager.getApplicationLabel(
                        packageManager.getApplicationInfo(pkg, 0)
                    ).toString()))
            } catch (_: Exception) { }
            for (needle in needles) {
                if (needle.length < 3) continue
                if (needle in nodeTexts) return pkg
                if (pageText.isNotEmpty() && pageText.contains(needle)) {
                    return pkg
                }
            }
        }
        return null
    }

    /** Build 239: package this installer screen is updating, or
     *  null. Requires ALL of: a title-zone node exactly matching
     *  one installed app's label (or an install-allowlisted
     *  app's remembered label), exactly one such match, and
     *  either update wording on screen or the small installer
     *  confirmation-dialog shape - a big store/detail page or a
     *  chat mentioning the app never qualifies. Honest limit: a
     *  new app deliberately copying an installed app's exact
     *  label and showing a confirmation dialog would be spared
     *  as an "update"; that is the price of letting real
     *  sideload updates through before any session exists. */
    private fun installerUpdateTarget(
        root: AccessibilityNodeInfo, pageText: String
    ): String? {
        val shape = pageShape(root)
        val titleTexts = HashSet<String>()
        for (i in shape.nodeTextsNorm.indices) {
            val top = shape.nodeTextTops.getOrElse(i) { shape.rootTop }
            val inTitleZone = shape.rootHeight <= 0 ||
                top - shape.rootTop < shape.rootHeight / 2
            if (inTitleZone) titleTexts.add(shape.nodeTextsNorm[i])
        }
        if (titleTexts.isEmpty()) return null
        val labels = installedLabelMap()
        val matches = HashSet<String>()
        for (t in titleTexts) labels[t]?.let { matches.add(it) }
        for (pkg in Extra.installAllowApps(this)) {
            if (pkg == packageName) continue
            val remembered = Extra.installAllowLabel(this, pkg)
            if (remembered != null &&
                normaliseName(remembered) in titleTexts
            ) matches.add(pkg)
        }
        if (matches.size != 1) return null
        val stripped = pageText.replace("uninstall", " ")
            .replace(normaliseName("আনইনস্টল"), " ")
            .replace(normaliseName("अनइंस्टॉल"), " ")
            .replace(normaliseName("إلغاء التثبيت"), " ")
            .replace(normaliseName("إلغاء تثبيت"), " ")
        val updateWord = stripped.contains("update") ||
            stripped.contains(normaliseName("আপডেট")) ||
            stripped.contains(normaliseName("अपडेट")) ||
            stripped.contains(normaliseName("تحديث"))
        if (!updateWord && !installerConfirmationLike(root)) return null
        return matches.first()
    }

    /** All staged install sessions, whoever staged them (system
     * installer, Aurora, F-Droid, ...). QUERY_ALL_PACKAGES makes other
     * packages' sessions visible. */
    private fun installSessions(): List<PackageInstaller.SessionInfo> {
        return try {
            val pi = packageManager.packageInstaller
            val sessions = ArrayList<PackageInstaller.SessionInfo>()
            try { sessions.addAll(pi.allSessions) } catch (_: Exception) { }
            if (Build.VERSION.SDK_INT >= 29) {
                try { sessions.addAll(pi.stagedSessions) } catch (_: Exception) { }
            }
            sessions.distinctBy { it.sessionId }
                .filter { !it.appPackageName.isNullOrEmpty() }
        } catch (e: Exception) {
            Log.e(TAG, "installer session list failed", e)
            emptyList()
        }
    }

    /**
     * Package being installed/updated, from staged sessions
     * (SessionInfo.appPackageName - the real package, whatever label
     * or language). Batch 2 (item 8): a session counts only when
     * it is tied to THIS screen by a title-node label match
     * ([labelled]) and is fresh - see the body. [foregroundPkg],
     * [pageText] and [sessions] are kept for signature stability;
     * none of them identifies a target any more.
     */
    private fun installerTargetPackage(
        foregroundPkg: String,
        pageText: String,
        sessions: List<PackageInstaller.SessionInfo>,
        labelled: List<PackageInstaller.SessionInfo>
    ): String? {
        val owned = labelled.filter {
            sessionOwnerMatches(it, foregroundPkg)
        }
        if (owned.any { it.appPackageName == packageName }) return packageName
        // Batch 2 (item 8): label-session match is MANDATORY. The
        // old own-session path identified the target from a fresh
        // session this package had staged even when its label was
        // not on screen - an old update session for an installed
        // app then exempted a NEW app's install screen as a
        // "known update". Now only a fresh session whose label is
        // a title node on this screen identifies anything; every
        // labelled session must agree on the target, and at least
        // one must be fresh. Ambiguous/stale/unlabelled = null
        // (fail closed in the caller: new/renamed blocked, known
        // update with its labelled session allowed, allowlist by
        // package only).
        if (owned.isEmpty()) return null
        val targets = owned.mapNotNull { it.appPackageName }.distinct()
        if (targets.size != 1) return null
        if (owned.none { installSessionFresh(it) }) return null
        return targets[0]
    }

    /** True when the session was created/updated within the last
     *  10 minutes (batch 2, item 8: was 30 - an old update session
     *  had too long to exempt a renamed new app copying its
     *  label; 5 minutes of future clock skew allowed: session
     *  timestamps are wall-clock, realNow may be NTP-corrected). An
     *  old abandoned session is not evidence about the install
     *  screen in front of the user. Unknown age (pre-API-29, or a
     *  zero timestamp) is not fresh - fail closed. */
    private fun installSessionFresh(s: PackageInstaller.SessionInfo): Boolean {
        val ts = sessionUpdatedMillis(s)
        if (ts <= 0L) return false
        val age = Store.realNow(this) - ts
        return age in -300_000L..600_000L
    }

    /**
     * Build 190: language-independent installer confirmation shape —
     * an app icon, a label, 2-4 clickable text buttons low on the
     * screen (Cancel / Install, Cancel / Update), and no editable
     * field, in a tree of at most 150 nodes with at most 14 text
     * nodes. This is what a sideload confirmation looks like before
     * any session exists, in any language. A store browsing/detail
     * page is far larger with far more text; a search screen has an
     * editable field. An uninstall confirmation has the same shape —
     * when its words match, the caller still leaves it to the
     * uninstall guard; when they do not (another language), it fails
     * closed like an unknown install, which is the safe side.
     * Bounded walk, nodes recycled as it goes.
     */
    private fun installerConfirmationLike(root: AccessibilityNodeInfo): Boolean {
        val screenH = try { resources.displayMetrics.heightPixels } catch (_: Exception) { 0 }
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.add(root)
        var used = 0
        var buttons = 0
        var lowButtons = 0
        var textNodes = 0
        var images = 0
        var hasEditable = false
        try {
            while (stack.isNotEmpty() && used < 400) {
                val n = stack.removeFirst()
                used++
                try {
                    val cls = n.className?.toString() ?: ""
                    if (n.isEditable) hasEditable = true
                    if (cls.contains("ImageView")) images++
                    val nodeText = n.text?.toString()?.trim() ?: ""
                    if (nodeText.isNotEmpty()) textNodes++
                    if (cls.endsWith("Button") && !cls.contains("ImageButton") &&
                        n.isClickable && nodeText.isNotEmpty()
                    ) {
                        buttons++
                        val r = Rect()
                        try { n.getBoundsInScreen(r) } catch (_: Exception) { }
                        val low = screenH <= 0 || (r.top == 0 && r.bottom == 0) ||
                            r.top >= screenH * 2 / 5
                        if (low) lowButtons++
                    }
                    for (i in 0 until n.childCount) {
                        try { n.getChild(i)?.let { stack.add(it) } } catch (_: Exception) { }
                    }
                } catch (_: Exception) {
                } finally {
                    if (n !== root) {
                        try { n.recycle() } catch (_: Exception) { }
                    }
                }
            }
        } catch (_: Exception) {
        } finally {
            while (stack.isNotEmpty()) {
                val x = stack.removeFirst()
                if (x !== root) {
                    try { x.recycle() } catch (_: Exception) { }
                }
            }
        }
        return !hasEditable && used <= 150 && images >= 1 &&
            buttons in 2..4 && lowButtons >= 2 && textNodes in 1..14
    }

    private fun blockInstall(
        pkg: String, detail: String, pressBack: Boolean = true,
        sessionId: Int = -1
    ) {
        if (!installGuardOn || !protectingOrArmed()) return
        val now = SystemClock.uptimeMillis()
        if (now - lastInstallBlock < 200) {
            // Batch 2 (item 3): dedup drop is rechecked (a session
            // block is already held by its checked-hide timer).
            if (sessionId < 0) scheduleGuardRecheck("install", pkg, -1,
                200 - (now - lastInstallBlock) + 20)
            return
        }
        lastInstallBlock = now
        limitBlockActive = true
        try {
            showBlockOverlay(
                pkg,
                L.t("Install is blocked during a lock", "লক চলাকালীন ইনস্টল ব্লক করা আছে"),
                detail, guard = true, installSessionId = sessionId
            )
        } catch (ex: Exception) {
            Log.e(TAG, "install block overlay failed", ex)
            if (pressBack) pressBackForPkg(pkg)
            return
        }
        // Build 222 (A1): background session blocks press no Back - the
        // user is in another app and Back would hit that app.
        // Batch 1 (item 13): foreground blocks Back only into the
        // installer/Store pane; a non-focused pane gets Home.
        if (pressBack) {
            handler.removeCallbacks(installBack)
            handler.postDelayed({ pressBackForPkg(pkg) }, 100)
        }
        // Batch 2 (item 8): a Play Store session block stays up
        // while the session exists; other install blocks keep the
        // 3 s guard hide (which now rescans before hiding).
        if (sessionId >= 0) {
            scheduleInstallSessionHideChecked(sessionId)
        } else {
            scheduleBlockOverlayHide()
        }
        // Build 237: log after the block is up, not before.
        Extra.logAttempt(this, "install", pkg, detail)
    }

    /**
     * App-info guard (build 141): during a lock, block the Settings App
     * info page for PowerLock itself. Its Clear storage / Clear cache /
     * Force stop buttons would wipe the session (clearing data deletes the
     * lock) or kill the service, and the Device admin row would let the
     * admin be removed. The uninstall dialog is already covered by
     * onUninstallAttempt — but only the dialog: its title gate needs text
     * starting with "Uninstall", which the plain App info page never has,
     * so the page itself was reachable until now. Lock-gated: with no lock
     * running the user can manage the app normally. Match is the PowerLock
     * label plus one of the dangerous actions, so the plain app list
     * (which names PowerLock but shows no such action) is not blocked.
     * Same 10 ms throttle, 200 ms dedup and 100 ms Back as the DNS /
     * Guest / install guards, so it adds no extra scan load.
     */
    private fun onAppInfoGuard(
        e: AccessibilityEvent, rootOverride: AccessibilityNodeInfo? = null,
        force: Boolean = false
    ) {
        // Batch 1 (item 1): armed blocks PowerLock's App info page
        // like protecting - Clear storage/Force stop/admin removal
        // there would delete the armed lock before it engages.
        if (!protectingOrArmed()) return
        // Build 247 (user correction): own App info page block
        // follows the "Protect app settings" toggle
        // (অ্যাপ সেটিংস সুরক্ষা). ON: page blocked during lock
        // (Build 245 behaviour). OFF: page opens normally so
        // permissions can be given; tapping Uninstall there
        // still hits the confirm-dialog block.
        if (!guardOn) return
        val pkg = e.packageName?.toString() ?: return
        if (!pkg.contains("settings")) return
        if (pkg == packageName) return
        val type = e.eventType
        if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            type != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        ) return
        val now = SystemClock.uptimeMillis()
        val wid = guardWindowId(e, rootOverride)
        // Batch 2 (item 3): per-window 50 ms throttle + recheck.
        if (type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            if (guardThrottled("appinfo", pkg, wid, 50, force,
                    e.className?.toString() ?: "")) return
        } else {
            stampGuardScan("appinfo", pkg, wid)
        }
        // Search-list exclusion: searching Settings can show the
        // PowerLock row beside app-info words in a suggestion; the
        // real App info page has no search class. Batch 2
        // (item 4): an editable field alone no longer exempts -
        // only a search shape does, and never over a dialog or
        // the PowerLock switch row.
        val clsInfo = e.className?.toString() ?: ""
        val root = rootOverride ?: eventWindowRoot(e) ?: return
        val shape = pageShape(root)
        if (shape.searchShape() && !shape.dialog &&
            !shape.switchRowPowerLock
        ) return
        // Search class only with a verified non-dialog shape.
        if (clsInfo.contains("search", ignoreCase = true) &&
            !shape.dialog && !shape.switchRowPowerLock &&
            shape.editable
        ) return
        val sb = StringBuilder()
        collectVisibleText(root, sb)
        if (sb.isEmpty()) return
        val pageText = normaliseName(sb.toString())
        // The app's own label on the page ("PowerLock 2" -> "powerlock2").
        if (!pageText.contains("powerlock")) return
        // One of the dangerous actions on the App info page (English, plus
        // Bengali where Settings shows it): Clear storage / Clear data /
        // Clear cache / Force stop / Device admin.
        val isAppInfoPage = pageText.contains("uninstall") ||
            pageText.contains(normaliseName("আনইনস্টল")) ||
            pageText.contains("appinfo") ||
            pageText.contains(normaliseName("অ্যাপের তথ্য")) ||
            pageText.contains(normaliseName("অ্যাপ তথ্য")) ||
            pageText.contains("clearstorage") ||
            pageText.contains("cleardata") ||
            pageText.contains("clearcache") ||
            pageText.contains("forcestop") ||
            pageText.contains("deviceadmin") ||
            pageText.contains("deviceadministrator") ||
            // Build 220: normalised Bengali (see install guard) -
            // raw literals never matched normalised pageText, so
            // the Bengali App-info page was not recognised.
            pageText.contains(normaliseName("ডেটা মুছুন")) ||
            pageText.contains(normaliseName("ক্যাশে মুছুন")) ||
            pageText.contains(normaliseName("জোর করে থামান")) ||
            pageText.contains(normaliseName("ডিভাইস অ্যাডমিন")) ||
            // Batch 1 (item 10): Hindi/Arabic App info markers.
            pageText.contains(normaliseName("स्टोरेज साफ़")) ||
            pageText.contains(normaliseName("कैश साफ़")) ||
            pageText.contains(normaliseName("डेटा साफ़")) ||
            pageText.contains(normaliseName("बलपूर्वक रोकें")) ||
            pageText.contains(normaliseName("डिवाइस एडमिन")) ||
            pageText.contains(normaliseName("डिवाइस व्यवस्थापक")) ||
            pageText.contains(normaliseName("مسح مساحة التخزين")) ||
            pageText.contains(normaliseName("مسح ذاكرة التخزين")) ||
            pageText.contains(normaliseName("فرض الإيقاف")) ||
            pageText.contains(normaliseName("مسؤول الجهاز")) ||
            pageText.contains(normaliseName("مشرف الجهاز"))
        if (!isAppInfoPage) return
        if (now - lastAppInfoBlock < 200) {
            scheduleGuardRecheck("appinfo", pkg, wid,
                200 - (now - lastAppInfoBlock) + 20, clsInfo)
            return
        }
        lastAppInfoBlock = now
        Extra.logAttempt(this, "appdata", pkg, "App info")
        limitBlockActive = true
        try {
            showBlockOverlay(pkg, L.t("App settings are blocked during a lock", "লক চলাকালীন অ্যাপ সেটিংস ব্লক করা আছে"), "PowerLock 2", guard = true)
        } catch (ex: Exception) {
            Log.e(TAG, "app-info block overlay failed", ex)
            pressBackForWindow(rootWindowId(root))
            return
        }
        handler.removeCallbacks(appInfoBack)
        scheduleGuardBack(rootWindowId(root))
        scheduleBlockOverlayHide() // build 226: generation-armed
    }

    private fun onFocusApp(e: AccessibilityEvent) {
        val now = SystemClock.uptimeMillis()
        if (now - lastFocusAction < 300) {
            // Batch 2 (item 3): recheck after the throttle, a
            // static focus app must not slip through on the drop.
            val pkg = e.packageName?.toString()
            if (pkg != null) scheduleGuardRecheck("focus", pkg, -1,
                300 - (now - lastFocusAction) + 20)
            return
        }
        lastFocusAction = now
        Extra.logAttempt(this, "focus", e.packageName?.toString() ?: "")
        performGlobalAction(GLOBAL_ACTION_HOME)
    }

    /**
     * Full app block: a protection screen covers the app the instant it opens.
     * No throttle on first sight of an app — the screen must appear before the
     * user can see or touch anything. The burst of events that follows a single
     * open is ignored while the screen is already up for that app.
     */
    private fun onFullBlockedApp(e: AccessibilityEvent) {
        val pkg = e.packageName?.toString() ?: return
        val now = SystemClock.uptimeMillis()
        // Batch 2 (item 2): reconciled attach state, not the raw
        // flag - a system-detached overlay must be re-shown.
        if (pkg == lastBlockPkg && now - lastBlockAt < 1000 &&
            isBlockOverlayAttached()) return
        lastBlockPkg = pkg
        lastBlockAt = now
        limitBlockActive = false // a lock block, not a limit block
        showBlockOverlay(pkg) // screen first: it must cover the app before anything else runs
        Extra.logAttempt(this, "appblock", pkg)
    }

    // ---------- whitelist mode (build 116) ----------

    /** All home/launcher packages (cached): the home screen is never blocked.
     * Build 118: resolveActivity returned only ONE launcher, so a third-party
     * launcher (Smart Launcher) was blocked by the whitelist. Querying every
     * CATEGORY_HOME activity allows all of them. */
    /** Verification edges (item 2): a REAL launcher - a
     *  CATEGORY_HOME package, or a system app named like one.
     *  A sideloaded app with "launcher" in its package name used
     *  to count as Home for overlay validity/hide decisions. */
    private fun isLauncherPkg(pkg: String?): Boolean {
        if (pkg == null) return false
        if (resolveHomePkgs().contains(pkg)) return true
        return pkg.contains("launcher") && isSystemApp(pkg)
    }

    private fun isSystemUiPkg(pkg: String?): Boolean {
        if (pkg == null) return false
        return pkg.contains("systemui") && isSystemApp(pkg)
    }

    private fun resolveHomePkgs(): Set<String> {
        if (homePkgs != null) return homePkgs!!
        homePkgs = try {
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            packageManager.queryIntentActivities(intent, 0)
                .mapNotNull { it.activityInfo?.packageName }.toSet()
        } catch (e: Exception) { emptySet() }
        return homePkgs!!
    }

    /** All launchable packages (cached): apps with a home-screen icon. */
    private fun resolveLaunchablePkgs(): Set<String> {
        if (launchablePkgs != null) return launchablePkgs!!
        launchablePkgs = try {
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            packageManager.queryIntentActivities(intent, 0)
                .mapNotNull { it.activityInfo?.packageName }.toSet()
        } catch (e: Exception) { emptySet() }
        return launchablePkgs!!
    }

    /** True for a system component the user never opens directly — the
     * navigation gestures, the home-screen smart board, and similar phone
     * parts. They are system apps (FLAG_SYSTEM) with NO launcher icon, so
     * they never appear in the app drawer. Blocking them breaks the phone
     * itself (gestures, home button, smart board). Build 119: this is the
     * general fix for Vivo's com.vivo.upslide (slide-up navigation) and
     * com.vivo.hiboard (Smart Launcher board) — their names say nothing
     * about navigation or launcher, so no name list can catch them all. */
    private val sysComponentCache = HashMap<String, Boolean>()
    private fun isSystemComponent(pkg: String): Boolean {
        sysComponentCache[pkg]?.let { return it }
        val r = try {
            val ai = packageManager.getApplicationInfo(pkg, 0)
            val isSystem = (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0 ||
                (ai.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
            // Build 205 (audit B): no longer every launcher-less system
            // app - a hidden-but-openable system app is NOT whitelisted.
            // Build 222: but a true phone component can still declare a
            // MAIN activity (internal entry point) and was wrongly
            // blocked. It counts as a component when it has no launcher
            // icon and every MAIN activity is non-exported or lacks
            // CATEGORY_DEFAULT (not normally openable by the user); an
            // exported MAIN+DEFAULT activity stays openable = blocked.
            val mains = packageManager.queryIntentActivities(
                Intent(Intent.ACTION_MAIN).setPackage(pkg),
                PackageManager.GET_INTENT_FILTERS
            )
            val openableMain = mains.any { ri ->
                val exported = try { ri.activityInfo?.exported == true } catch (_: Exception) { false }
                val hasDefault = try {
                    ri.filter?.hasCategory(Intent.CATEGORY_DEFAULT)
                } catch (_: Exception) { null }
                exported && (hasDefault == null || hasDefault)
            }
            isSystem && !resolveLaunchablePkgs().contains(pkg) && !openableMain
        } catch (e: Exception) { false }
        if (sysComponentCache.size > 300) sysComponentCache.clear()
        sysComponentCache[pkg] = r
        return r
    }

    /** True for a system app (FLAG_SYSTEM) — the same determination as
     * [isSystemComponent], without the no-launcher-icon requirement.
     * Build 149: the "launcher" / "systemui" / "navigation" / "upslide" /
     * "hiboard" name rules in [isWhitelisted] only exempt system apps, so a
     * sideloaded app whose package name merely contains one of those words
     * can no longer slip through. Real launchers are still allowed by the
     * CATEGORY_HOME check, which runs before those rules. */
    private val systemAppCache = HashMap<String, Boolean>()
    private fun isSystemApp(pkg: String): Boolean {
        // Build 222: cached (the OEM uninstall branch asks on system-app
        // events) and updated system apps count as system apps.
        systemAppCache[pkg]?.let { return it }
        val r = try {
            val ai = packageManager.getApplicationInfo(pkg, 0)
            (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0 ||
                (ai.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
        } catch (e: Exception) { false }
        if (systemAppCache.size > 300) systemAppCache.clear()
        systemAppCache[pkg] = r
        return r
    }

    /** The default dialer package (cached): calls must always work. */
    private fun resolveDialerPkg(): String? {
        if (dialerPkg != null) return dialerPkg
        dialerPkg = try {
            val intent = Intent(Intent.ACTION_DIAL)
            packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
                ?.activityInfo?.packageName
        } catch (e: Exception) { null }
        return dialerPkg
    }


    /** True when the app may run during a lock under Whitelist mode: the
     * whitelist itself, plus PowerLock, the launcher, the dialer and the
     * current keyboard (typing in an allowed app must not count as leaving it).
     * Build 118: SystemUI and the system navigation component are also
     * always allowed — blocking them breaks gestures and the home button.
     * Build 119: any system component with no launcher icon is allowed too
     * (isSystemComponent) — that is the general fix for Vivo's upslide and
     * hiboard, whose names do not say navigation or launcher.
     * Build 134: the in-app PDF reader replaced the external viewer,
     * so the viewer exemption is gone — books open inside PowerLock now.
     * Build 149: the "launcher" / "systemui" / "navigation" / "upslide" /
     * "hiboard" name rules below only exempt SYSTEM apps (isSystemApp) — a
     * sideloaded app with one of those words in its name is blocked. The
     * CATEGORY_HOME launcher check above runs first and is unchanged, so a
     * real launcher can never be blocked by this change. */
    private fun isWhitelisted(pkg: String): Boolean {
        if (pkg == packageName) return true
        if (wlApps.contains(pkg)) return true
        if (resolveHomePkgs().contains(pkg)) return true
        if (pkg.contains("launcher") && isSystemApp(pkg)) return true
        if ((pkg.contains("systemui") || pkg.contains("navigation")) && isSystemApp(pkg)) return true
        if ((pkg.contains("upslide") || pkg.contains("hiboard")) && isSystemApp(pkg)) return true
        if (isSystemComponent(pkg)) return true
        if (pkg == resolveDialerPkg()) return true
        if (pkg == currentImePackage()) return true
        return false
    }

    private fun onWhitelistBlockedApp(e: AccessibilityEvent) {
        val pkg = e.packageName?.toString() ?: return
        val now = SystemClock.uptimeMillis()
        if (pkg == lastBlockPkg && now - lastBlockAt < 1000 &&
            isBlockOverlayAttached()) return
        lastBlockPkg = pkg
        lastBlockAt = now
        limitBlockActive = false // a lock block, not a limit block
        showBlockOverlay(pkg) // screen first: it must cover the app before anything else runs
        Extra.logAttempt(this, "whitelist", pkg)
    }

    // ---------- daily limits ----------


    /**
     * Build 210 (audit B): 30-second ticker for the gaps events miss —
     * a static video crosses its daily limit with no window event;
     * screen-off time must not count as usage; midnight must reset
     * even if the app stays open; a block overlay whose app is gone
     * must not stay stuck on screen.
     */
    private val limitTicker = Runnable { limitTick() }

    /** Build 221 (serious batch 4): midnight roll-over. A foreground
     * slice spanning midnight is SPLIT: seconds before midnight go
     * to the old day, seconds after to the new day. Before, the
     * whole slice was added to the new day, so yesterday evening's
     * usage ate into today's daily limit. The live slice restarts
     * at [now] (the after-midnight part is already persisted and
     * reloaded into usageToday). */
    private fun rollUsageDay(now: Long) {
        val day = Store.dayKey(this, 0) // build 216
        if (day == usageDay) return
        val prev = usagePkg
        if (prev != null && usageSince > 0) {
            val totalSecs = (now - usageSince) / 1000
            if (totalSecs > 0) {
                val realNow = Store.realNow(this)
                val midnight = Store.dayStart(realNow, 0)
                val sliceStartReal = realNow - (now - usageSince)
                val beforeSecs = ((midnight - sliceStartReal) / 1000)
                    .coerceIn(0L, totalSecs)
                val afterSecs = totalSecs - beforeSecs
                if (beforeSecs > 0 && usageDay.isNotEmpty())
                    Extra.addUsageForDay(this, prev, beforeSecs, usageDay)
                if (afterSecs > 0) Extra.addUsage(this, prev, afterSecs)
            }
            usageSince = now
        }
        usageDay = day
        usageToday.clear()
        usageToday.putAll(Extra.usageTodayAll(this))
    }

    private fun limitTick() {
        try {
            val now = SystemClock.uptimeMillis()
            rollUsageDay(now)
            // Build 222 (A1): even with no accessibility events (static
            // screen), a background-staged Play Store install is checked
            // on this 30 s ticker (throttled inside).
            maybeCheckBackgroundInstallSessions()
            // Verification edges (item 2): ticker backstop for a
            // system-detached block view on a static screen - the
            // bounded detach retries may already have given up.
            if (overlayStack.isNotEmpty() && !isBlockOverlayAttached()) {
                detachRetryAttempts = 0
                maybeRestoreDetachedOverlay()
            }
            // Build 221: lower the daily-limit overlay once the limit
            // no longer applies (midnight reset, limit raised). Before
            // it stayed up while the user sat on the blocked app -
            // the hide branches required leaving the app first.
            val dlPkg = dailyLimitOverlayPkg
            if (dlPkg != null && isBlockOverlayAttached() && !protecting() &&
                !limitReached(dlPkg)
            ) {
                // Batch 2 (item 2): a guard entry on top of the
                // limit block survives the limit lifting.
                if (overlayStack.lastOrNull()?.guard == true) {
                    removePersistentEntry()
                    syncDailyLimitOverlayPkg()
                } else {
                    hideBlockOverlay()
                    limitBlockActive = false
                    syncDailyLimitOverlayPkg()
                }
            }
            val pm = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
            if (!pm.isInteractive) {
                val prev = usagePkg
                if (prev != null) {
                    val secs = (now - usageSince) / 1000
                    if (secs > 0) {
                        Extra.addUsage(this, prev, secs)
                        usageToday[prev] = (usageToday[prev] ?: 0L) + secs
                    }
                    usagePausedPkg = prev
                    usagePkg = null
                    usageSince = now
                }
            } else {
                // Screen back on: reopen the slice screen-off closed,
                // if that app is still in front. Unlocking to the same
                // app may fire no window event, so without this the
                // counting (and the limit check below) never resumed.
                // Keyguard/SystemUI in front: keep waiting. A different
                // real app in front: the user moved on, drop the pause
                // (trackUsage owns that app's slice).
                val paused = usagePausedPkg
                if (usagePkg == null && paused != null) {
                    val fg = lastForegroundPkg
                    if (fg == paused) {
                        usagePkg = paused
                        usageSince = now
                        usagePausedPkg = null
                    } else if (fg != null && fg != packageName &&
                        !fg.contains("systemui")
                    ) {
                        usagePausedPkg = null
                    }
                }
                val cur = usagePkg
                // Batch 2 (item 2): also record the limit block
                // UNDER a guard overlay, so the guard pop restores
                // it instead of uncovering a static limit app.
                val limitEntryMissing = overlayStack.none {
                    !it.guard && it.pkg == cur
                }
                if (cur != null && limitMap.containsKey(cur) && limitReached(cur) &&
                    limitEntryMissing &&
                    (!isBlockOverlayAttached() ||
                        overlayStack.lastOrNull()?.guard == true)
                ) {
                    limitBlockActive = true
                    dailyLimitOverlayPkg = cur
                    showBlockOverlay(
                        cur,
                        L.t("Daily limit reached — opens again tomorrow", "দৈনিক লিমিট শেষ — আগামীকাল আবার খুলবে")
                    )
                    Extra.logAttempt(this, "limit", cur)
                }
            }
            if (isBlockOverlayAttached() && !protecting() && !limitBlockActive) {
                hideBlockOverlay()
            } else if (isBlockOverlayAttached() && blockedPkg != null &&
                lastForegroundPkg != null && lastForegroundPkg != blockedPkg &&
                lastForegroundPkg != packageName && !blockedPkgStillVisible()
            ) {
                // The blocked window is really gone and another app (or
                // Home/Recents) is in front, yet the screen is still up:
                // a Recents restore re-attached it over Home, or a
                // split-screen transition kept it past the other app's
                // event. Without this it could sit over Home forever
                // while a lock runs - no further event need ever fire.
                // The split-screen case is safe: there the blocked
                // window is still visible, so this never fires. Bounds
                // a stuck screen to one ticker period (30 s).
                // Batch 2 (item 2): pop a guard whose persistent
                // block is still visible; hide everything else.
                val topBefore = overlayStack.lastOrNull()
                hideOrPopGuardOverlay()
                if (topBefore == null || !topBefore.guard ||
                    overlayStack.isEmpty()
                ) {
                    limitBlockActive = false
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "limit ticker failed", e)
        }
        handler.postDelayed(limitTicker, 30_000)
    }

    /** Today's usage, loaded once at start; trackUsage keeps it fresh in memory. */
    private fun loadUsage() {
        try {
            usageDay = Store.dayKey(this, 0) // build 216
            usageToday.clear()
            usageToday.putAll(Extra.usageTodayAll(this))
        } catch (e: Exception) {
            Log.e(TAG, "loadUsage failed", e)
        }
    }

    /** The current keyboard package (cached 60 s): typing must not count as leaving the app. */
    private fun currentImePackage(): String? {
        val now = SystemClock.uptimeMillis()
        if (now - imeCheckedAt < 60_000) return imePkg
        imeCheckedAt = now
        imePkg = try {
            Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
                ?.substringBefore("/")
        } catch (e: Exception) {
            null
        }
        return imePkg
    }

    /**
     * Called on every window-state change: closes the previous app's time slice
     * (persisted for every app, so the Stats screen shows full screen time)
     * and opens one for the new app. System UI, the permission screen, our own
     * package and the keyboard never switch the slice. At midnight the counters
     * reset. Daily limits still read from the same counters — only limited apps
     * are ever blocked, but every app's time is now recorded.
     */
    private fun trackUsage(pkg: String) {
        try {
            if (pkg.contains("systemui") || pkg == packageName || pkg.contains("permissioncontroller")) return
            if (pkg == currentImePackage()) return
            val now = SystemClock.uptimeMillis()
            rollUsageDay(now) // build 221: split a midnight-spanning slice
            val prev = usagePkg
            if (prev != null && prev != pkg) {
                val secs = (now - usageSince) / 1000
                if (secs > 0) {
                    Extra.addUsage(this, prev, secs)
                    usageToday[prev] = (usageToday[prev] ?: 0L) + secs
                }
            }
            if (prev != pkg) {
                usagePkg = pkg
                usageSince = now
                usagePausedPkg = null // a live slice supersedes any pause
            }
        } catch (e: Exception) {
            Log.e(TAG, "trackUsage failed", e)
        }
    }

    /** True when the app has a daily limit and today's time (including the live slice) is up. */
    private fun limitReached(pkg: String): Boolean {
        val lim = limitMap[pkg] ?: return false
        val used = usageToday[pkg] ?: 0L
        val live = if (pkg == usagePkg) (SystemClock.uptimeMillis() - usageSince) / 1000 else 0L
        return used + live >= lim * 60L
    }

    /** Daily-limit block: the same protection screen as a full block, until midnight. */
    private fun onLimitBlockedApp(e: AccessibilityEvent) {
        val pkg = e.packageName?.toString() ?: return
        val now = SystemClock.uptimeMillis()
        if (pkg == lastBlockPkg && now - lastBlockAt < 1000 &&
            isBlockOverlayAttached()) return
        lastBlockPkg = pkg
        lastBlockAt = now
        limitBlockActive = true
        dailyLimitOverlayPkg = pkg // build 221
        showBlockOverlay(pkg, L.t("Daily limit reached — opens again tomorrow", "দৈনিক লিমিট শেষ — আগামীকাল আবার খুলবে"))
        Extra.logAttempt(this, "limit", pkg)
    }


    private fun appLabel(pkg: String): String {
        appLabelCache[pkg]?.let { return it }
        val label = try {
            val pm = packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        } catch (e: Exception) {
            pkg
        }
        if (appLabelCache.size > 300) appLabelCache.clear()
        appLabelCache[pkg] = label
        return label
    }

    private fun ensureBlockOverlay(): View {
        val existing = blockOverlay
        if (existing != null) return existing
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.gravity = Gravity.CENTER
        root.setBackgroundColor(Color.argb(250, 8, 16, 12))
        root.isClickable = true // touches must not reach the app underneath
        root.setPadding(dp(32), dp(32), dp(32), dp(32))
        val icon = IconView(this, Ic.SHIELD, C.primary)
        root.addView(icon, lp(dp(84), dp(84)))
        blockOverlayIcon = icon
        val title = tv("", 22f, C.text, 1)
        title.gravity = Gravity.CENTER
        root.addView(title, lp(WRAP, WRAP, t = dp(16)))
        val sub = tv(L.t("This app is blocked while the lock runs", "লক চলাকালীন এই অ্যাপ ব্লক করা আছে"), 15f, C.muted)
        sub.gravity = Gravity.CENTER
        root.addView(sub, lp(WRAP, WRAP, t = dp(8)))
        blockOverlaySub = sub
        val msg = tv("", 15f, C.mint, 1)
        msg.gravity = Gravity.CENTER
        root.addView(msg, lp(WRAP, WRAP, t = dp(10)))
        blockOverlayMsg = msg
        val btn = primaryBtn(L.t("Back to Home", "হোমে ফিরুন"))
        btn.setOnClickListener {
            try {
                hideBlockOverlay(rescanAfter = false)
                performGlobalAction(GLOBAL_ACTION_HOME)
            } catch (_: Exception) { }
        }
        root.addView(btn, lp(MATCH, dp(52), t = dp(12)))
        blockOverlay = root
        blockOverlayTitle = title
        return root
    }

    /**
     * The block screen is attached when the flag says so OR the view itself
     * reports attached. The flag alone can lie: if a removal fails, the flag
     * would say "detached" while a stale view still covers the screen, and
     * re-adding that view throws — the old code then pressed HOME on every
     * event (kick-out) while the stale view stayed up (black screen).
     */
    /** Batch 2 (item 2): attached means the VIEW is attached (or
     *  still has a parent while attach is settling) - never the
     *  flag alone. The system can remove the overlay (Recents
     *  swipe, window death) while the flag stayed true: the old
     *  flag-or-view check then reported "attached" forever, show
     *  only refreshed text on a detached view, and the block was
     *  silently gone. A flag-true/view-detached transition is a
     *  hide the system did for us: clear the flag and reset the
     *  site dedup, so the next check re-blocks. */
    private fun isBlockOverlayAttached(): Boolean {
        val v = blockOverlay
        if (v == null) {
            blockOverlayAttached = false
            return false
        }
        val attached = v.isAttachedToWindow || v.parent != null
        if (!attached && blockOverlayAttached) {
            blockOverlayAttached = false
            resetSiteCheckDedup()
            // Verification edges (item 2): a system detach on a
            // static screen fires no event to re-show the block -
            // schedule a bounded re-attach retry at once (the
            // 30 s ticker is the backstop, not the only path).
            if (overlayStack.isNotEmpty()) scheduleDetachRetry()
        }
        return attached
    }

    /** Same reconciliation for the power-menu shield. */
    private fun isShieldAttached(): Boolean {
        val v = overlay
        if (v == null) {
            overlayAttached = false
            return false
        }
        val attached = v.isAttachedToWindow || v.parent != null
        if (!attached) overlayAttached = false
        return attached
    }

    /** True when [target] still has an application window on
     *  screen (its split-screen pane, or PiP). Fail-safe: any
     *  error or an empty window list returns false. */
    private fun pkgStillVisible(target: String): Boolean {
        val wins = try { windows } catch (_: Exception) { return false } ?: return false
        var found = false
        for (w in wins) {
            var wr: AccessibilityNodeInfo? = null
            try {
                if (w.type == AccessibilityWindowInfo.TYPE_APPLICATION) {
                    wr = try { w.root } catch (_: Exception) { null }
                    if (wr?.packageName?.toString() == target) found = true
                }
            } catch (_: Exception) {
            } finally {
                try { wr?.recycle() } catch (_: Exception) { }
                try { w.recycle() } catch (_: Exception) { }
            }
            if (found) break
        }
        return found
    }

    /** True when [blockedPkg] still has an application window on
     *  screen. A window-state event from the other pane must not
     *  uncover it. */
    private fun blockedPkgStillVisible(): Boolean {
        val target = blockedPkg ?: return false
        return pkgStillVisible(target)
    }

    /** Put [entry]'s text on the block view. */
    private fun refreshBlockOverlayText(entry: OverlayEntry) {
        blockOverlayTitle?.text = entry.title
        blockOverlaySub?.text = entry.sub
        blockOverlayMsg?.text = blockMsg
        blockOverlayMsg?.visibility =
            if (blockMsg.isBlank()) View.GONE else View.VISIBLE
    }

    /** Attach the block view showing [entry], or refresh it when
     *  already attached. A detached view with a stale parent is
     *  removed first (re-adding a parented view throws). On
     *  failure the entry stays on the stack for the next retry /
     *  restore pass, and Home is pressed at most once per 3 s. */
    private fun attachBlockOverlay(entry: OverlayEntry) {
        if (isBlockOverlayAttached()) {
            refreshBlockOverlayText(entry)
            return
        }
        try {
            val v = ensureBlockOverlay()
            // Build 109: NO fade-in - the screen appears instantly.
            v.alpha = 1f
            val wm = getSystemService(WINDOW_SERVICE) as WindowManager
            if (v.parent != null) {
                try { wm.removeViewImmediate(v) } catch (_: Exception) { }
            }
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                        WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED,
                PixelFormat.TRANSLUCENT
            )
            wm.addView(v, params)
            blockOverlayAttached = true
            detachRetryAttempts = 0
            refreshBlockOverlayText(entry)
            val ic = blockOverlayIcon
            if (ic != null) {
                ic.scaleX = 1f
                ic.scaleY = 1f
            }
        } catch (ex: Exception) {
            Log.e(TAG, "showBlockOverlay failed", ex)
            blockOverlayAttached = false
            // The entry stays on the stack; retry the attach a
            // bounded number of times instead of leaving a static
            // blocked app uncovered until the next event/ticker.
            scheduleDetachRetry()
            val now = SystemClock.uptimeMillis()
            if (now - lastHomeFallbackAt >= 3000) {
                lastHomeFallbackAt = now
                performGlobalAction(GLOBAL_ACTION_HOME)
            }
        }
    }

    /** Show the block screen. Batch 2 (item 2): [guard] entries
     *  (3 s auto-hide guards) stack OVER a persistent entry
     *  instead of displacing it; a persistent show while a guard
     *  is on top updates the entry underneath without touching
     *  the visible guard text, its generation, or its hide timer
     *  (the screen is covered either way, and the guard pop
     *  restores the persistent block). */
    private fun showBlockOverlay(
        pkg: String, sub: String? = null, titleOverride: String? = null,
        guard: Boolean = false, installSessionId: Int = -1
    ) {
        val subText = sub ?: L.t(
            "This app is blocked while the lock runs",
            "লক চলাকালীন এই অ্যাপ ব্লক করা আছে"
        )
        val titleText = titleOverride ?: appLabel(pkg)
        // Stale daily-limit pkg must not ride on other entries:
        // only this package's own daily-limit show carries it,
        // and a persistent non-limit entry is not limit-active
        // just because a guard/daily block set the global flag.
        val entryDailyPkg =
            if (!guard && limitBlockActive &&
                dailyLimitOverlayPkg == pkg
            ) pkg else null
        val entry = OverlayEntry(
            pkg, subText, titleText, guard,
            if (guard) limitBlockActive else entryDailyPkg != null,
            entryDailyPkg, installSessionId
        )
        val top = overlayStack.lastOrNull()
        if (!guard && overlayStack.any { it.guard }) {
            // Persistent under the guard(s): replace this
            // package's entry and move it just under ALL guard
            // entries (two guards may stack, item 2), KEEPING a
            // second persistent block for the other split pane.
            val removed = overlayStack.filter { !it.guard && it.pkg == pkg }
            overlayStack.removeAll { !it.guard && it.pkg == pkg }
            removed.forEach { noteOverlayEntryRemoved(it) }
            val firstGuard = overlayStack.indexOfFirst { it.guard }
            overlayStack.add(
                if (firstGuard >= 0) firstGuard else overlayStack.size,
                entry
            )
            prunePersistentEntries(keepPkg = pkg)
            // Guards stay exactly as they were (visible text,
            // generation, hide timer); only re-attach if detached.
            val visibleTop = overlayStack.lastOrNull()
            if (visibleTop != null && !isBlockOverlayAttached()) {
                blockedPkg = visibleTop.pkg
                attachBlockOverlay(visibleTop)
            }
            return
        }
        // Build 226: a visible show supersedes every earlier
        // auto-hide timer (guard callers re-arm theirs right after).
        blockOverlayGen++
        handler.removeCallbacks(uninstallOverlayHide)
        handler.removeCallbacks(uninstallOverlayHideChecked)
        handler.removeCallbacks(installSessionHideChecked)
        if (installSessionId < 0) installSessionOverlayId = -1
        hideOverlay() // never stack the power-menu shield under the block screen
        if (guard) {
            // Batch 2 re-verify (item 2): TWO guards stack. The
            // old single guard slot meant a second guard (DNS
            // over uninstall, install over app-info...) displaced
            // the first, and its pop uncovered the first guard's
            // still-open page on a static screen. Same guard
            // refreshes in place; a different guard pushes, cap
            // two guard entries (oldest dropped + dedup reset,
            // its pop-rescan re-blocks if still present).
            val sameGuard = top != null && top.guard &&
                top.pkg == pkg && top.sub == subText &&
                top.title == titleText &&
                top.installSessionId == installSessionId
            if (sameGuard) {
                entry.hideKind = top!!.hideKind
                overlayStack[overlayStack.size - 1] = entry
            } else {
                while (overlayStack.count { it.guard } >= 2) {
                    val victim = overlayStack.firstOrNull { it.guard }
                        ?: break
                    overlayStack.remove(victim)
                    noteOverlayEntryRemoved(victim)
                }
                overlayStack.add(entry)
            }
        } else {
            // Keep other panes' persistent entries that are still
            // on screen; drop the rest (the user moved on).
            val removed = overlayStack.filter {
                !it.guard && (it.pkg == pkg || !pkgStillVisible(it.pkg))
            }
            overlayStack.removeAll {
                !it.guard && (it.pkg == pkg || !pkgStillVisible(it.pkg))
            }
            removed.forEach { noteOverlayEntryRemoved(it) }
            overlayStack.add(entry)
            prunePersistentEntries(keepPkg = pkg)
        }
        blockedPkg = pkg
        attachBlockOverlay(entry)
    }

    /** Cap the persistent sub-stack (split panes + PiP): at most
     *  3 entries, oldest non-visible first, never [keepPkg]. */
    private fun prunePersistentEntries(keepPkg: String) {
        while (overlayStack.count { !it.guard } > 3) {
            val victim = overlayStack.firstOrNull {
                !it.guard && it.pkg != keepPkg && !pkgStillVisible(it.pkg)
            } ?: overlayStack.firstOrNull {
                !it.guard && it.pkg != keepPkg
            } ?: break
            overlayStack.remove(victim)
            // Pruned entry may still be on screen in its pane:
            // reset dedups so its next scan re-blocks instead
            // of being deduped away (item 2).
            noteOverlayEntryRemoved(victim)
        }
    }

    /** Global daily-limit pkg mirrors the newest daily entry
     *  still on the stack - never a stale removed/other pkg. */
    private fun syncDailyLimitOverlayPkg() {
        dailyLimitOverlayPkg = overlayStack
            .lastOrNull { it.dailyLimitPkg != null }?.dailyLimitPkg
    }

    /** An entry left the stack without a hide: forget the
     *  dedups that would stop its page/app re-blocking. */
    private fun noteOverlayEntryRemoved(entry: OverlayEntry) {
        resetSiteCheckDedup()
        if (lastBlockPkg == entry.pkg) {
            lastBlockPkg = null
            lastBlockAt = 0L
        }
        syncDailyLimitOverlayPkg()
    }

    /** Is a guard entry still a live block (detach restore)?
     *  A Play-session guard lives while its session is
     *  blockable, wherever the user is; other guards need
     *  their package still on screen, or a short Home/SystemUI
     *  transition grace - never resurrection over Home long
     *  after Back already left the guard page (item 2). */
    private fun guardEntryValid(entry: OverlayEntry): Boolean {
        if (entry.installSessionId >= 0) {
            if (!installGuardOn || !protectingOrArmed()) return false
            return installSessions().any {
                it.sessionId == entry.installSessionId &&
                    playSessionBlockable(it)
            }
        }
        if (!protecting() && !entry.limitActive) return false
        if (pkgStillVisible(entry.pkg)) return true
        val fg = lastForegroundPkg
        if (fg == entry.pkg) return true
        val transitionFg = fg == null || isLauncherPkg(fg) ||
            isSystemUiPkg(fg)
        return transitionFg &&
            SystemClock.uptimeMillis() - entry.shownAt < 2500
    }

    /** Bounded re-attach retry after a system detach / failed
     *  attach: 400 ms, 800 ms, 1.6 s, 3.2 s, 6.4 s, then the
     *  30 s ticker backstop takes over. */
    private fun scheduleDetachRetry() {
        if (detachRetryAttempts >= 5) return
        detachRetryAttempts++
        handler.removeCallbacks(detachRetryRunnable)
        handler.postDelayed(
            detachRetryRunnable, 400L shl (detachRetryAttempts - 1)
        )
    }

    /** Re-show the stack top when the view was detached under
     *  us. Rescans first: a guard page/site that is still there
     *  re-blocks on its own (new entry/timer), and only a still-
     *  valid surviving entry is re-attached with its hide timer
     *  re-armed. An entry whose block ended is popped/hidden,
     *  never resurrected. */
    private fun maybeRestoreDetachedOverlay() {
        val top = overlayStack.lastOrNull() ?: return
        if (isBlockOverlayAttached()) return
        val gen = blockOverlayGen
        rescanForegroundNow()
        if (isBlockOverlayAttached() || blockOverlayGen != gen) return
        val current = overlayStack.lastOrNull() ?: return
        if (current !== top) return
        if (!current.guard && !persistentEntryValid(current)) {
            detachRetryAttempts = 0
            hideOrPopGuardOverlay()
            return
        }
        if (current.guard && !guardEntryValid(current)) {
            detachRetryAttempts = 0
            popGuardOverlay()
            return
        }
        blockedPkg = current.pkg
        limitBlockActive = current.limitActive
        syncDailyLimitOverlayPkg()
        attachBlockOverlay(current)
        if (current.guard) rearmGuardHide(current)
    }

    /** Is a persistent entry underneath still a live block? */
    private fun persistentEntryValid(entry: OverlayEntry): Boolean {
        val daily = entry.dailyLimitPkg
        val stateValid = protecting() ||
            (entry.limitActive && (daily == null || limitReached(daily)))
        if (!stateValid) return false
        if (pkgStillVisible(entry.pkg)) return true
        val fg = lastForegroundPkg
        if (fg == entry.pkg) return true // window list lagging the event
        // Verification edges (item 2): Home/Recents/SystemUI only
        // keeps an entry valid through a short transition grace
        // after it was shown. Before, any "launcher"-named
        // foreground kept a stale entry valid forever and the
        // guard pop restored the block over Home. A different
        // real app (or our own app) in front with the entry app
        // gone means the block is over; returning re-blocks via
        // its window event / the pop rescan.
        val transitionFg = fg == null || isLauncherPkg(fg) ||
            isSystemUiPkg(fg)
        return transitionFg &&
            SystemClock.uptimeMillis() - entry.shownAt < 2500
    }

    /** Pop the top guard entry: restore the persistent block
     *  underneath when it is still valid, else hide everything.
     *  This is what guard auto-hide timers call - a guard timer
     *  must never uncover a persistent block. */
    private fun popGuardOverlay() {
        val top = overlayStack.lastOrNull()
        if (top == null || !top.guard) {
            hideBlockOverlay()
            scheduleGuardRecheck("rescan", top?.pkg ?: "", -1, 250)
            return
        }
        blockOverlayGen++
        handler.removeCallbacks(uninstallOverlayHide)
        handler.removeCallbacks(uninstallOverlayHideChecked)
        handler.removeCallbacks(installSessionHideChecked)
        installSessionOverlayId = -1
        overlayStack.removeAt(overlayStack.size - 1)
        restoreTopPersistentOrHide()
        // Verification edges (item 2): EVERY pop rescans. The
        // page/app/site under the guard may still be there on a
        // static screen (Back failed, other split pane, staged
        // session) with no event coming to re-block it; the
        // rescan also re-checks a displaced Play session, so the
        // old bgsession-only recheck is subsumed.
        scheduleGuardRecheck("rescan", top.pkg, -1, 250)
    }

    /** Re-arm a restored guard entry's own auto-hide. */
    private fun rearmGuardHide(entry: OverlayEntry) {
        when {
            entry.installSessionId >= 0 ->
                scheduleInstallSessionHideChecked(entry.installSessionId)
            entry.hideKind == "checked" -> {
                uninstallHideDeadline =
                    SystemClock.uptimeMillis() + 10000
                scheduleBlockOverlayHideChecked()
            }
            else -> scheduleBlockOverlayHide()
        }
    }

    /** After a pop, restore the newest still-valid entry -
     *  a second guard underneath (item 2) or a persistent
     *  block - dropping stale ones, else hide everything. */
    private fun restoreTopPersistentOrHide() {
        while (true) {
            val under = overlayStack.lastOrNull()
            if (under == null) {
                hideBlockOverlay()
                return
            }
            if (under.guard) {
                if (guardEntryValid(under)) {
                    blockedPkg = under.pkg
                    limitBlockActive = under.limitActive
                    syncDailyLimitOverlayPkg()
                    attachBlockOverlay(under)
                    rearmGuardHide(under)
                    return
                }
                overlayStack.removeAt(overlayStack.size - 1)
                noteOverlayEntryRemoved(under)
                continue
            }
            if (persistentEntryValid(under)) {
                blockedPkg = under.pkg
                limitBlockActive = under.limitActive
                syncDailyLimitOverlayPkg()
                attachBlockOverlay(under)
                return
            }
            overlayStack.removeAt(overlayStack.size - 1)
            noteOverlayEntryRemoved(under)
        }
    }

    /** Event-driven hide: pop the guard only when a persistent
     *  block underneath is still on screen in its pane; otherwise
     *  hide everything (the user genuinely moved on). */
    private fun hideOrPopGuardOverlay() {
        val top = overlayStack.lastOrNull() ?: run {
            hideBlockOverlay()
            return
        }
        if (top.guard) {
            val under = overlayStack.lastOrNull { !it.guard }
            if (under != null && pkgStillVisible(under.pkg) &&
                persistentEntryValid(under)
            ) {
                popGuardOverlay()
            } else {
                hideBlockOverlay()
                scheduleGuardRecheck("rescan", top.pkg, -1, 250)
            }
            return
        }
        // Persistent top whose app left: pop ONLY it and restore
        // the other pane's persistent block when still valid
        // (item 2, split two persistent), instead of uncovering
        // both with one hide.
        overlayStack.removeAt(overlayStack.size - 1)
        noteOverlayEntryRemoved(top)
        if (overlayStack.isNotEmpty()) {
            blockOverlayGen++
            restoreTopPersistentOrHide()
        } else {
            hideBlockOverlay()
        }
        scheduleGuardRecheck("rescan", top.pkg, -1, 250)
    }

    /** Drop the persistent entry under a guard (its block ended,
     *  e.g. the daily limit lifted at midnight) without touching
     *  the guard on top. */
    private fun removePersistentEntry() {
        // Only the daily-limit entry goes - another pane's
        // persistent block under the same guard stays (item 2).
        val dl = dailyLimitOverlayPkg
        val it = overlayStack.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (!e.guard && e.dailyLimitPkg != null &&
                (dl == null || e.dailyLimitPkg == dl)
            ) {
                it.remove()
                noteOverlayEntryRemoved(e)
            }
        }
    }

    private fun hideBlockOverlay(rescanAfter: Boolean = true) {
        // Build 226: a manual/event hide also disarms pending
        // auto-hide timers, so they cannot hide the NEXT overlay.
        blockOverlayGen++
        handler.removeCallbacks(uninstallOverlayHide)
        handler.removeCallbacks(uninstallOverlayHideChecked)
        handler.removeCallbacks(installSessionHideChecked)
        installSessionOverlayId = -1
        val hiddenPkg = blockedPkg ?: ""
        overlayStack.clear()
        // Lock-end / event hide uncovers a static page: rescan
        // so always-on guards and daily limits re-block at once
        // instead of waiting for an event that may never come.
        if (rescanAfter) {
            scheduleGuardRecheck("rescan", hiddenPkg, -1, 250)
        }
        val v = blockOverlay
        if (v == null || !isBlockOverlayAttached()) {
            // nothing is really up: clear the state without touching WindowManager
            blockOverlayAttached = false
            blockedPkg = null
            limitBlockActive = false
            dailyLimitOverlayPkg = null // build 221
            resetSiteCheckDedup()
            return
        }
        try {
            v.animate().cancel()
            v.alpha = 1f
            v.scaleX = 1f
            v.scaleY = 1f
            blockOverlayIcon?.animate()?.cancel()
            blockOverlayIcon?.let {
                it.scaleX = 1f
                it.scaleY = 1f
            }
            val wm = getSystemService(WINDOW_SERVICE) as WindowManager
            wm.removeViewImmediate(v)
            // only now is the screen really gone: clear the state
            blockOverlayAttached = false
            blockedPkg = null
            limitBlockActive = false
            dailyLimitOverlayPkg = null // build 221
            resetSiteCheckDedup()
        } catch (ex: Exception) {
            Log.e(TAG, "hideBlockOverlay failed", ex)
            // removal failed: the view may still be up, so keep the
            // flag - isBlockOverlayAttached() reconciles it with
            // the view on the next check
        }
    }

    /**
     * The block screen is gone: forget which URLs and typed texts were
     * already checked, so returning to the same page re-checks and
     * re-blocks. Without this the dedup keys (set when the block first
     * fired) would skip the check forever — the user could walk
     * straight back to the blocked page and it would never block again.
     * Called on every hide, including the nothing-attached path: with
     * no overlay up there is no in-progress block to protect. NOT
     * called when removal fails — the screen may still be up then, so
     * the block state stays.
     */
    private fun resetSiteCheckDedup() {
        lastCheckedKwUrl = ""
        lastCheckedUrl = ""
        lastCheckedTypedKw = ""
        // Batch 2 (item 3): the same-domain overlay dedup was not
        // reset on hide - returning to the same blocked domain
        // within 2 s of the hide was silently skipped.
        lastSiteOverlayDomain = ""
        lastSiteOverlayAt = 0L
    }

    // ---------- site block: shared "block this site" path ----------

    /**
     * One shared path for all site-block triggers: a DNS query seen by the
     * VPN, an address-bar URL seen here, a keyword in a URL, or a keyword
     * typed in any text field. Shows the block screen with the
     * domain/keyword as its title and logs the attempt (kind "site"). The
     * overlay only appears while a lock is running and the right app is in
     * front — a background prefetch must not cover whatever the user is
     * doing. For URL/DNS triggers that means a browser; for typed-text
     * triggers ([allowAnyApp]) any app counts — keywords block wherever
     * they are typed. Throttled: the same domain at most once per 2 s; a
     * new domain always refreshes the screen at once.
     *
     * [reason] is the diagnostics kind ("site" for DNS, "url" for an
     * address-bar URL, "kw_url" for a keyword in a URL, "kw_typed" for a
     * keyword typed in a text field, "kw_visible" for a keyword in visible
     * screen text); [detail] is what matched (the domain or the keyword),
     * defaulting to the displayed title.
     */
    /** Returns true when the block is up (or already up for this
     *  domain inside the 2 s throttle), false when gated out -
     *  callers must not set their dedup key on false, or the
     *  same page is poisoned and never re-checked (item 3). */
    private fun onSiteBlocked(domain: String, pkg: String?, allowAnyApp: Boolean = false, reason: String = "site", detail: String? = null): Boolean {
        try {
            if (!protecting()) return false
            val fg = pkg ?: lastForegroundPkg
            if (fg == null) return false
            // Batch 2 re-verify (item 6): Custom Tab / in-app
            // WebView pages live in a NON-browser foreground
            // package, and a DNS-block hit there was gated out
            // by the browser-only check - no overlay at all.
            // A visible foreground app (not Home/SystemUI/own)
            // counts: its WebView/Custom Tab is what fetched
            // the domain. A background package still does not.
            val allowed = allowAnyApp || isBrowser(fg) ||
                (fg == lastForegroundPkg && fg != packageName &&
                    !isLauncherPkg(fg) && !isSystemUiPkg(fg) &&
                    pkgStillVisible(fg))
            if (!allowed) return false
            val now = SystemClock.uptimeMillis()
            if (domain == lastSiteOverlayDomain && now - lastSiteOverlayAt < 2000) return true
            lastSiteOverlayAt = now
            lastSiteOverlayDomain = domain
            limitBlockActive = false // a lock block, not a limit block
            // Build 237 (phone test): guard overlay with the 3 s
            // auto-hide, like uninstall/install. The old persistent
            // overlay never left by itself when Back stayed in the
            // same app - the user had to press Home. The hide
            // rescans first: keyword/site still present re-blocks,
            // clear page is uncovered.
            showBlockOverlay(
                fg,
                L.t("This site is blocked while the lock runs", "লক চলাকালীন এই সাইট ব্লক করা আছে"),
                titleOverride = domain, guard = true
            )
            scheduleBlockOverlayHide()
            // navigate away from the blocked page: Android has no API to
            // close another app's browser tab, so Back is the closest
            // reliable move — with history it leaves the blocked page, on
            // a fresh tab it exits the browser (returning re-blocks: the
            // dedup resets when the screen hides). One press per block;
            // the 2 s throttle above bounds repeats. The overlay is
            // NOT_FOCUSABLE, so Back reaches the app underneath,
            // not the overlay.
            // Batch 1 (item 13): Back only into the pane holding
            // the blocked page; a non-focused pane/PiP gets Home
            // (overlay already covers the screen either way).
            pressBackForPkg(fg)
            Extra.logAttempt(this, reason, fg, detail ?: domain)
            return true
        } catch (ex: Exception) {
            Log.e(TAG, "site block overlay failed", ex)
            return false
        }
    }

    // ---------- site block: URL detection (accessibility) ----------

    /**
     * The address-bar text changed in a browser: the event carries the new
     * text, so no tree scan is needed. Only the known address-bar view IDs
     * are trusted — typing anywhere else in the browser is ignored.
     */
    /** Batch 2 (item 6): is this view id an address bar, in ANY
     *  package? Exact known browser ids, plus the id NAME shapes
     *  Custom Tab / WebView toolbars use (url_bar, location_bar,
     *  omnibar...). A plain search_box in a non-browser app is
     *  not an address bar and does not count here. */
    private fun isAddressBarViewId(vid: String): Boolean {
        if (vid.isEmpty()) return false
        if (addressBarIds.contains(vid)) return true
        val name = vid.substringAfterLast('/').lowercase()
        val names = setOf(
            "url_bar", "location_bar", "location_bar_edit_text",
            "omnibar", "omnibox", "address_bar", "urlbar",
            "toolbar_url", "url_view", "mozac_browser_toolbar_url_view",
            "url_bar_title", "omnibartextinput", "addressbar"
        )
        if (names.contains(name)) return true
        return name.contains("url_bar") || name.contains("location_bar") ||
            name.contains("omnibar") || name.contains("omnibox") ||
            name.contains("address_bar")
    }

    private fun onBrowserTextChanged(e: AccessibilityEvent) {
        try {
            val src = e.source ?: return
            val vid = try { src.viewIdResourceName } catch (_: Exception) { null } ?: ""
            if (!isAddressBarViewId(vid)) return
            val text = e.text?.joinToString("") ?: return
            maybeCheckUrl(e.packageName?.toString() ?: return, text)
        } catch (ex: Exception) {
            Log.e(TAG, "browser text check failed", ex)
        }
    }

    /** Batch 2 (item 6): address-bar text changed in a NON-browser
     *  package (Custom Tab host app, in-app WebView toolbar).
     *  Same check as a browser address bar, allowed to cover any
     *  app - the host app is where the page is showing. */
    private fun onAddressBarTextChanged(e: AccessibilityEvent) {
        try {
            val src = e.source ?: return
            val vid = try { src.viewIdResourceName } catch (_: Exception) { null } ?: ""
            if (!isAddressBarViewId(vid)) return
            val text = e.text?.joinToString("") ?: return
            if (text.isBlank()) return
            maybeCheckUrl(
                e.packageName?.toString() ?: return, text, allowAnyApp = true
            )
        } catch (ex: Exception) {
            Log.e(TAG, "address-bar text check failed", ex)
        }
    }

    /** Batch 2 (item 6): scan one window tree for an address-bar
     *  node (any package) and check its text. An editable field
     *  at the top edge holding URL-like text also counts - that
     *  is an in-app browser toolbar whose id we do not know.
     *  Bounded walk; returns true when a candidate was checked. */
    private fun scanAddressBarNodes(
        root: AccessibilityNodeInfo, pkg: String, allowAnyApp: Boolean
    ): Boolean {
        val screenH = try { resources.displayMetrics.heightPixels } catch (_: Exception) { 0 }
        val screenW = try { resources.displayMetrics.widthPixels } catch (_: Exception) { 0 }
        // Edges are relative to THIS window (split lower pane),
        // and BOTH edges count: bottom-toolbar browsers / Custom
        // Tabs put the address bar at the bottom (item 6 - an
        // unknown-id bottom bar was never a candidate).
        val rootBounds = Rect()
        try { root.getBoundsInScreen(rootBounds) } catch (_: Exception) { }
        val rootTop = if (rootBounds.isEmpty) 0 else rootBounds.top
        val rootH = if (rootBounds.isEmpty) screenH else rootBounds.height()
        val rootW = if (rootBounds.isEmpty) screenW else rootBounds.width()
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.add(root)
        var used = 0
        var checked = false
        try {
            while (stack.isNotEmpty() && used < 600) {
                val n = stack.removeFirst()
                used++
                try {
                    val vid0 = try {
                        n.viewIdResourceName
                    } catch (_: Exception) { null } ?: ""
                    // Custom Tab toolbars often carry the URL in
                    // contentDescription, not text (item 6).
                    val descText = try {
                        n.contentDescription?.toString()?.trim() ?: ""
                    } catch (_: Exception) { "" }
                    val text = n.text?.toString()?.trim()
                        ?.takeIf { it.isNotEmpty() }
                        ?: if (isAddressBarViewId(vid0) &&
                            looksLikeUrl(descText)
                        ) descText else ""
                    if (text.isNotEmpty() && !n.isPassword) {
                        val vid = vid0
                        var candidate = isAddressBarViewId(vid)
                        if (!candidate && looksLikeUrl(text)) {
                            val r = Rect()
                            try { n.getBoundsInScreen(r) } catch (_: Exception) { }
                            val relTop = r.top - rootTop
                            val relBottom = r.bottom - rootTop
                            val nearEdge = rootH <= 0 ||
                                relTop < rootH / 5 ||
                                relBottom > rootH * 4 / 5
                            val toolbarShape = rootW <= 0 ||
                                r.width() > rootW / 2
                            val shortBar = rootH <= 0 ||
                                r.height() in 1 until rootH / 8
                            candidate = if (r.isEmpty) {
                                n.isEditable
                            } else {
                                nearEdge && toolbarShape &&
                                    (n.isEditable || shortBar)
                            }
                        }
                        if (candidate) {
                            checked = true
                            maybeCheckUrl(pkg, text, allowAnyApp = allowAnyApp)
                        }
                    }
                    for (i in 0 until n.childCount) {
                        try { n.getChild(i)?.let { stack.add(it) } } catch (_: Exception) { }
                    }
                } catch (_: Exception) {
                } finally {
                    if (n !== root) {
                        try { n.recycle() } catch (_: Exception) { }
                    }
                }
            }
        } catch (ex: Exception) {
            Log.e(TAG, "address-bar node scan failed", ex)
        } finally {
            while (stack.isNotEmpty()) {
                val x = stack.removeFirst()
                if (x !== root) {
                    try { x.recycle() } catch (_: Exception) { }
                }
            }
        }
        return checked
    }

    /** Batch 2 (items 3/6): per-window throttled address-bar scan
     *  for non-browser packages; a throttled drop is rechecked. */
    private fun scanAddressBarWindow(
        pkg: String, windowId: Int, force: Boolean = false
    ) {
        if (guardThrottled("addrbar", pkg, windowId, 2000, force)) return
        try {
            // Per-window: a known window id scans THAT window
            // only, not every pane of the package (item 6/3).
            val roots = if (windowId >= 0) {
                listOfNotNull(windowRootByIdOrPkg(windowId, pkg))
            } else {
                windowRootsFor(pkg)
            }
            for (root in roots) {
                try {
                    scanAddressBarNodes(root, pkg, allowAnyApp = true)
                } finally {
                    try { root.recycle() } catch (_: Exception) { }
                }
            }
        } catch (ex: Exception) {
            Log.e(TAG, "address-bar window scan failed", ex)
        }
    }

    /**
     * A browser window just opened or a page loaded (new tab, app switch,
     * in-tab navigation, or RETURNING to the browser after a block): scan
     * the tree once for the address bar and check its text, and also
     * check any typed-text field's text — returning fires no typing
     * event, so a keyword still sitting in a text field would otherwise
     * never be re-checked. Throttled to once per 2 s — content changes fire
     * often while a page loads. [force] bypasses the throttle for the
     * lock-start scan, which fires at most once per lock. If no address
     * bar is found by view ID, the fallback scan below looks for
     * URL-like text instead — browser updates rename IDs, and a missed
     * ID must not mean a missed block.
     */
    /**
     * Build 200 (audit A2): roots of every window belonging to [pkg],
     * not just the active one — in split-screen the app can sit in
     * the non-focused pane while rootInActiveWindow is the other app.
     * Falls back to the active root when the windows list is empty.
     * Caller recycles every returned root.
     */
    private fun windowRootsFor(pkg: String): List<AccessibilityNodeInfo> {
        val roots = ArrayList<AccessibilityNodeInfo>()
        try {
            for (w in windows ?: emptyList()) {
                try {
                    val r = w.root ?: continue
                    if (r.packageName?.toString() == pkg) roots.add(r)
                    else try { r.recycle() } catch (_: Exception) { }
                } catch (_: Exception) { }
            }
        } catch (_: Exception) { }
        if (roots.isEmpty()) {
            try {
                val r = rootInActiveWindow
                if (r != null && r.packageName?.toString() == pkg) roots.add(r)
                else try { r?.recycle() } catch (_: Exception) { }
            } catch (_: Exception) { }
        }
        return roots
    }

    private fun onBrowserWindowChanged(
        pkg: String, force: Boolean = false, windowId: Int = -1
    ) {
        // Batch 2 (item 3): per-window 2 s throttle; the dropped
        // last scan on a static page is rechecked, not lost.
        if (guardThrottled("browser", pkg, windowId, 2000, force)) return
        try {
            // Build 200 (audit A2): scan every window of this browser
            // (split-screen pane included), not only the active root.
            // Only scan when a watched browser is actually present —
            // the event package can be stale (e.g. the lock was just
            // started from this app while the browser was behind it);
            // windowRootsFor only returns roots of this package.
            val browserRoots = if (windowId >= 0) {
                listOfNotNull(windowRootByIdOrPkg(windowId, pkg))
            } else {
                windowRootsFor(pkg)
            }
            for (root in browserRoots) {
            try {
                if (!isBrowser(root.packageName?.toString())) continue
                var foundAddressBar = false
                for (id in addressBarIds) {
                    val nodes = try {
                        root.findAccessibilityNodeInfosByViewId(id)
                    } catch (ex: Exception) {
                        continue
                    }
                    try {
                        for (n in nodes) {
                            val text = n.text?.toString() ?: ""
                            if (text.isNotEmpty()) {
                                maybeCheckUrl(pkg, text)
                                foundAddressBar = true
                                break
                            }
                        }
                    } finally {
                        for (n in nodes) {
                            try { n.recycle() } catch (_: Exception) { }
                        }
                    }
                    if (foundAddressBar) break
                }
                // Batch 2 (item 6): address-bar id NAME in this
                // browser (Custom Tab toolbar ids differ) before
                // the URL-like fallback.
                if (!foundAddressBar) {
                    foundAddressBar = scanAddressBarNodes(root, pkg, allowAnyApp = false)
                }
                // no address bar by ID — fall back to URL-like text in the tree
                if (!foundAddressBar) scanForUrlLikeText(root, pkg)
                // also check typed-text fields: the address bar alone does
                // not catch a keyword sitting in a text field, and
                // returning to the browser fires no typing event at all
                if (siteKwOn) scanTypedFields(root, pkg)
            } finally {
                try { root.recycle() } catch (_: Exception) { }
            }
            }
        } catch (ex: Exception) {
            Log.e(TAG, "browser window scan failed", ex)
        }
    }

    /**
     * Batch 1 (item 5): FULL foreground rescan. A lock engaging, an
     * armed session beginning, the service re-binding, a guard
     * being strengthened, or a split-screen focus change fires no
     * window event for a page/dialog/app that is already open - so
     * every visible window (both split panes, PiP, dialogs) is
     * re-checked with every guard, in the same order as
     * onAccessibilityEvent: uninstall, DNS, user, install, app
     * info, Accessibility/guarded pages, then app routing
     * (limit/whitelist/full/reels/search/focus), then site/keyword
     * scans per package. Each guard gates itself (always-on vs
     * protecting vs armed vs toggles), so this is safe to run in
     * any state; normal Settings, the search list and normal apps
     * pass through exactly as they do on a real event. Synthetic
     * events carry the window's own root, so no guard ever scans
     * the other pane by mistake.
     */
    private fun rescanForegroundNow() {
        try {
            val candidates = ArrayList<AccessibilityNodeInfo>()
            try {
                for (w in windows ?: emptyList()) {
                    try {
                        val r = try { w.root } catch (_: Exception) { null }
                        if (r != null) candidates.add(r)
                    } catch (_: Exception) {
                    } finally {
                        try { w.recycle() } catch (_: Exception) { }
                    }
                }
            } catch (_: Exception) { }
            try { rootInActiveWindow?.let { candidates.add(it) } } catch (_: Exception) { }
            val seenWindows = HashSet<String>()
            val roots = ArrayList<Pair<AccessibilityNodeInfo, String>>()
            for (root in candidates) {
                val pkg = root.packageName?.toString()
                if (pkg == null || pkg == packageName ||
                    pkg.contains("inputmethod") || pkg.contains("keyboard")
                ) {
                    try { root.recycle() } catch (_: Exception) { }
                    continue
                }
                val bounds = Rect()
                try { root.getBoundsInScreen(bounds) } catch (_: Exception) { }
                val windowKey = if (rootWindowId(root) >= 0) {
                    "w${rootWindowId(root)}"
                } else {
                    "$pkg|${root.className}|${bounds.flattenToString()}"
                }
                if (!seenWindows.add(windowKey)) {
                    try { root.recycle() } catch (_: Exception) { }
                    continue
                }
                // Build 190: preserve the dialog signal. The root class
                // of a dialog window is often a plain FrameLayout, so
                // append a synthetic dialog class when the tree is a
                // dialog. Appended, never replacing: a search activity
                // class stays visible, so the search-screen exclusion
                // in the guards still applies.
                val rootCls = root.className?.toString() ?: ""
                val dialogCls = dialogLikeClass(root)
                val syntheticCls = if (dialogCls != null) "$rootCls $dialogCls" else rootCls
                roots.add(Pair(root, syntheticCls))
            }
            if (roots.isEmpty()) {
                // Window list momentarily empty (re-bind): fall back
                // to the remembered foreground package for the
                // browser/keyword scan; the delayed rescan passes
                // re-check with real windows.
                scanBrowserNow()
            }
            // Dialog windows first (a pre-opened confirmation is the
            // dangerous one), then guarded/installer/Store windows,
            // then ordinary apps.
            roots.sortWith(compareByDescending { pair ->
                val pkg = pair.first.packageName?.toString() ?: ""
                var score = 0
                if (pair.second.contains("dialog", ignoreCase = true)) score += 4
                if (isGuarded(pkg) || pkg == "com.android.vending") score += 2
                if (pkg.contains("settings")) score += 1
                score
            })
            val siteScannedPkgs = HashSet<String>()
            var storeSeen = false
            for ((root, syntheticCls) in roots) {
                var event: AccessibilityEvent? = null
                try {
                    val pkg = root.packageName?.toString() ?: continue
                    if (pkg == "com.android.vending") storeSeen = true
                    val e = AccessibilityEvent.obtain(
                        AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                    )
                    event = e
                    e.packageName = pkg
                    e.className = syntheticCls
                    // Same guard order as onAccessibilityEvent.
                    onUninstallAttempt(e, root)
                    onDnsGuard(e, root)
                    onUserGuard(e, root)
                    onInstallGuard(e, root)
                    onAppInfoGuard(e, root)
                    if (protectingOrArmed() && isGuarded(pkg)) {
                        onAccessibilityGuard(e, root)
                        onGuarded(e, root)
                    }
                    // App routing, same order/exclusions as events.
                    if (pkg.contains("systemui")) {
                        onSystemUi(e)
                    } else if (limitReached(pkg)) {
                        onLimitBlockedApp(e)
                    } else if (!protecting()) {
                        // armed/normal: apps stay open
                    } else if (wlOn && !isWhitelisted(pkg)) {
                        onWhitelistBlockedApp(e)
                    } else if (abOn && abFull.contains(pkg)) {
                        onFullBlockedApp(e)
                    } else if (abOn && (abReels.contains(pkg) || abMsg.contains(pkg))) {
                        if (abReels.contains(pkg)) onReelsApp(e, root)
                        if (abMsg.contains(pkg)) onMsgSearchApp(e, root)
                    } else if (focusOn && focusApps.contains(pkg)) {
                        onFocusApp(e)
                    }
                    // Site/keyword: once per package (both panes are
                    // scanned inside these helpers by package).
                    // Verification edges (item 3): engage/rebind
                    // scans run UNDER an overlay too - a guard
                    // screen (or another pane's persistent block)
                    // used to skip the browser page entirely, and
                    // its pop uncovered a static blocked page.
                    // Only the overlay top's own package is skipped
                    // for the visible-text scan inside that helper
                    // (its title holds the keyword); address-bar
                    // and typed checks are real text either way and
                    // a hit stacks as a persistent entry.
                    if (protecting() && (siteUrlOn || siteKwOn) &&
                        pkg != packageName && !pkg.contains("systemui") &&
                        // Per WINDOW, not per package: both split
                        // panes of one browser/host are scanned
                        // (wid -1 on old APIs scans all roots).
                        siteScannedPkgs.add("$pkg|${rootWindowId(root)}")
                    ) {
                        if (isBrowser(pkg)) {
                            onBrowserWindowChanged(
                                pkg, force = true,
                                windowId = rootWindowId(root)
                            )
                        } else {
                            // Batch 2 (item 6): Custom Tab / WebView
                            // address bar in a non-browser package.
                            scanAddressBarWindow(
                                pkg, rootWindowId(root), force = true
                            )
                            if (siteKwOn) {
                                scanForegroundTypedFields(
                                    pkg, force = true,
                                    windowId = rootWindowId(root)
                                )
                                // attempt=1 bypasses the 2 s visible-text
                                // throttle for this engage/rebind pass
                                scanVisibleTextForKeywords(pkg, attempt = 1)
                            }
                        }
                    }
                } finally {
                    try { event?.recycle() } catch (_: Exception) { }
                    try { root.recycle() } catch (_: Exception) { }
                }
            }
            // Staged Play Store sessions even when the Store window
            // is not visible (background install while armed or
            // protecting). Foreground Store: Back is allowed;
            // background: overlay only, no Back into another app.
            if (installGuardOn && protectingOrArmed()) {
                checkPlayStoreSessions(background = !storeSeen)
            }
        } catch (ex: Exception) {
            Log.e(TAG, "foreground rescan failed", ex)
        }
    }

    private fun scanBrowserNow() {
        try {
            if (!protecting() || !(siteUrlOn || siteKwOn)) return
            val pkg = lastForegroundPkg ?: return
            if (pkg == packageName) return
            if (isBrowser(pkg)) {
                onBrowserWindowChanged(pkg, force = true)
            } else if (siteKwOn) {
                scanForegroundTypedFields(pkg, force = true)
                scanVisibleTextForKeywords(pkg, attempt = 1)
            }
        } catch (ex: Exception) {
            Log.e(TAG, "lock-start browser scan failed", ex)
        }
    }

    /**
     * Fallback URL discovery: the address bar was not found by view ID
     * (browser updates rename IDs). Bounded breadth-first walk over the
     * window tree looking for URL-like text — any node whose text has a
     * scheme, starts with "www.", or looks like a domain with a path.
     * EditText nodes (address bars are edit fields) and nodes near the top
     * or bottom edge of the screen are checked; page copy in the middle is
     * skipped, so a link printed on a page does not trigger a block. At
     * most 3 candidates are checked and the walk is capped at 600 nodes,
     * so a big page tree cannot stall the service. Nodes are recycled as
     * the walk goes, following the same pattern as the reels scan.
     */
    private fun scanForUrlLikeText(root: AccessibilityNodeInfo, pkg: String) {
        val screenH = try { resources.displayMetrics.heightPixels } catch (_: Exception) { 0 }
        val seen = HashSet<String>()
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.add(root)
        var used = 0
        var checked = 0
        try {
            while (stack.isNotEmpty() && used < 600 && checked < 3) {
                val n = stack.removeFirst()
                used++
                try {
                    val text = n.text?.toString()?.trim() ?: ""
                    if (text.isNotEmpty() && looksLikeUrl(text) && seen.add(text)) {
                        val cls = n.className?.toString() ?: ""
                        val isEdit = cls.contains("EditText")
                        val r = Rect()
                        try { n.getBoundsInScreen(r) } catch (_: Exception) { }
                        // address bars sit at the top (or bottom) edge of
                        // the screen; page links sit in the middle
                        val nearEdge = screenH <= 0 || r.top < screenH / 5 || r.top > screenH * 4 / 5
                        if (isEdit || nearEdge) {
                            checked++
                            maybeCheckUrl(pkg, text)
                        }
                    }
                    for (i in 0 until n.childCount) {
                        try { n.getChild(i)?.let { stack.add(it) } } catch (_: Exception) { }
                    }
                } catch (_: Exception) {
                } finally {
                    if (n !== root) {
                        try { n.recycle() } catch (_: Exception) { }
                    }
                }
            }
        } catch (ex: Exception) {
            Log.e(TAG, "url-like text scan failed", ex)
        } finally {
            while (stack.isNotEmpty()) {
                val x = stack.removeFirst()
                if (x !== root) {
                    try { x.recycle() } catch (_: Exception) { }
                }
            }
        }
    }

    /** True when [text] looks like a URL rather than page copy: it has a
     * scheme, starts with www., or is a bare domain (optionally with a
     * path/query). Spaces or newlines disqualify it. */
    private fun looksLikeUrl(text: String): Boolean {
        val s = text.trim()
        if (s.isEmpty() || s.length > 2048) return false
        if (s.contains(' ')) return false
        val lower = s.lowercase()
        val host = hostFromUrl(s) ?: return false
        if (lower.startsWith("http://") || lower.startsWith("https://") ||
            lower.startsWith("www.") ||
            Regex("^(https?):[/\\\\]+").containsMatchIn(lower) ||
            lower.startsWith("\\\\")
        ) return true
        // Batch 2 (item 6): userinfo shape without a scheme -
        // "example.com@blocked.com" is a URL (host after the last
        // @), "user@example.com" is an email, not a page.
        val authority = lower.substringBefore('#')
            .substringBefore('/').substringBefore('?')
        if (authority.contains('@')) {
            val beforeAt = authority.substringBeforeLast('@')
            val afterAt = lower.substringAfterLast('@')
            if (!beforeAt.contains('.') && !afterAt.contains('/')) return false
        }
        if (host == "localhost") return true
        val tld = host.substringAfterLast('.', "")
        if (tld.all { it.isDigit() }) return true // IPv4 literal
        return tld.length >= 2 && tld.all { it.isLetter() }
    }

    /** Host + path/query, lowercase, scheme/userinfo/fragment
     *  stripped - for full-URL matching and dedup. Batch 2
     *  (item 6): a user-list domain sitting in the userinfo
     *  ("listed.com@other.com") or fragment ("other.com#listed.com")
     *  no longer substring-matches as if it were the host. */
    private fun normalizeUrlText(raw: String, host: String): String {
        var s = raw.trim().lowercase()
            // Backslash scheme separators: browsers treat
            // https:\\host and \\host as https://host.
            .replace(Regex("^(https?):[/\\\\]+"), "\$1://")
            .replace(Regex("^[/\\\\]{2}"), "//")
            .replace("\t", "").replace("\r", "").replace("\n", "")
        if (s.startsWith("http://")) s = s.substring(7)
        else if (s.startsWith("https://")) s = s.substring(8)
        else if (s.startsWith("//")) s = s.substring(2)
        s = s.substringBefore('#')
        // Drop userinfo (raw or %40-encoded) from the authority
        // so a listed domain there cannot substring-match.
        run {
            var authEnd = s.length
            for (i in s.indices) {
                if (s[i] == '/' || s[i] == '?' || s[i] == '\\') {
                    authEnd = i
                    break
                }
            }
            val authority = s.substring(0, authEnd)
                .replace("%40", "@")
            if (authority.contains('@')) {
                s = authority.substringAfterLast('@') +
                    s.substring(authEnd)
            }
        }
        var cut = -1
        for (i in s.indices) {
            val c = s[i]
            if (c == '/' || c == '?' || c == '\\') {
                cut = i
                break
            }
        }
        val rest = if (cut >= 0) s.substring(cut).replace('\\', '/') else ""
        return host + rest
    }

    /**
     * Keyword block: the FULL address-bar text (host + path + query) is
     * checked for any keyword — a case-insensitive match against the
     * built-in + custom lists (Aho-Corasick, linear in the text; short
     * keywords need a word boundary — see KeywordBlock). Runs
     * synchronously and INSTANTLY on every text change: the match is
     * microseconds, so no throttle may delay it — the block must fire
     * the moment the typed text first contains a keyword. Deduped on the
     * full text (not just the host), so navigating to a new path on the
     * same host re-checks. The dedup resets when the block screen hides,
     * so returning to the same page re-checks and re-blocks. On a match
     * the shared onSiteBlocked path covers the screen, titled with the keyword.
     */
    /** Domain occurrence in normalised URL text with a real
     *  boundary: "cation.com" inside "allocation.com" is a
     *  substring, not that domain; "/allocation.com" or
     *  ".allocation.com" is. Boundary = start or a delimiter
     *  before, end or a delimiter after (never a letter/digit/
     *  hyphen continuing the label). */
    private fun domainInNormalized(normalized: String, d: String): Boolean {
        var from = 0
        while (true) {
            val i = normalized.indexOf(d, from)
            if (i < 0) return false
            val beforeOk = i == 0 ||
                normalized[i - 1] in "/?&=#.:;,%@"
            val afterIdx = i + d.length
            val afterOk = afterIdx >= normalized.length ||
                normalized[afterIdx] in "/?&=#.:;,%"
            if (beforeOk && afterOk) return true
            from = i + 1
        }
    }

    private fun maybeCheckKeywords(
        pkg: String, rawText: String, attempt: Int = 0,
        allowAnyApp: Boolean = false, cycle: Int = 0
    ) {
        val text = rawText.trim()
        if (text.isEmpty()) return
        val key = "$pkg|${text.lowercase()}"
        if (key == lastCheckedKwUrl) return
        val kw = try {
            KeywordBlock.findMatch(applicationContext, text, Extra.siteKeywords(applicationContext))
        } catch (ex: Exception) {
            Log.e(TAG, "keyword check failed", ex)
            null
        }
        if (kw != null) {
            // Dedup only when the block actually went up; a
            // gated-out check (lock not yet engaging, wrong app
            // in front) must re-check on engage/return (item 3).
            if (protecting() && onSiteBlocked(L.t("Keyword: $kw", "কিওয়ার্ড: $kw"), pkg, allowAnyApp = allowAnyApp, reason = "kw_url", detail = kw)) {
                lastCheckedKwUrl = key
            }
            return
        }
        // Fail closed: built-in keyword list not loaded/usable yet -
        // a URL must not slip through on the custom list alone.
        // Build 190: the dedup key is NOT set while not ready (it used
        // to be, so this URL was never re-checked once the list
        // loaded), and a bounded recheck is scheduled instead.
        if (!KeywordBlock.ready()) {
            KeywordBlock.preload(applicationContext)
            if (protecting()) onSiteBlocked(
                L.t("Keyword list loading", "কিওয়ার্ড তালিকা লোড হচ্ছে"), pkg,
                allowAnyApp = allowAnyApp,
                reason = "kw_not_ready", detail = "keyword list not ready"
            ) // result ignored: dedup stays unset while not ready
            scheduleKwUrlRecheck(pkg, text, key, attempt, allowAnyApp, cycle)
            return
        }
        lastCheckedKwUrl = key
    }

    /** Bounded recheck of a URL keyword check skipped while the
     *  keyword list was loading: at most 20 tries, 700 ms apart, one
     *  pending at a time. Gives up silently after that — the dedup
     *  key stays unset, so the next address-bar event re-checks. */
    private fun scheduleKwUrlRecheck(
        pkg: String, text: String, key: String, attempt: Int,
        allowAnyApp: Boolean = false, cycle: Int = 0
    ) {
        // Bounded give-up, extended on a static page: exhausting
        // one cycle while this package is still on screen starts
        // a fresh cycle after a pause (at most 6), instead of
        // silently dropping a page that never fires another
        // event. Gone package / exhausted cycles = give up.
        if (attempt >= 20) {
            if (cycle < 6 && protecting() && siteKwOn &&
                (lastForegroundPkg == pkg || pkgStillVisible(pkg))
            ) {
                scheduleKwUrlRecheck(pkg, text, key, 0, allowAnyApp, cycle + 1)
            }
            return
        }
        val mapKey = key.take(1024)
        if (pendingKwUrl.containsKey(mapKey)) return
        capPending(pendingKwUrl)
        lateinit var runnable: Runnable
        runnable = Runnable {
            if (pendingKwUrl[mapKey] === runnable) pendingKwUrl.remove(mapKey)
            if (protecting() && siteKwOn) {
                maybeCheckKeywords(pkg, text, attempt + 1, allowAnyApp, cycle)
            }
        }
        pendingKwUrl[mapKey] = runnable
        handler.postDelayed(runnable, if (attempt == 0 && cycle > 0) 5000 else 700)
    }

    /**
     * The URL in a browser address bar may have changed: match it against
     * the user's own list (host suffix OR the domain appearing anywhere in
     * the full URL text — so www.xnxx.tv/search/top matches a user entry
     * of xnxx.tv even if the host parse ever fails) and then the 100k
     * blocklist. The blocklist check runs on a worker thread (the list
     * load may block on first use). Dedup is on the FULL normalized URL:
     * the same host with a new path must re-check, because the substring
     * match depends on the whole text — and the dedup resets when the
     * block screen hides, so returning to the same page re-checks.
     * At most one check per 2 s, and only one running at a time — a
     * skipped check is retried by a bounded recheck (build 190), not
     * dropped until the next URL change.
     */
    private fun maybeCheckUrl(
        pkg: String, rawText: String, attempt: Int = 0,
        allowAnyApp: Boolean = false, cycle: Int = 0
    ) {
        // keyword block first: it needs the full text, not just the host,
        // and it is independent of the URL-detection switch
        if (siteKwOn && protecting()) {
            maybeCheckKeywords(pkg, rawText, allowAnyApp = allowAnyApp)
        }
        if (!siteUrlOn || !protecting()) return
        val host = hostFromUrl(rawText) ?: return
        val normalized = normalizeUrlText(rawText, host)
        val key = "$pkg|$normalized"
        if (key == lastCheckedUrl) return
        val now = SystemClock.uptimeMillis()
        // Build 190: a check skipped by the 2 s throttle or by a check
        // already running used to be dropped — a cached blocked page
        // could stay open if no later URL event ever came. Schedule a
        // bounded recheck of this same URL instead of dropping it.
        // The dedup key stays unset until a check actually starts.
        if (now - lastUrlCheckAt < 2000) {
            scheduleUrlRecheck(pkg, rawText, key, attempt,
                2000 - (now - lastUrlCheckAt) + 50, allowAnyApp, cycle)
            return
        }
        if (urlCheckRunning) {
            scheduleUrlRecheck(pkg, rawText, key, attempt, 700, allowAnyApp, cycle)
            return
        }
        lastUrlCheckAt = now
        lastCheckedUrl = key
        urlCheckRunning = true
        val appCtx = applicationContext
        val t = Thread({
            try {
                // the user's own list first (fast): host suffix match, or
                // the domain appearing anywhere in the full URL text;
                // then the 100k blocklist (host suffix match)
                var blocked = false
                for (rawDomain in Extra.siteDomains(appCtx)) {
                    val d = asciiDomain(rawDomain)
                    if (d.isEmpty()) continue
                    if (host == d || host.endsWith(".$d") ||
                        domainInNormalized(normalized, d)
                    ) { blocked = true; break }
                }
                if (!blocked) blocked = SiteBlockService.isBlockedByBuiltInList(appCtx, host)
                // Fail closed: built-in list missing/truncated must not
                // silently pass every site on this path either.
                if (!blocked && !SiteBlockService.blocklistReady()) blocked = true
                if (blocked) {
                    handler.post {
                        try {
                            val shown = protecting() && onSiteBlocked(
                                host, pkg, allowAnyApp = allowAnyApp, reason = "url"
                            )
                            if (!shown && lastCheckedUrl == key) {
                                // Gated out (lock ended / app moved):
                                // un-poison the dedup so returning
                                // to this page re-checks (item 3).
                                lastCheckedUrl = ""
                            }
                        } catch (ex: Exception) {
                            Log.e(TAG, "site overlay post failed", ex)
                        }
                    }
                }
            } catch (ex: Exception) {
                Log.e(TAG, "url check failed", ex)
            } finally {
                urlCheckRunning = false
            }
        }, "siteblock-url-check")
        t.isDaemon = true
        t.start()
    }

    /** Bounded recheck of a URL check skipped by the throttle or by a
     *  check already running: at most 10 tries, one pending at a time
     *  (a newer URL replaces the older pending one). Dropped if the
     *  lock ended, URL detection turned off, or the user has moved to
     *  a different non-browser app meanwhile — covering that app for a
     *  page it is not showing would be wrong, and returning to the
     *  browser re-checks via its window event. */
    private fun scheduleUrlRecheck(
        pkg: String, rawText: String, key: String, attempt: Int,
        delayMs: Long, allowAnyApp: Boolean = false, cycle: Int = 0
    ) {
        // Bounded give-up extended on a static page (see
        // scheduleKwUrlRecheck): a still-visible package gets a
        // fresh cycle after a pause, at most 6 cycles.
        if (attempt >= 10) {
            if (cycle < 6 && protecting() && siteUrlOn &&
                (lastForegroundPkg == pkg || pkgStillVisible(pkg))
            ) {
                scheduleUrlRecheck(pkg, rawText, key, 0, 5000, allowAnyApp, cycle + 1)
            }
            return
        }
        val mapKey = key.take(1024)
        if (pendingUrl.containsKey(mapKey)) return
        capPending(pendingUrl)
        lateinit var runnable: Runnable
        runnable = Runnable {
            if (pendingUrl[mapKey] === runnable) pendingUrl.remove(mapKey)
            val fg = lastForegroundPkg
            if (protecting() && siteUrlOn &&
                (fg == null || fg == pkg || isBrowser(fg) || pkgStillVisible(pkg))
            ) {
                maybeCheckUrl(pkg, rawText, attempt + 1, allowAnyApp, cycle)
            }
        }
        pendingUrl[mapKey] = runnable
        handler.postDelayed(runnable, delayMs.coerceIn(100, 5000))
    }

    /**
     * Is this node a text field the keyword block may read? ANY editable
     * text field — the user asked for keywords to block wherever they are
     * typed on the phone, so there is no search-field restriction and no
     * app restriction. The guards that stay: never a password field, and
     * never the address bar (handled by the URL path). Shared by the
     * typing check and the window-change scans so all paths recognise
     * the same fields.
     */
    private fun isKeywordFieldNode(n: AccessibilityNodeInfo): Boolean {
        try {
            val cls = n.className?.toString() ?: ""
            if (!cls.contains("EditText")) return false
            if (n.isPassword) return false
            val vid = try { n.viewIdResourceName } catch (_: Exception) { null } ?: ""
            // Batch 2 (item 6): address bar in any package, by id
            // name - the URL path owns it, not the typed path.
            if (isAddressBarViewId(vid)) return false
            return true
        } catch (_: Exception) {
            return false
        }
    }

    /**
     * Keyword block on typing: text typed in ANY editable field, in ANY
     * app, is keyword-checked INSTANTLY on every keystroke — no
     * debounce, so the block fires the moment the typed text first
     * contains a keyword. Any editable field is read (see
     * [isKeywordFieldNode]) — password fields never are, and the address
     * bar is skipped (onBrowserTextChanged already handles it). The typed
     * text itself is never logged (held in memory only for a bounded
     * recheck while the keyword list loads); only the matched keyword
     * (the user's own word) is used, as the overlay title.
     */
    private fun onTypedTextChanged(e: AccessibilityEvent) {
        try {
            val src = e.source ?: return
            if (!isKeywordFieldNode(src)) return
            val text = e.text?.joinToString("") ?: return
            if (text.isBlank()) return
            // instant: check the typed text right now, on this keystroke —
            // no debounce, no throttle (the match itself is microseconds)
            maybeCheckTypedKeywords(e.packageName?.toString() ?: return, text)
        } catch (ex: Exception) {
            Log.e(TAG, "typed keyword check failed", ex)
        }
    }

    /**
     * Window-change typed-text scan for NON-browser apps: find editable
     * text fields in the foreground window and keyword-check their text.
     * This is what re-blocks a messaging app the user returns to —
     * returning fires no typing event, so a keyword still sitting in the
     * message box would otherwise never be seen again (it could even be
     * sent without another keystroke). Same field rules as the typing
     * check (see [isKeywordFieldNode]). Bounded: throttled to once per
     * 2 s (window state changes are infrequent), at most 600 nodes
     * walked, at most 3 fields checked. [force] bypasses the throttle
     * for the lock-start scan, which fires at most once per lock.
     */
    private fun scanForegroundTypedFields(
        pkg: String, force: Boolean = false, windowId: Int = -1
    ) {
        // Batch 2 (item 3): per-window 2 s throttle; a dropped
        // scan is rechecked, not lost on a static screen.
        if (guardThrottled("typed", pkg, windowId, 2000, force)) return
        try {
            // Build 200 (audit A2): every window of this package
            // (split-screen pane included); never our own package
            // (typing a keyword in Settings must not block).
            if (pkg == packageName) return
            for (root in windowRootsFor(pkg)) {
                try {
                    scanTypedFields(root, pkg)
                } finally {
                    try { root.recycle() } catch (_: Exception) { }
                }
            }
        } catch (ex: Exception) {
            Log.e(TAG, "foreground typed-field scan failed", ex)
        }
    }

    /**
     * Window-change typed-text scan: find editable text fields in the
     * given window and keyword-check their text. This is what re-blocks
     * a page or chat the user returns to — returning fires no typing
     * event, so the typing check never runs, and without this scan a
     * keyword still sitting in a text field would never be seen again.
     * Same field rules as the typing check (see [isKeywordFieldNode]):
     * any editable field, never password fields or the address bar.
     * Bounded like the URL fallback scan: at most 600 nodes walked, at
     * most 3 fields checked, nodes recycled as the walk goes.
     */
    private fun scanTypedFields(root: AccessibilityNodeInfo, pkg: String) {
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.add(root)
        var used = 0
        var checked = 0
        try {
            while (stack.isNotEmpty() && used < 600 && checked < 3) {
                val n = stack.removeFirst()
                used++
                try {
                    if (isKeywordFieldNode(n)) {
                        val text = n.text?.toString()?.trim() ?: ""
                        if (text.isNotEmpty()) {
                            checked++
                            maybeCheckTypedKeywords(pkg, text)
                        }
                    }
                    for (i in 0 until n.childCount) {
                        try { n.getChild(i)?.let { stack.add(it) } } catch (_: Exception) { }
                    }
                } catch (_: Exception) {
                } finally {
                    if (n !== root) {
                        try { n.recycle() } catch (_: Exception) { }
                    }
                }
            }
        } catch (ex: Exception) {
            Log.e(TAG, "typed field scan failed", ex)
        }
    }

    /** Typed text may contain a keyword: same shared overlay + logging
     * path as URL detection, titled with the keyword. The same text is
     * checked once while the block screen is up (typing the same text
     * again does not re-fire); the dedup resets when the screen hides, so
     * returning to the same text re-checks and re-blocks. */
    private fun maybeCheckTypedKeywords(pkg: String, rawText: String, attempt: Int = 0, cycle: Int = 0) {
        val text = rawText.trim()
        if (text.isEmpty()) return
        val key = "$pkg|${text.lowercase()}"
        if (key == lastCheckedTypedKw) return
        val kw = try {
            KeywordBlock.findMatch(applicationContext, text, Extra.siteKeywords(applicationContext))
        } catch (ex: Exception) {
            Log.e(TAG, "typed keyword match failed", ex)
            return
        }
        if (kw != null) {
            if (protecting() && onSiteBlocked(L.t("Keyword: $kw", "কিওয়ার্ড: $kw"), pkg, allowAnyApp = true, reason = "kw_typed", detail = kw)) {
                lastCheckedTypedKw = key
            }
            return
        }
        // Build 190: no match on the custom list alone proves nothing
        // while the built-in list is still loading. The dedup key used
        // to be set before this check, so the same text was never
        // re-checked once the list loaded. Now: preload, leave the
        // dedup unset, and schedule a bounded recheck of this text.
        if (!KeywordBlock.ready()) {
            KeywordBlock.preload(applicationContext)
            scheduleTypedKwRecheck(pkg, text, key, attempt, cycle)
            return
        }
        lastCheckedTypedKw = key
    }

    /** Bounded recheck of typed text checked while the keyword list
     *  was loading: at most 20 tries, 700 ms apart, one pending at a
     *  time (newer typed text replaces the older pending one). The
     *  text is held in memory only until the recheck runs or gives
     *  up, and is never logged. Dropped if the lock ended, keyword
     *  block turned off, or the user left the app — returning to it
     *  re-scans its text fields. */
    private fun scheduleTypedKwRecheck(
        pkg: String, text: String, key: String, attempt: Int, cycle: Int = 0
    ) {
        if (attempt >= 20) {
            if (cycle < 6 && protecting() && siteKwOn &&
                (lastForegroundPkg == pkg || pkgStillVisible(pkg))
            ) {
                scheduleTypedKwRecheck(pkg, text, key, 0, cycle + 1)
            }
            return
        }
        val mapKey = key.take(1024)
        if (pendingTypedKw.containsKey(mapKey)) return
        capPending(pendingTypedKw)
        val keptText = if (text.length > 10000) text.substring(0, 10000) else text
        lateinit var runnable: Runnable
        runnable = Runnable {
            if (pendingTypedKw[mapKey] === runnable) pendingTypedKw.remove(mapKey)
            val fg = lastForegroundPkg
            if (protecting() && siteKwOn &&
                (fg == null || fg == pkg || pkgStillVisible(pkg))
            ) {
                maybeCheckTypedKeywords(pkg, keptText, attempt + 1, cycle)
            }
        }
        pendingTypedKw[mapKey] = runnable
        handler.postDelayed(runnable, if (attempt == 0 && cycle > 0) 5000 else 700)
    }

    /**
     * Full visible-text keyword scan (ScreenGuard-style): walks the whole
     * foreground window and keyword-checks ALL visible text — posts,
     * captions, titles, messages — not just editable fields or the
     * address bar. A keyword showing on screen (not typed) is caught
     * here; typed text and URLs are already covered by the checks above.
     * Same matcher, same block screen, same logging as a typed keyword.
     * Bounded like the other scans: throttled to once per 2 s, at most
     * 600 nodes walked, at most 20,000 characters collected. Password
     * fields are never read, and the scan never runs while the block
     * screen is already up (its own title holds the keyword).
     */
    private fun scanVisibleTextForKeywords(
        pkg: String, attempt: Int = 0, forceThrottle: Boolean = false,
        cycle: Int = 0
    ) {
        // Build 190: do not consume the 2 s throttle while the block
        // screen is already up — the scan after it hides must not be
        // throttled away.
        // Verification edges (item 3): only the overlay top's OWN
        // package is skipped (its title holds the keyword); a
        // keyword feed in the other split pane under a guard /
        // another app's block is still scanned. A skipped scan
        // under a GUARD schedules a recheck for after the guard
        // pops instead of dying - and does not burn a loading-
        // recheck attempt while covered.
        if (isBlockOverlayAttached()) {
            val top = overlayStack.lastOrNull()
            if (top != null && top.pkg == pkg) {
                if (top.guard) {
                    scheduleGuardRecheck("visible", pkg, -1, 3200)
                }
                return
            }
            if (top != null && top.guard && overlayStack.any {
                    !it.guard && it.pkg == pkg
                }
            ) return // already persistent-blocked under the guard
        }
        // Batch 2 (item 3): per-package 2 s throttle; a dropped
        // scan is rechecked after the throttle, not lost when
        // the feed then sits static.
        if (guardThrottled("visible", pkg, -1, 2000,
                force = attempt > 0 || forceThrottle)) {
            return
        }
        try {
            if (pkg == packageName) return
            // Build 200 (audit A2): collect from every window of this
            // package — in split-screen the app may be the non-focused
            // pane, and the other pane's text must not be attributed
            // to this package (windowRootsFor filters by package).
            val roots = windowRootsFor(pkg)
            try {
                if (roots.isEmpty()) return
                val sb = StringBuilder()
                for (root in roots) collectVisibleText(root, sb)
                if (sb.isEmpty()) return
                val kw = try {
                    KeywordBlock.findMatch(applicationContext, sb.toString(), Extra.siteKeywords(applicationContext))
                } catch (ex: Exception) {
                    Log.e(TAG, "visible text keyword match failed", ex)
                    return
                }
                if (kw != null) {
                    if (protecting()) onSiteBlocked(L.t("Keyword: $kw", "কিওয়ার্ড: $kw"), pkg, allowAnyApp = true, reason = "kw_visible", detail = kw)
                    return
                }
                // Build 190: no match while the built-in list is still
                // loading proves nothing, and the throttle timestamp
                // set above would suppress the next scan too. Preload,
                // clear the throttle, and schedule a bounded recheck
                // of the visible text instead of dropping it.
                if (!KeywordBlock.ready()) {
                    KeywordBlock.preload(applicationContext)
                    // If a recheck cycle already gave up recently (the
                    // list is not loading at all), do not start another
                    // cycle on every content event: keep the throttle
                    // timestamp and wait for a later scan instead.
                    val gaveUpAt = visibleKwGiveUpAt[pkg] ?: 0L
                    if (attempt == 0 && cycle == 0 && gaveUpAt > 0 &&
                        SystemClock.uptimeMillis() - gaveUpAt < 30000
                    ) {
                        // Static page: one recheck at give-up
                        // expiry instead of waiting for an event
                        // that may never come.
                        if (pkgStillVisible(pkg)) {
                            scheduleVisibleKwRecheck(
                                pkg, 0, 1,
                                30000 - (SystemClock.uptimeMillis() - gaveUpAt)
                            )
                        }
                        return
                    }
                    guardScanAt.remove("visible|$pkg|-1")
                    scheduleVisibleKwRecheck(pkg, attempt, cycle)
                }
            } finally {
                for (root in roots) {
                    try { root.recycle() } catch (_: Exception) { }
                }
            }
        } catch (ex: Exception) {
            Log.e(TAG, "visible text keyword scan failed", ex)
        }
    }

    /** Bounded recheck of the visible-text keyword scan skipped while
     *  the keyword list was loading: at most 20 tries, 700 ms apart,
     *  one pending at a time. The recheck re-reads the then-current
     *  window (no screen text is stored) and drops if the lock ended
     *  or keyword block turned off. */
    private fun scheduleVisibleKwRecheck(
        pkg: String, attempt: Int, cycle: Int = 0, delayMs: Long = 700
    ) {
        if (attempt >= 20) {
            // Extend/reset on a static page (bounded cycles);
            // only a truly exhausted cycle stamps give-up.
            if (cycle < 6 && protecting() && siteKwOn &&
                (lastForegroundPkg == pkg || pkgStillVisible(pkg))
            ) {
                scheduleVisibleKwRecheck(pkg, 0, cycle + 1, 5000)
            } else {
                visibleKwGiveUpAt[pkg] = SystemClock.uptimeMillis()
                if (visibleKwGiveUpAt.size > 64) visibleKwGiveUpAt.clear()
            }
            return
        }
        if (pendingVisibleKw.containsKey(pkg)) return
        capPending(pendingVisibleKw)
        lateinit var runnable: Runnable
        runnable = Runnable {
            if (pendingVisibleKw[pkg] === runnable) pendingVisibleKw.remove(pkg)
            if (protecting() && siteKwOn) {
                scanVisibleTextForKeywords(pkg, attempt + 1, cycle = cycle)
            }
        }
        pendingVisibleKw[pkg] = runnable
        handler.postDelayed(runnable, delayMs.coerceIn(100, 30000))
    }

    private fun collectVisibleText(root: AccessibilityNodeInfo, sb: StringBuilder) {
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.add(root)
        var used = 0
        try {
            while (stack.isNotEmpty() && used < 600 && sb.length < 20000) {
                val n = stack.removeFirst()
                used++
                try {
                    if (!n.isPassword) {
                        n.text?.let { if (it.isNotEmpty()) sb.append(it).append(' ') }
                        n.contentDescription?.let { if (it.isNotEmpty()) sb.append(it).append(' ') }
                    }
                    for (i in 0 until n.childCount) {
                        try { n.getChild(i)?.let { stack.add(it) } } catch (_: Exception) { }
                    }
                } catch (_: Exception) {
                } finally {
                    if (n !== root) {
                        try { n.recycle() } catch (_: Exception) { }
                    }
                }
            }
        } catch (ex: Exception) {
            Log.e(TAG, "visible text collect failed", ex)
        }
    }

    /**
     * Pulls a host out of address-bar text ("https://www.example.com/x" or
     * just "example.com"). Returns null for search queries and anything
     * that is not a plain domain name.
     */
    private fun hostFromUrl(raw: String): String? {
        // Batch 2 (item 6): real authority parsing. The old parse
        // took everything before the first '/' as the host, so
        // "example.com@blocked.com" (userinfo) and
        // "blocked.com#fragment" produced a host with @/# in it,
        // failed validation, returned null, and the blocklist
        // check was skipped entirely.
        var s = raw.trim().lowercase()
            .replace("\t", "").replace("\r", "").replace("\n", "")
            .replace(Regex("^(https?):[/\\\\]+"), "\$1://")
            .replace(Regex("^[/\\\\]{2}"), "//")
        if (s.isEmpty() || s.contains(' ')) return null
        if (s.startsWith("http://")) s = s.substring(7)
        else if (s.startsWith("https://")) s = s.substring(8)
        else if (s.startsWith("//")) s = s.substring(2)
        // fragment first: everything after # is not authority,
        // including a spoofed "@host" inside the fragment
        s = s.substringBefore('#')
        // authority ends at the first path/query/backslash
        // (browsers treat backslash as a path delimiter)
        var authority = s
        for (i in s.indices) {
            val c = s[i]
            if (c == '/' || c == '?' || c == '\\') {
                authority = s.substring(0, i)
                break
            }
        }
        // Verification edges (item 6): an encoded %40 in the
        // authority is treated as the userinfo delimiter it
        // decodes to, fail-closed - "good.com%40blocked.com"
        // must not parse as an invalid host and skip the check.
        authority = authority.replace("%40", "@")
        // userinfo: the host is after the LAST @ in the authority
        var host = authority.substringAfterLast('@')
        if (host.startsWith("[")) {
            // IPv6 literal: return the inside for user-list match
            val close = host.indexOf(']')
            if (close <= 1) return null
            val inside = host.substring(1, close)
            val valid = inside.contains(':') && inside.all {
                it.isLetterOrDigit() || it == ':' || it == '.'
            }
            return if (valid) inside else null
        }
        host = host.substringBefore(':') // port
        // Percent-encoded host bytes decode as UTF-8 before
        // validation (an encoded unicode domain, not just ASCII).
        if (host.contains('%')) {
            val bytes = ArrayList<Byte>()
            var i = 0
            var ok = true
            while (i < host.length) {
                if (host[i] == '%' && i + 2 < host.length) {
                    val code = host.substring(i + 1, i + 3)
                        .toIntOrNull(16)
                    if (code != null) {
                        bytes.add(code.toByte())
                        i += 3
                        continue
                    }
                    ok = false
                    break
                }
                for (b in host[i].toString()
                    .toByteArray(Charsets.UTF_8)) bytes.add(b)
                i++
            }
            if (!ok) return null
            host = String(bytes.toByteArray(), Charsets.UTF_8)
                .lowercase()
            // A decoded delimiter inside the host part is not a
            // host: fail closed by re-splitting userinfo once.
            if (host.contains('@')) {
                host = host.substringAfterLast('@')
            }
        }
        if (host.startsWith("www.") && host.substring(4).contains('.')) {
            host = host.substring(4)
        }
        host = host.trimEnd('.')
        if (host == "localhost") return host
        // Integer/hex/octal IPv4 (2130706433, 0x7f000001,
        // 0x7f.0.0.1, 0177.0.0.1): browsers parse these as
        // 127.0.0.1, so canonicalise instead of returning null
        // and skipping the check. inet_aton rules: 1-4 numeric
        // parts, the last part fills the remaining bytes.
        run {
            val parts = host.split('.')
            fun numPart(part: String): Long? {
                if (part.isEmpty()) return null
                return try {
                    when {
                        part.startsWith("0x") ->
                            part.substring(2).toLongOrNull(16)
                        part.length > 1 && part.startsWith("0") &&
                            part.all { it.isDigit() } ->
                            part.toLongOrNull(8)
                        part.all { it.isDigit() } -> part.toLongOrNull()
                        else -> null
                    }
                } catch (_: Exception) { null }
            }
            val nums = parts.map { numPart(it) }
            if (parts.size in 1..4 && nums.all { it != null }) {
                val vals = nums.filterNotNull()
                val lastMax = when (vals.size) {
                    1 -> 0xFFFFFFFFL; 2 -> 0xFFFFFFL
                    3 -> 0xFFFFL; else -> 0xFFL
                }
                val headOk = vals.dropLast(1).all { it in 0..255 }
                if (!headOk || vals.last() !in 0..lastMax) return null
                val bytes = ArrayList<Long>()
                bytes.addAll(vals.dropLast(1))
                var last = vals.last()
                val tail = ArrayList<Long>()
                repeat(4 - bytes.size) {
                    tail.add(0, last and 0xFF)
                    last = last shr 8
                }
                bytes.addAll(tail)
                return bytes.joinToString(".")
            }
        }
        if (host.isEmpty() || host.length > 253 || !host.contains('.')) return null
        // Punycode both ways (item 6): a unicode host becomes its
        // xn-- ASCII form so it matches the built-in list and a
        // punycode user entry; an xn-- host stays ASCII here and
        // the user-list comparison converts its entries too.
        val asciiLabels = ArrayList<String>()
        for (part in host.split('.')) {
            if (part.isEmpty() || part.length > 63) return null
            if (!part.all { it.isLetterOrDigit() || it == '-' || it == '_' }) {
                return null
            }
            if (part.startsWith('-') || part.endsWith('-')) return null
            val ascii = try {
                IDN.toASCII(part, IDN.ALLOW_UNASSIGNED)
            } catch (_: Exception) {
                return null
            }
            if (ascii.isEmpty() || ascii.length > 63) return null
            asciiLabels.add(ascii.lowercase())
        }
        return asciiLabels.joinToString(".")
    }

    /** User-list domain in the same ASCII/punycode form as
     *  [hostFromUrl] output, so a unicode entry matches an xn--
     *  host and the reverse. */
    private fun asciiDomain(d: String): String {
        val clean = d.trim().lowercase().trimEnd('.')
            .removePrefix("www.")
        return try {
            clean.split('.').joinToString(".") {
                IDN.toASCII(it, IDN.ALLOW_UNASSIGNED).lowercase()
            }
        } catch (_: Exception) {
            clean
        }
    }

    /**
     * Reels block: the app stays usable, only the Reels / Shorts feed is closed.
     * A detection presses Back (out of the feed/player). Home is never used:
     * pressing Home while a Short plays sends YouTube into picture-in-picture,
     * where the video keeps playing in a small floating window. After a Back
     * there is a short cooldown: the close animation keeps the reel in the
     * tree for a moment, and Backing again would leave the app instead of
     * just the reel. Only the reel is closed — never the app itself.
     */
    private fun onReelsApp(
        e: AccessibilityEvent, rootOverride: AccessibilityNodeInfo? = null,
        force: Boolean = false
    ) {
        val now = SystemClock.uptimeMillis()
        val pkg = e.packageName?.toString() ?: ""
        val wid = guardWindowId(e, rootOverride)
        // window state changes always scan (a new screen may be the feed);
        // other events are throttled per window so scrolling does
        // not scan constantly - a dropped scan is rechecked
        // (batch 2, item 3), a static feed is not lost.
        if (e.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            if (guardThrottled("reels", pkg, wid, 400, force,
                    e.className?.toString() ?: "")) return
        } else {
            stampGuardScan("reels", pkg, wid)
        }
        val detected = looksLikeReels(e, rootOverride)
        // diagnostic: every 3s, record what the service actually sees on this
        // screen, so a missed block can be traced instead of guessed
        if (now - lastDebugScan >= 3000) {
            lastDebugScan = now
            debugScanReels(e.packageName?.toString() ?: "?", e, detected)
        }
        if (!detected) return
        if (now - lastAppBlockAction < 500) {
            scheduleGuardRecheck("reels", pkg, wid,
                500 - (now - lastAppBlockAction) + 20,
                e.className?.toString() ?: "")
            return
        }
        if (now - lastReelsBack < 1500) {
            // close-animation cooldown: recheck once it expires,
            // a feed that stayed open is closed then
            scheduleGuardRecheck("reels", pkg, wid,
                1500 - (now - lastReelsBack) + 20,
                e.className?.toString() ?: "")
            return
        }
        lastAppBlockAction = now
        lastReelsBack = now
        Extra.logAttempt(this, "reels", e.packageName?.toString() ?: "")
        // Batch 1 (item 13): reels in the non-focused pane/PiP -
        // Back would hit the focused app, so Home/dismiss instead.
        pressBackForPkg(e.packageName?.toString())
    }

    /**
     * Diagnostic: records what the service actually sees on a reels app's
     * screen — which signals are present (marker text, counts, action labels,
     * viewer view IDs) and how many nodes were scanned. Written to
     * [debugLog], shown in the Protection screen's Diagnostic card. The log
     * is capped so it never grows without bound.
     */
    private fun debugScanReels(pkg: String, e: AccessibilityEvent, detected: Boolean) {
        val lines = mutableListOf<String>()
        val time = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        lines.add("[$time] $pkg detected=$detected event=${e.eventType} cls=${e.className}")
        val countRe = Regex("^[0-9,]+(\\.[0-9]+)?[km]?$")
        val roots = mutableListOf<AccessibilityNodeInfo>()
        try {
            val wins = windows ?: emptyList()
            for (w in wins) {
                try { w.root?.let { roots.add(it) } } catch (_: Exception) { }
            }
            lines.add("  windows=${roots.size}")
            var total = 0
            val markers = mutableListOf<String>()
            val counts = mutableListOf<String>()
            val actions = mutableListOf<String>()
            val viewIds = mutableListOf<String>()
            for (root in roots.asReversed()) {
                val stack = ArrayDeque<AccessibilityNodeInfo>()
                stack.add(root)
                var used = 0
                while (stack.isNotEmpty() && used < 800) {
                    val n = stack.removeFirst()
                    used++
                    total++
                    try {
                        val lt = (n.text?.toString() ?: "").lowercase()
                        val lc = (n.contentDescription?.toString() ?: "").lowercase()
                        val cls = n.className?.toString() ?: ""
                        if (reelsMarkersLower.any { lt.contains(it) || lc.contains(it) }) {
                            if (markers.size < 5) {
                                val r = Rect()
                                n.getBoundsInScreen(r)
                                // build 215 (audit C): never store screen text -
                                // only its length/kind, so the log is safe to share
                                markers.add("marker cls=$cls tLen=${lt.length} cdLen=${lc.length} sel=${n.isSelected} chk=${n.isChecked} b=(${r.left},${r.top}-${r.right},${r.bottom})")
                            }
                        }
                        if (countRe.matches(lt)) {
                            if (counts.size < 8) {
                                val r = Rect()
                                n.getBoundsInScreen(r)
                                counts.add("count len=${lt.length} b=(${r.left},${r.top}-${r.right},${r.bottom})")
                            }
                        }
                        val label = lt.trim().ifEmpty { lc.trim() }
                        if (label.startsWith("like") || label.startsWith("comment") || label.startsWith("share")) {
                            if (actions.size < 8) {
                                val r = Rect()
                                n.getBoundsInScreen(r)
                                val kind = when {
                                    label.startsWith("like") -> "like"
                                    label.startsWith("comment") -> "comment"
                                    else -> "share"
                                }
                                actions.add("action kind=$kind len=${label.length} b=(${r.left},${r.top}-${r.right},${r.bottom})")
                            }
                        }
                        val vid = n.viewIdResourceName ?: ""
                        if (vid.isNotEmpty() && (vid.contains("viewer") || vid.contains("player")) && reelsMarkersLower.any { vid.contains(it) }) {
                            if (viewIds.size < 5) viewIds.add("viewId len=${vid.length}")
                        }
                        for (i in 0 until n.childCount) {
                            try { n.getChild(i)?.let { stack.add(it) } } catch (_: Exception) { }
                        }
                    } catch (_: Exception) {
                    } finally {
                        if (n !== root) {
                            try { n.recycle() } catch (_: Exception) { }
                        }
                    }
                }
                while (stack.isNotEmpty()) {
                    val x = stack.removeFirst()
                    if (x !== root) {
                        try { x.recycle() } catch (_: Exception) { }
                    }
                }
            }
            lines.add("  nodes=$total markers=${markers.size} counts=${counts.size} actions=${actions.size} viewIds=${viewIds.size}")
            markers.forEach { lines.add("  $it") }
            counts.forEach { lines.add("  $it") }
            actions.forEach { lines.add("  $it") }
            viewIds.forEach { lines.add("  $it") }
            // plain-language summary (2 lines per scan) for the Diagnostic card
            val label = try {
                val ai = packageManager.getApplicationInfo(pkg, 0)
                packageManager.getApplicationLabel(ai).toString()
            } catch (_: Exception) {
                pkg
            }
            val status = if (detected) L.t("Reels detected ✓", "রিলস ধরা পড়েছে ✓") else L.t("Reels not detected ✗", "রিলস ধরা পড়েনি ✗")
            debugSummary.add("[${time.take(5)}] $label — $status")
            debugSummary.add(
                "  " + L.t("Reels text", "Reels লেখা") + ": ${markers.size} • " +
                    L.t("counts", "সংখ্যা") + ": ${counts.size} • " +
                    L.t("buttons", "বোতাম") + ": ${actions.size} • " +
                    L.t("viewer", "ভিউয়ার") + ": " + if (viewIds.isNotEmpty()) L.t("yes", "আছে") else L.t("no", "নেই")
            )
            while (debugSummary.size > 30) debugSummary.removeAt(0)
        } catch (ex: Exception) {
            lines.add("  debug error: ${ex.message}")
        } finally {
            for (r in roots) {
                try { r.recycle() } catch (_: Exception) { }
            }
        }
        debugLog.addAll(lines)
        while (debugLog.size > 60) debugLog.removeAt(0)
    }

    /**
     * Search block: the app stays usable and search opens normally (the
     * keyboard appears), but as soon as the user starts typing, the query
     * is cleared and Back closes search — the user lands back in the app,
     * never Home, and the next search starts empty. Searching inside a
     * chat or channel (Telegram, WhatsApp…) is NOT blocked: it shows a
     * "1 of 5" match counter, and only the main search bar is blocked.
     */
    private fun onMsgSearchApp(
        e: AccessibilityEvent, rootOverride: AccessibilityNodeInfo? = null,
        force: Boolean = false
    ) {
        val now = SystemClock.uptimeMillis()
        val pkg = e.packageName?.toString() ?: ""
        val wid = guardWindowId(e, rootOverride)
        if (e.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            if (guardThrottled("msg", pkg, wid, 400, force,
                    e.className?.toString() ?: "")) return
        } else {
            stampGuardScan("msg", pkg, wid)
        }
        if (!looksLikeSearch(e, rootOverride)) return
        // the keyboard must appear first: only act once the user types
        if (!focusedSearchFieldHasText(e, rootOverride)) return
        // in-chat / in-channel search shows a "1 of 5" match counter — allowed
        if (isInChatSearch(e, rootOverride)) return
        if (now - lastMsgAction < 500) {
            scheduleGuardRecheck("msg", pkg, wid,
                500 - (now - lastMsgAction) + 20,
                e.className?.toString() ?: "")
            return
        }
        lastMsgAction = now
        clearFocusedSearchField(e, rootOverride) // erase the query so the next search starts empty
        Extra.logAttempt(this, "msgsearch", e.packageName?.toString() ?: "")
        pressBackForPkg(e.packageName?.toString())
    }

    /** Build 222 (A2): roots of every window belonging to the event's
     * package - the event window first, then the app's other panes /
     * dialogs. rootInActiveWindow alone is the OTHER pane in split
     * screen, so the in-chat exclusion and the focused-field check
     * missed (or read the wrong app) there. Windows of other packages
     * are never included, so another pane's chat cannot veto this
     * pane's search block. Caller recycles every root. */
    private fun eventPackageRoots(e: AccessibilityEvent): List<AccessibilityNodeInfo> {
        val pkg = e.packageName?.toString()
        val roots = ArrayList<AccessibilityNodeInfo>()
        val seenIds = HashSet<Int>()
        eventWindowRoot(e)?.let {
            roots.add(it)
            val wid = rootWindowId(it)
            if (wid >= 0) seenIds.add(wid)
        }
        try {
            for (w in windows ?: emptyList()) {
                val wr = try { w.root } catch (_: Exception) { null }
                try {
                    // Batch 1: dedup - the event window is also in
                    // the windows list, scanning it twice wasted
                    // the budget and double-counted signals.
                    if (wr != null && pkg != null &&
                        wr.packageName?.toString() == pkg &&
                        (rootWindowId(wr) < 0 || seenIds.add(rootWindowId(wr)))
                    ) roots.add(wr) else wr?.recycle()
                } catch (_: Exception) {
                    try { wr?.recycle() } catch (_: Exception) { }
                } finally {
                    try { w.recycle() } catch (_: Exception) { }
                }
            }
        } catch (_: Exception) { }
        return roots
    }

    /** Roots for a check that may already hold the exact window
     *  root (rescan): that root alone, never the other pane.
     *  Second value: true when the caller owns/recycles them. */
    private fun rootsForCheck(
        e: AccessibilityEvent, rootOverride: AccessibilityNodeInfo?
    ): Pair<List<AccessibilityNodeInfo>, Boolean> {
        return if (rootOverride != null) {
            Pair(listOf(rootOverride), false)
        } else {
            Pair(eventPackageRoots(e), true)
        }
    }

    private fun recycleRoots(roots: List<AccessibilityNodeInfo>) {
        for (r in roots) {
            try { r.recycle() } catch (_: Exception) { }
        }
    }

    /** Runs [block] with the focused search field (if any) in any of the
     * event package's windows; nodes are recycled after. */
    private fun withFocusedSearchField(
        e: AccessibilityEvent,
        rootOverride: AccessibilityNodeInfo? = null,
        block: (AccessibilityNodeInfo) -> Unit
    ) {
        val (roots, owned) = rootsForCheck(e, rootOverride)
        try {
            for (root in roots) {
                val focused = try {
                    root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                } catch (_: Exception) { null } ?: continue
                try {
                    val isEdit = (focused.className?.toString() ?: "").contains("EditText")
                    val hint = focused.hintText?.toString() ?: ""
                    if (isEdit && hint.lowercase().contains("search")) {
                        block(focused)
                        return
                    }
                } finally {
                    try { focused.recycle() } catch (_: Exception) { }
                }
            }
        } catch (ex: Exception) {
            Log.e(TAG, "focused search field failed", ex)
        } finally {
            if (owned) recycleRoots(roots)
        }
    }

    /** True if the focused search field already has typed text in it. */
    private fun focusedSearchFieldHasText(
        e: AccessibilityEvent, rootOverride: AccessibilityNodeInfo? = null
    ): Boolean {
        var hasText = false
        withFocusedSearchField(e, rootOverride) { hasText = !it.text.isNullOrEmpty() }
        return hasText
    }

    /** Clears the focused search field (if any) via ACTION_SET_TEXT with "". */
    private fun clearFocusedSearchField(
        e: AccessibilityEvent, rootOverride: AccessibilityNodeInfo? = null
    ) {
        withFocusedSearchField(e, rootOverride) {
            val args = Bundle()
            args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "")
            it.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        }
    }

    /** True if the current search is inside a chat/channel: it shows a
     * "1 of 5" match counter. Build 222 (A2): checked in every window
     * of the event's package, so the exclusion holds in either split
     * pane and when the counter sits in a separate dialog window. */
    private fun isInChatSearch(
        e: AccessibilityEvent, rootOverride: AccessibilityNodeInfo? = null
    ): Boolean {
        val (roots, owned) = rootsForCheck(e, rootOverride)
        try {
            val re = Regex("^\\d+ of \\d+$")
            for (root in roots) {
                val nodes = try {
                    root.findAccessibilityNodeInfosByText(" of ")
                } catch (_: Exception) { continue }
                try {
                    for (n in nodes) {
                        val t = n.text?.toString()?.trim() ?: ""
                        if (re.matches(t)) return true
                    }
                } finally {
                    for (n in nodes) {
                        try { n.recycle() } catch (_: Exception) { }
                    }
                }
            }
            return false
        } catch (ex: Exception) {
            return false
        } finally {
            if (owned) recycleRoots(roots)
        }
    }

    /**
     * Is a search screen open right now? Two precise signals only:
     * 1) a new window whose class contains "search" (a dedicated search screen),
     * 2) the focused input is a search field (its hint contains "search").
     * The chat list's own search bar is never focused, and a message input's
     * hint is "Message", so neither false-positives. No plain text check:
     * "Search" text sits on the chat list too.
     */
    private fun looksLikeSearch(
        e: AccessibilityEvent, rootOverride: AccessibilityNodeInfo? = null
    ): Boolean {
        if (e.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val cls = (e.className?.toString() ?: "").lowercase()
            if (cls.contains("search")) return true
        }
        // Build 222 (A2): focused field in any window of this package.
        var found = false
        withFocusedSearchField(e, rootOverride) { found = true }
        return found
    }

    /**
     * A chat/messages screen (a "Messages" or "Chats" header at the top) is
     * never a Reels feed. This guards the Reels block against false-positives
     * inside messaging tabs (e.g. Facebook Lite's Messages tab with its notes
     * row), where a Back press would kick the user out of their chats.
     */
    private fun isChatScreen(
        e: AccessibilityEvent, rootOverride: AccessibilityNodeInfo? = null
    ): Boolean {
        // Build 222 (A2): the event package's windows, not only the
        // active window - a chat pane beside another app still counts,
        // and the other app's pane cannot fake the exclusion.
        val (roots, owned) = rootsForCheck(e, rootOverride)
        try {
            val screenH = resources.displayMetrics.heightPixels
            for (root in roots) {
                for (marker in listOf("Messages", "Chats")) {
                    val nodes = try {
                        root.findAccessibilityNodeInfosByText(marker)
                    } catch (_: Exception) { continue }
                    try {
                        for (n in nodes) {
                            val t = n.text?.toString()?.trim() ?: ""
                            if (t.equals(marker, ignoreCase = true)) {
                                val r = Rect()
                                try { n.getBoundsInScreen(r) } catch (_: Exception) { }
                                if (r.top >= 0 && r.top < screenH * 0.20) return true
                            }
                        }
                    } finally {
                        for (n in nodes) {
                            try { n.recycle() } catch (_: Exception) { }
                        }
                    }
                }
            }
            return false
        } catch (ex: Exception) {
            return false
        } finally {
            if (owned) recycleRoots(roots)
        }
    }

    /**
     * Signals, cheapest first:
     * 1) the window class on a window-state change (reel / shorts / story
     *    viewer) — on a content change the class is the changed node's class,
     *    and a story cell in the feed would false-positive,
     * 2) the app's navigation: a Reels / Shorts / Status tab that is selected
     *    or checked (bottom-nav items are Checkable, so isChecked is the state
     *    that actually changes — checking only isSelected missed them),
     * 3) a bounded tree scan: icon-only tabs (label in contentDescription),
     *    the story/status reply field, the YouTube Shorts "Remix" button, and
     *    the viewer's action/count rail at the right edge (no header check:
     *    the feed's Reels carousel has the same header).
     * A plain text search would false-positive (the "Reels" tab label is in
     * the tree even on the home feed, and the feed's Reels carousel carries
     * the same text), so selection/checked state — or a viewer-only
     * fingerprint — is what counts. Chat/messages screens are excluded up
     * front: they are never a Reels feed.
     */
    private fun looksLikeReels(
        e: AccessibilityEvent, rootOverride: AccessibilityNodeInfo? = null
    ): Boolean {
        if (isChatScreen(e, rootOverride)) return false
        val pkg = e.packageName?.toString() ?: ""
        val cls = (e.className?.toString() ?: "").lowercase()
        // a messaging screen is never a Reels feed (the event's own class —
        // a message/chat/conversation screen must not be Backed out of)
        if (cls.contains("message") || cls.contains("chat") || cls.contains("conversation")) return false
        // the window class only identifies a screen on a window-state change:
        // on a content change it is the changed node's class (a story cell
        // in the feed would false-positive and Back the user out of the app)
        if (e.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            // Build 205 (audit B): bare "story" also matches story
            // creation/camera screens — only viewer classes count.
            if (cls.contains("reel") || cls.contains("shorts") || cls.contains("clips") ||
                cls.contains("spotlight") || cls.contains("storyviewer") ||
                cls.contains("story_viewer") || cls.contains("viewstory")
            ) return true
            if ((pkg == "com.whatsapp" || pkg == "com.whatsapp.w4b") && cls.contains("status")) return true
        }
        if (reelsTabSelected(e, rootOverride)) return true
        return reelsUiScan(pkg)
    }

    /** A marker tab is selected or checked (node, parent or grandparent).
     *  Build 200 (audit A2): the event's own window, not the active
     *  one — split-screen reels live in the non-focused pane. */
    private fun reelsTabSelected(
        e: AccessibilityEvent, rootOverride: AccessibilityNodeInfo? = null
    ): Boolean {
        var root: AccessibilityNodeInfo? = null
        return try {
            root = rootOverride ?: eventWindowRoot(e) ?: return false
            for (marker in reelsTabMarkers) {
                val nodes = root.findAccessibilityNodeInfosByText(marker)
                for (n in nodes) {
                    // the label itself may not carry the state — its tab container does
                    var found = n.isSelected || n.isChecked
                    var p1: AccessibilityNodeInfo? = null
                    var p2: AccessibilityNodeInfo? = null
                    if (!found) {
                        p1 = n.parent
                        found = p1?.let { it.isSelected || it.isChecked } == true
                    }
                    if (!found && p1 != null) {
                        p2 = p1.parent
                        found = p2?.let { it.isSelected || it.isChecked } == true
                    }
                    try { p2?.recycle() } catch (_: Exception) { }
                    try { p1?.recycle() } catch (_: Exception) { }
                    try { n.recycle() } catch (_: Exception) { }
                    if (found) return true
                }
            }
            false
        } catch (ex: Exception) {
            false
        } finally {
            if (rootOverride == null) {
                try { root?.recycle() } catch (_: Exception) { }
            }
        }
    }

    /**
     * Thorough tree scan (bounded: 500 nodes over all of the app's windows),
     * run only when the cheap signals miss. Catches what the text search cannot:
     * - icon-only tabs whose label is a contentDescription,
     * - the story/status viewer: its reply field's hint starts with "Reply"
     *   (Instagram / Facebook / WhatsApp / Telegram story viewers), or the
     *   "You can't reply to this story" notice at the bottom of the screen
     *   (Telegram stories with replies off have no reply field at all),
     * - the YouTube Shorts player: the "Remix" button exists only there
     *   (the bottom nav is hidden in the player, so the tab check can't see it),
     * - (no header check: the feed's Reels carousel carries the same "Reels"
     *   header at the top when scrolled, and blocking on it would Back the
     *   user out of the feed — the rail is the viewer-only fingerprint),
     * - viewer/player view IDs containing reel / short / story,
     * - the viewer's action rail: Like / Comment / Share stacked vertically
     *   on the right edge (the feed shows them in a horizontal row instead),
     * - the viewer's count rail: bare count numbers (14K, 562, 58) stacked
     *   at the right edge below the icons (their text is what FB Lite exposes).
     * All of the app's windows are scanned (topmost first, each with its own
     * budget): story viewers can live in their own window, not the active one.
     */
    private fun reelsUiScan(pkg: String): Boolean {
        val screenH = resources.displayMetrics.heightPixels
        val screenW = resources.displayMetrics.widthPixels
        val roots = ArrayList<AccessibilityNodeInfo>()
        try {
            try {
                for (w in windows) {
                    try {
                        val r = w.root ?: continue
                        if (r.packageName?.toString() == pkg) roots.add(r)
                        else try { r.recycle() } catch (_: Exception) { }
                    } catch (_: Exception) { }
                }
            } catch (_: Exception) { }
            if (roots.isEmpty()) {
                try {
                    rootInActiveWindow?.let { roots.add(it) }
                } catch (_: Exception) { }
            }
            // topmost window first: the viewer may sit in its own window above
            // the feed, and each window gets its own budget so a big feed tree
            // can no longer starve the viewer window
            for (r in roots.asReversed()) {
                val used = intArrayOf(0)
                if (scanReelsTree(r, pkg, screenH, screenW, 500, used)) return true
            }
            return false
        } finally {
            for (r in roots) {
                try { r.recycle() } catch (_: Exception) { }
            }
        }
    }

    /** Bounded DFS of one window's tree. Does not recycle [root]. */
    private fun scanReelsTree(
        root: AccessibilityNodeInfo, pkg: String, screenH: Int, screenW: Int, budget: Int, used: IntArray
    ): Boolean {
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.add(root)
        // right-edge action rail: kinds + y positions of Like / Comment / Share buttons
        val railKinds = HashSet<String>()
        val railTops = ArrayList<Int>()
        // viewer count rail: y positions of bare count numbers at the right edge
        val railCounts = ArrayList<Int>()
        // a bare count: 562, 58, 14K, 1.2M (lowercase text, so [km] not [KM])
        val countRe = Regex("^[0-9,]+(\\.[0-9]+)?[km]?$")
        try {
            while (stack.isNotEmpty() && used[0] < budget) {
                val n = stack.removeFirst()
                used[0]++
                try {
                    val text = n.text?.toString() ?: ""
                    val cd = n.contentDescription?.toString() ?: ""
                    val lt = text.lowercase()
                    val lc = cd.lowercase()
                    // viewer action rail: Like / Comment / Share stacked vertically
                    // on the right edge. At least two DIFFERENT kinds must be there:
                    // a feed post has only its Share button at the right edge, and
                    // two posts on screen would otherwise false-positive.
                    val label = lt.trim().ifEmpty { lc.trim() }
                    val kind = when {
                        label.startsWith("like") -> "like"
                        label.startsWith("comment") -> "comment"
                        label.startsWith("share") -> "share"
                        else -> null
                    }
                    if (kind != null) {
                        val r = Rect()
                        n.getBoundsInScreen(r)
                        // centerX, not left: the icon may sit in a wider touch target
                        if (r.centerX() > screenW * 0.80 && r.top >= 0) {
                            railKinds.add(kind)
                            railTops.add(r.top)
                            val top = railTops.maxOrNull() ?: 0
                            val bottom = railTops.minOrNull() ?: 0
                            if (railKinds.size >= 2 && railTops.size >= 2 && top - bottom > screenH * 0.10) return true
                        }
                    }
                    // viewer / player view IDs (e.g. reels_viewer, story_viewer)
                    val vid = n.viewIdResourceName?.lowercase() ?: ""
                    if ((vid.contains("viewer") || vid.contains("player")) &&
                        (vid.contains("reel") || vid.contains("short") || vid.contains("story"))
                    ) return true
                    // YouTube Shorts player: Remix exists only in the Shorts player
                    // Build 205: exact "Remix" button label only — the
                    // word inside a description/title is not the player.
                    if (pkg == "com.google.android.youtube" &&
                        (lt.trim() == "remix" || lc.trim() == "remix")
                    ) return true
                    // Story / Status viewer: the reply field's hint starts with "Reply"
                    val clsN = n.className?.toString() ?: ""
                    if (clsN.contains("EditText")) {
                        val hint = n.hintText?.toString() ?: ""
                        if (hint.lowercase().startsWith("reply")) return true
                    }
                    // Viewer count rail: the Like / Comment / Share icons carry no
                    // text in FB Lite, but their counts do (14K, 562, 58) — short
                    // bare numbers stacked vertically at the right edge, just below
                    // each icon. The feed has no bare numbers at the right edge (its
                    // "10 comments" text is not a bare number), and the top-bar
                    // notification badge is excluded by the y > 15% rule.
                    if (countRe.matches(lt)) {
                        val r = Rect()
                        n.getBoundsInScreen(r)
                        // right edge, not left: the count TextView may be wide with
                        // right-aligned text (its left edge would be far from the rail)
                        if (r.right > screenW * 0.80 && r.top > screenH * 0.15 && r.top >= 0) {
                            railCounts.add(r.top)
                            val top = railCounts.maxOrNull() ?: 0
                            val bottom = railCounts.minOrNull() ?: 0
                            if (railCounts.size >= 2 && top - bottom > screenH * 0.10) return true
                        }
                    }
                    // Story viewer with replies off: "You can't reply to this story"
                    // sits at the bottom of the screen (Telegram)
                    if (lt.contains("this story")) {
                        val r = Rect()
                        n.getBoundsInScreen(r)
                        if (r.top > screenH * 0.75) return true
                    }
                    if (reelsMarkersLower.any { lt.contains(it) || lc.contains(it) }) {
                        // marker tab, selected or checked (itself or an ancestor)
                        if (n.isSelected || n.isChecked) return true
                        var p1: AccessibilityNodeInfo? = null
                        var p2: AccessibilityNodeInfo? = null
                        var found = false
                        try {
                            p1 = n.parent
                            found = p1?.let { it.isSelected || it.isChecked } == true
                            if (!found && p1 != null) {
                                p2 = p1.parent
                                found = p2?.let { it.isSelected || it.isChecked } == true
                            }
                        } catch (_: Exception) {
                        }
                        try { p2?.recycle() } catch (_: Exception) { }
                        try { p1?.recycle() } catch (_: Exception) { }
                        if (found) return true
                        // NOTE: no header check here on purpose — the feed's Reels
                        // carousel has the same "Reels" header at the top when
                        // scrolled, and blocking on it would Back the user out of
                        // the feed. The viewer is caught by its rail instead.
                    }
                    for (i in 0 until n.childCount) {
                        try {
                            n.getChild(i)?.let { stack.add(it) }
                        } catch (_: Exception) {
                        }
                    }
                } finally {
                    if (n !== root) {
                        try { n.recycle() } catch (_: Exception) { }
                    }
                }
            }
            return false
        } catch (ex: Exception) {
            return false
        } finally {
            while (stack.isNotEmpty()) {
                val x = stack.removeFirst()
                if (x !== root) {
                    try { x.recycle() } catch (_: Exception) { }
                }
            }
        }
    }

    private fun looksLikePowerMenu(e: AccessibilityEvent): Boolean {
        if (e.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val cls = (e.className?.toString() ?: "").lowercase()
            if (cls.contains("globalaction") || cls.contains("powermenu") || cls.contains("poweroff") || cls.contains("shutdown")) {
                return true
            }
        }
        val sb = StringBuilder()
        for (t in e.text) sb.append(t).append(' ')
        val cd = e.contentDescription
        if (cd != null) sb.append(cd)
        if (sb.isEmpty()) return false
        val s = sb.toString().lowercase()
        for (t in triggersLower) {
            if (s.contains(t)) return true
        }
        return false
    }

    /** The power menu always has the "power off" slider (English or Bengali).
     * Build 115: "রিস্টার্ট" removed — it appears in ordinary UI text
     * (this app's own Settings note), so it false-fired the power block. */
    private fun hasPowerMenu(n: AccessibilityNodeInfo?): Boolean {
        if (n == null) return false
        // build 205: recycle the found nodes (this runs on many events)
        for (word in listOf("to power off", "পাওয়ার বন্ধ")) {
            val nodes = try { n.findAccessibilityNodeInfosByText(word) } catch (_: Exception) { emptyList<AccessibilityNodeInfo>() }
            val hit = nodes.isNotEmpty()
            for (x in nodes) { try { x.recycle() } catch (_: Exception) { } }
            if (hit) return true
        }
        return false
    }

    /** System windows first (where the power menu lives); other windows only when [all] is true. */
    private fun scanWindows(all: Boolean): Boolean {
        return try {
            val list = windows
            var found = false
            for (w in list) {
                if (w.type == AccessibilityWindowInfo.TYPE_SYSTEM && hasPowerMenu(w.root)) {
                    found = true
                    break
                }
            }
            if (!found && all) {
                for (w in list) {
                    if (w.type != AccessibilityWindowInfo.TYPE_SYSTEM && hasPowerMenu(w.root)) {
                        found = true
                        break
                    }
                }
            }
            found
        } catch (ex: Exception) {
            false
        }
    }

    // Build 205 (audit B): name rules only for SYSTEM apps — an ordinary
    // app with "settings" in its package name is not the system Settings.
    private val guardedCache = HashMap<String, Boolean>()
    private fun isGuarded(p: String): Boolean {
        guardedCache[p]?.let { return it }
        val nameHit = p.contains("settings") || p.contains("packageinstaller") ||
            p.contains(".installer") ||
            p.contains("securitycenter") || p.contains("permissioncontroller")
        val r = nameHit && isSystemApp(p)
        if (guardedCache.size > 200) guardedCache.clear()
        guardedCache[p] = r
        return r
    }

    // ---------- blocking ----------

    private fun block() {
        Extra.logAttempt(this, "power", lastForegroundPkg ?: "")
        showOverlay() // shield first: from this moment the slider cannot be touched
        val now = SystemClock.uptimeMillis()
        if (now - lastAction >= 100) {
            lastAction = now
            performGlobalAction(GLOBAL_ACTION_BACK)
            handler.removeCallbacks(backAgain)
            handler.removeCallbacks(backAgain2)
            handler.postDelayed(backAgain, 60)
            handler.postDelayed(backAgain2, 150)
            // no HOME: the app the user is in must stay open
        }
    }

    private fun ensureOverlay(): View {
        val existing = overlay
        if (existing != null) return existing
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.gravity = Gravity.CENTER
        root.setBackgroundColor(Color.argb(245, 8, 16, 12))
        root.isClickable = true
        root.addView(IconView(this, Ic.SHIELD, C.primary), lp(dp(84), dp(84)))
        val title = tv(L.t("PowerLock 2 is active", "PowerLock 2 সক্রিয়"), 24f, C.text, 1)
        title.gravity = Gravity.CENTER
        root.addView(title, lp(WRAP, WRAP, t = dp(16)))
        val sub = tv("", 15f, C.muted)
        sub.gravity = Gravity.CENTER
        root.addView(sub, lp(WRAP, WRAP, t = dp(8)))
        val msg = tv("", 16f, C.mint, 1)
        msg.gravity = Gravity.CENTER
        msg.setPadding(dp(32), 0, dp(32), 0)
        root.addView(msg, lp(WRAP, WRAP, t = dp(16)))
        overlay = root
        overlaySub = sub
        overlayMsg = msg
        return root
    }

    private fun showOverlay() {
        shieldGen++ // build 226: supersede earlier shield timers
        shieldHideScheduledGen = shieldGen
        handler.removeCallbacks(hideTask)
        handler.postDelayed(hideTask, 1400)
        if (isShieldAttached()) {
            // Refresh the custom message even while attached.
            blockMsg = Extra.blockMessage(this)
            overlayMsg?.text = blockMsg
            overlayMsg?.visibility = if (blockMsg.isBlank()) View.GONE else View.VISIBLE
            return // never more than one shield
        }
        try {
            val v = ensureOverlay()
            val sessionOn = active && sessionTimeLeft()
            blockMsg = Extra.blockMessage(this)
            overlayMsg?.text = blockMsg
            overlayMsg?.visibility = if (blockMsg.isBlank()) View.GONE else View.VISIBLE
            overlaySub?.text = if (locProtecting && !sessionOn) {
                L.t("Location lock is active", "লোকেশন লক সক্রিয়")
            } else {
                val at = fmtClock(endAt)
                L.t("Power menu is blocked until $at", "$at পর্যন্ত পাওয়ার মেনু ব্লক করা আছে")
            }
            val wm = getSystemService(WINDOW_SERVICE) as WindowManager
            if (v.parent != null) {
                try { wm.removeViewImmediate(v) } catch (_: Exception) { }
            }
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                        WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED,
                PixelFormat.TRANSLUCENT
            )
            wm.addView(v, params)
            overlayAttached = true
        } catch (ex: Exception) {
            Log.e(TAG, "showOverlay failed", ex)
            overlayAttached = false
        }
    }

    private fun hideOverlay() {
        shieldGen++ // build 226: stale shield timers/callbacks die here
        handler.removeCallbacks(hideTask)
        val v = overlay
        if (v == null || !isShieldAttached()) {
            // nothing is really up: clear the flag without touching WindowManager
            overlayAttached = false
            return
        }
        try {
            v.animate().cancel()
            v.alpha = 1f
            val wm = getSystemService(WINDOW_SERVICE) as WindowManager
            wm.removeViewImmediate(v)
            // only now is the shield really gone
            overlayAttached = false
        } catch (ex: Exception) {
            Log.e(TAG, "hideOverlay failed", ex)
            // removal failed: the view may still be up — isShieldAttached()
            // reconciles the flag with the view on the next check
        }
    }

    /** Verification edges (item 3): every pending recheck,
     *  throttle stamp and dedup key is cleared on cleanup - the
     *  handler callbacks were removed but the pending MAP kept
     *  its entries, so a re-bound service deduped every future
     *  recheck away forever. Caches that can go stale across a
     *  rebind (launcher/label/system-app) are dropped too. */
    private fun clearPendingState() {
        guardScanAt.clear()
        guardRecheckPending.clear()
        guardRecheckCls.clear()
        guardRecheckAt.clear()
        pendingTypedKw.clear()
        pendingVisibleKw.clear()
        visibleKwGiveUpAt.clear()
        pendingKwUrl.clear()
        pendingUrl.clear()
        sessionStaleSuppressed.clear()
        sessionStaleSuppressedAt.clear()
        sessionFirstSeenAt.clear()
        sessionAbandonAt.clear()
        installSessionOverlayId = -1
        detachRetryAttempts = 0
        resetSiteCheckDedup()
        lastUrlCheckAt = 0L
        appLabelCache.clear()
        sysComponentCache.clear()
        systemAppCache.clear()
        guardedCache.clear()
        homePkgs = null
        launchablePkgs = null
        dialerPkg = null
    }

    private fun cleanup() {
        handler.removeCallbacksAndMessages(null)
        hideOverlay()
        hideBlockOverlay(rescanAfter = false)
        // Hides above may have scheduled a detach retry / pop
        // rescan; nothing may survive cleanup.
        handler.removeCallbacksAndMessages(null)
        clearPendingState()
        if (receiverOn) {
            receiverOn = false
            try {
                unregisterReceiver(closeDialogsReceiver)
            } catch (ex: Exception) {
                Log.e(TAG, "unregister close-dialogs failed", ex)
            }
        }
        if (siteReceiverOn) {
            siteReceiverOn = false
            try {
                unregisterReceiver(siteBlockedReceiver)
            } catch (ex: Exception) {
                Log.e(TAG, "unregister site-blocked failed", ex)
            }
        }
        try {
            Store.lock(this).unregisterOnSharedPreferenceChangeListener(prefsListener)
        } catch (ex: Exception) {
            Log.e(TAG, "unregister failed", ex)
        }
        try {
            Store.settings(this).unregisterOnSharedPreferenceChangeListener(prefsListener)
        } catch (ex: Exception) {
            Log.e(TAG, "unregister settings failed", ex)
        }
    }

    override fun onInterrupt() {}

    // Build 107 "not working" fix (2 of 3) hid both overlays here on
    // a Recents swipe, so a Vivo force-stop could not leak an attached
    // overlay. Build 226 (batch 4): that hide was itself a bypass -
    // swiping PowerLock away from Recents dropped the block screen,
    // and returning to the blocked app from its Recents card does not
    // always fire a fresh window event, so nothing re-blocked it.
    // Now, while a lock (or a daily-limit/guard block) is up, the
    // overlay STAYS, and restore checks bring it back if the system
    // detached it during the swipe. The accessibility service is
    // bound by the system, not by the task, so it normally survives
    // the swipe; if the process is force-stopped anyway, Android
    // removes its windows with the process. With no block up, the
    // old hide-everything behaviour is kept.
    override fun onTaskRemoved(rootIntent: Intent?) {
        try {
            val pkg = blockedPkg
            // Batch 2 (item 2): keep by STACK, not attach state -
            // the swipe may already have detached the view while
            // the block entry is still live.
            val keepBlock = overlayStack.isNotEmpty() && pkg != null &&
                (protecting() || limitBlockActive)
            if (keepBlock && pkg != null) {
                val keepPkg: String = pkg
                val title = blockOverlayTitle?.text?.toString()
                val sub = blockOverlaySub?.text?.toString()
                val wasLimit = limitBlockActive
                // if the swipe detached the view, put it back (twice:
                // some phones settle Recents slowly)
                handler.postDelayed(
                    { restoreBlockOverlayAfterRecents(keepPkg, title, sub, wasLimit) }, 800
                )
                handler.postDelayed(
                    { restoreBlockOverlayAfterRecents(keepPkg, title, sub, wasLimit) }, 2500
                )
            } else {
                hideBlockOverlay(rescanAfter = false)
            }
            // the power shield keeps its own 1.4 s auto-hide while a
            // lock runs; otherwise take it down as before
            if (!(isShieldAttached() && protecting())) hideOverlay()
        } catch (_: Exception) {
            try {
                hideBlockOverlay(rescanAfter = false)
            } catch (_: Exception) { }
            try { hideOverlay() } catch (_: Exception) { }
        }
        super.onTaskRemoved(rootIntent)
    }

    /** Build 226: re-attach the block screen after a Recents swipe
     * detached it, unless the user has genuinely moved to another
     * app (then the normal event routing owns the screen). */
    private fun restoreBlockOverlayAfterRecents(
        pkg: String, title: String?, sub: String?, wasLimit: Boolean
    ) {
        try {
            if (isBlockOverlayAttached()) return // never left - nothing to do
            if (!protecting() && !wasLimit) return // block no longer applies
            val fg = lastForegroundPkg
            if (fg != null && fg != pkg && fg != packageName &&
                !isSystemUiPkg(fg) && !isLauncherPkg(fg)
            ) return // user is in another app now
            // Verification edges (item 2): NO fallback resurrection.
            // The old else-branch re-showed a captured title/sub as
            // a fresh persistent block even when the stack top had
            // changed or been cleared during the 800/2500 ms wait -
            // a stale block over Home/another app. Only the exact
            // surviving stack top is restored; anything else is
            // left to the rescan below.
            val top = overlayStack.lastOrNull()
            if (top == null || top.pkg != pkg) {
                scheduleGuardRecheck("rescan", pkg, -1, 250)
                return
            }
            if (!top.guard && !persistentEntryValid(top) &&
                !pkgStillVisible(pkg) && fg != pkg
            ) {
                scheduleGuardRecheck("rescan", pkg, -1, 250)
                return
            }
            if (top.guard && !guardEntryValid(top)) {
                scheduleGuardRecheck("rescan", pkg, -1, 250)
                return
            }
            limitBlockActive = top.limitActive
            syncDailyLimitOverlayPkg()
            blockedPkg = top.pkg
            attachBlockOverlay(top)
            if (top.guard) rearmGuardHide(top)
            // Restored over Home/Recents: bound it like the
            // launcher-event path - still on Home with the blocked
            // app gone after 1.2 s means pop/hide, not a stuck
            // screen over Home.
            if (isLauncherPkg(fg) || isSystemUiPkg(fg)) {
                val gen = blockOverlayGen
                handler.postDelayed({
                    if (blockOverlayGen == gen && blockedPkg == pkg &&
                        isBlockOverlayAttached() && !blockedPkgStillVisible() &&
                        (isLauncherPkg(lastForegroundPkg) ||
                            isSystemUiPkg(lastForegroundPkg))
                    ) hideOrPopGuardOverlay()
                }, 1200)
            }
        } catch (ex: Exception) {
            Log.e(TAG, "restoreBlockOverlayAfterRecents failed", ex)
        }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        try { cleanup() } catch (ex: Exception) { Log.e(TAG, "onUnbind cleanup failed", ex) }
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        try { cleanup() } catch (ex: Exception) { Log.e(TAG, "onDestroy cleanup failed", ex) }
        super.onDestroy()
    }
}
