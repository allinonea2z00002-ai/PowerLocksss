package com.powerlock.app

import android.app.AlarmManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.Calendar
import java.util.Locale

/** Longest allowed session: 15 days, in minutes. */
const val MAX_MIN = 15 * 24 * 60

/**
 * Whole-string JSON corruption backup: when a stored JSON list/map
 * fails to parse as a whole, the raw string is copied to
 * "<key>_corrupt" in the same prefs BEFORE any later save can
 * overwrite the key with the empty fallback list — so the original
 * data is never silently wiped and can be recovered by hand.
 * Read functions call this from their catch block; every save path
 * for these keys reads first, so the backup always lands before the
 * overwrite. The same raw is written only once (repeat reads of the
 * same corrupt value do not rewrite it); a different corrupt value
 * replaces the older backup.
 */
fun backupCorruptJson(p: SharedPreferences, key: String, raw: String?): Boolean {
    if (raw.isNullOrEmpty()) return false
    // Build 234 (item 25): two slots, never evict. A later different
    // corrupt/dropped raw used to overwrite the only backup of the
    // original list; now the first keeps <key>_corrupt and a second
    // distinct raw takes <key>_corrupt2 if free. commit(), not
    // apply(): this runs only on corruption, and the backup must be
    // on disk before any save overwrites the main key.
    for (bk in listOf(key + "_corrupt", key + "_corrupt2")) {
        try {
            val cur = p.all[bk]
            if (cur == raw) return true
            if (cur == null || cur !is String) return p.edit().putString(bk, raw).commit()
        } catch (e: Exception) {
            return false
        }
    }
    return false // both slots hold other raws; caller must not reset main
}

/** Raw stored value as text, whatever its type (wrong-type safe). */
fun rawPrefValue(p: SharedPreferences, key: String): String? =
    try { p.all[key]?.toString() } catch (_: Exception) { null }

/** Language helper: every visible text is written as (English, Bangla). */
object L {
    @Volatile
    var bn = true

    fun load(ctx: Context) {
        // Build 218: a corrupt lang value must not kill KeepAlive
        // before startForeground (audit A9 remainder).
        bn = try {
            ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).getString("lang", "bn") == "bn"
        } catch (e: Exception) {
            true
        }
    }

    fun t(en: String, bnText: String): String = if (bn) bnText else en

    fun num(s: String): String {
        if (!bn) return s
        val sb = StringBuilder()
        for (c in s) {
            if (c in '0'..'9') sb.append('০' + (c - '0')) else sb.append(c)
        }
        return sb.toString()
    }

    fun dayShort(i: Int): String {
        val en = listOf("M", "T", "W", "T", "F", "S", "S")
        val b = listOf("সো", "মং", "বু", "বৃ", "শু", "শ", "র")
        return if (bn) b[i] else en[i]
    }

    fun dayLong(i: Int): String {
        val en = listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")
        val b = listOf("সোম", "মঙ্গল", "বুধ", "বৃহ", "শুক্র", "শনি", "রবি")
        return if (bn) b[i] else en[i]
    }

    fun month(i: Int): String {
        val en = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")
        val b = listOf("জানু", "ফেব্রু", "মার্চ", "এপ্রি", "মে", "জুন", "জুলাই", "আগস্ট", "সেপ্টে", "অক্টো", "নভে", "ডিসে")
        return if (bn) b[i] else en[i]
    }
}

/** Build 215 (audit C): Bengali digits ০-৯ -> 0-9, so a code/time typed
 * with either digit set is accepted (the stop code is shown in Bengali
 * digits when the language is Bengali). */
fun normalizeDigits(s: String): String {
    val sb = StringBuilder(s.length)
    for (c in s) sb.append(if (c in '০'..'৯') '0' + (c - '০') else c)
    return sb.toString()
}

/**
 * Build 215 (audit C): custom duration from day/hour/minute fields, in
 * minutes, or null when invalid. Empty field = 0; Bengali digits are
 * accepted; a fraction is allowed ("1.5" hours = 90 minutes, rounded to
 * the nearest minute); negative, non-numeric, absurdly long, zero-total
 * and over-[MAX_MIN] input are all rejected instead of being silently
 * read as 0 or overflowing the multiplication.
 */
fun parseCustomMinutes(days: String, hours: String, minutes: String): Long? {
    fun field(raw: String, perMinute: Double): Double? {
        val s = normalizeDigits(raw).trim()
        if (s.isEmpty()) return 0.0
        if (s.length > 9 || !s.matches(Regex("^[0-9]+(\\.[0-9]+)?$"))) return null
        val v = s.toDoubleOrNull() ?: return null
        if (!v.isFinite() || v < 0.0) return null
        return v * perMinute
    }
    val total = (field(days, 1440.0) ?: return null) +
        (field(hours, 60.0) ?: return null) +
        (field(minutes, 1.0) ?: return null)
    if (!total.isFinite() || total > MAX_MIN.toDouble()) return null
    val rounded = kotlin.math.round(total).toLong()
    return if (rounded in 1..MAX_MIN.toLong()) rounded else null
}

enum class PStatus { READY, ACTIVE, SCHEDULED, COMPLETED }

/**
 * Lock-end quotes: short motivational lines, one per day on rotation.
 * Shown ONLY in the session-summary dialog when a lock ends — nowhere else.
 */
object Quotes {
    private val ALL = listOf(
        Pair(
            "You didn't just lock your phone — you unlocked your time.",
            "তুমি শুধু ফোন লক করোনি — নিজের সময়কে মুক্ত করেছ।"
        ),
        Pair(
            "Small wins, repeated daily, become a new life.",
            "ছোট ছোট জয়, প্রতিদিন পুনরাবৃত্তি হলে, নতুন জীবন হয়ে ওঠে।"
        ),
        Pair(
            "Focus is saying no to a hundred good distractions.",
            "ফোকাস মানে শত ভালো বিভ্রান্তিকে না বলা।"
        ),
        Pair(
            "The phone waited. Your goals didn't have to.",
            "ফোন অপেক্ষা করেছে। তোমার লক্ষ্যকে অপেক্ষা করতে হয়নি।"
        ),
        Pair(
            "Discipline is choosing what you want most over what you want now.",
            "শৃঙ্খলা মানে এখন যা চাও তার চেয়ে যা সবচেয়ে বেশি চাও সেটা বেছে নেওয়া।"
        ),
        Pair(
            "Every minute of focus is a brick in the life you're building.",
            "ফোকাসের প্রতিটি মিনিট তোমার গড়া জীবনের একটা ইট।"
        ),
        Pair(
            "You proved you can. Tomorrow, prove it again.",
            "তুমি প্রমাণ করেছ পারো। কাল আবার প্রমাণ করো।"
        ),
        Pair(
            "Calm mind, steady hands, clear goals.",
            "শান্ত মন, স্থির হাত, স্পষ্ট লক্ষ্য।"
        ),
        Pair(
            "Freedom is not doing everything — it's choosing what matters.",
            "স্বাধীনতা সবকিছু করা নয় — যা গুরুত্বপূর্ণ তা বেছে নেওয়া।"
        ),
        Pair(
            "One lock at a time, one day at a time.",
            "একবারে একটা লক, একদিনে একদিন।"
        )
    )

    /** Today's quote, in the current language. Same all day, a new one tomorrow. */
    fun today(): String {
        val day = Store.dayStart(System.currentTimeMillis(), 0) / 86_400_000L
        val q = ALL[(day % ALL.size).toInt()]
        return L.t(q.first, q.second)
    }

    /** Today's quote in both languages, so the voice player can speak the one
     * its installed voice can actually pronounce. */
    fun todayPair(): Pair<String, String> {
        val day = Store.dayStart(System.currentTimeMillis(), 0) / 86_400_000L
        return ALL[(day % ALL.size).toInt()]
    }
}

data class Schedule(val id: Long, val days: Int, val startMin: Int, val endMin: Int, val enabled: Boolean)

/**
 * Build 224 (batch 2): a schedule is only ever valid with at least
 * one weekday bit (and no bits past Sunday), start/end minutes
 * inside the day, and start != end — exactly what the editor
 * enforces. Anything else is corrupt data: before, e.g. start=end
 * became a 24-hour window (lengthMs mapped 0 to 1440) and days=-1
 * matched every day, so one corrupt value could lock the whole
 * day. Corrupt schedules are skipped (safe default), never widened.
 */
fun isValidSchedule(s: Schedule): Boolean =
    s.days in 1..127 && s.startMin in 0..1439 && s.endMin in 0..1439 &&
        s.startMin != s.endMin

data class Session(val start: Long, val end: Long, val dur: Long, val ok: Boolean, val src: String)

/** What the last completed lock achieved: how long it ran and how many blocks fired. */
data class SessionSummary(val durMs: Long, val blocks: Int, val endMs: Long)

/** Focus report: current streak in days, total focus minutes, completed locks,
 * and focus minutes for the last 7 days (oldest first). */
data class FocusStats(val streak: Int, val totalMin: Long, val completed: Int, val last7: List<Int>)

/** Unlock condition for a running session: time only, location only, or either one. */
const val UNLOCK_TIME = "time"
const val UNLOCK_LOC = "loc"
const val UNLOCK_EITHER = "either"

/** Destination that ends a location-unlock session when the device arrives within [radius] metres. */
data class UnlockTarget(val lat: Double, val lng: Double, val radius: Int, val name: String)

/** One milestone badge: earned once, shown with the date it was earned. */
data class BadgeDef(val id: String, val icon: Ic, val titleEn: String, val titleBn: String, val descEn: String, val descBn: String)

// ---------- formatting helpers ----------

fun dayIdx(c: Calendar): Int = (c.get(Calendar.DAY_OF_WEEK) + 5) % 7

fun fmtMin(m: Int): String {
    val h = m / 60
    val mm = m % 60
    val h12 = if (h % 12 == 0) 12 else h % 12
    val ap = if (h < 12) "AM" else "PM"
    return L.num(String.format(Locale.US, "%d:%02d %s", h12, mm, ap))
}

fun fmtClock(ms: Long): String {
    val c = Calendar.getInstance()
    c.timeInMillis = ms
    return fmtMin(c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE))
}

fun fmtHms(ms: Long): String {
    val s = if (ms < 0) 0L else ms / 1000
    return L.num(String.format(Locale.US, "%02d:%02d:%02d", s / 3600, (s % 3600) / 60, s % 60))
}

fun fmtDur(ms: Long): String {
    if (ms <= 0L) return L.num(L.t("0m", "0 মিনিট"))
    val totalMin = ms / 60000
    if (totalMin == 0L) return L.t("<1m", "১ মিনিটের কম")
    val days = totalMin / 1440
    val h = (totalMin % 1440) / 60
    val m = totalMin % 60
    val en = StringBuilder()
    val bnb = StringBuilder()
    if (days > 0) {
        en.append("${days}d ")
        bnb.append("$days দিন ")
    }
    if (h > 0) {
        en.append("${h}h ")
        bnb.append("$h ঘণ্টা ")
    }
    if (m > 0) {
        en.append("${m}m ")
        bnb.append("$m মিনিট ")
    }
    return L.num(L.t(en.toString().trim(), bnb.toString().trim()))
}

fun fmtDate(ms: Long): String {
    val c = Calendar.getInstance()
    c.timeInMillis = ms
    return L.dayLong(dayIdx(c)) + ", " + L.num(c.get(Calendar.DAY_OF_MONTH).toString()) + " " + L.month(c.get(Calendar.MONTH))
}

fun statusOf(ctx: Context, active: Boolean, now: Long): PStatus {
    if (active) return PStatus.ACTIVE
    val last = Store.safeLong(Store.lock(ctx), "lastDone", 0)
    if (last > 0 && now - last < 30 * 60_000L) return PStatus.COMPLETED
    if (Scheduler.nextStart(ctx, now) != null) return PStatus.SCHEDULED
    return PStatus.READY
}

// ---------- permissions ----------

object Perm {
    fun accessibilityOn(ctx: Context): Boolean {
        val e = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            ?: return false
        return e.contains(ctx.packageName + "/")
    }

    /** Build 251: enabled in system settings but the service itself
     *  is dead (false-ON, same as public 1.0.2.0). */
    fun accessibilityDead(ctx: Context): Boolean =
        accessibilityOn(ctx) && !PowerBlockService.isLive()

    /** Warn once per dead episode (Home banner is the persistent one). */
    fun warnIfAccessibilityDead(ctx: Context) {
        try {
            val p = Store.settings(ctx)
            if (!accessibilityDead(ctx)) {
                if (p.getBoolean("acc_dead_warned", false)) {
                    p.edit().putBoolean("acc_dead_warned", false).apply()
                    val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
                    nm.cancel(77)
                }
                return
            }
            if (p.getBoolean("acc_dead_warned", false)) return
            p.edit().putBoolean("acc_dead_warned", true).apply()
            L.load(ctx)
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
            nm.createNotificationChannel(
                android.app.NotificationChannel("powerlock_alert", L.t("Boundary alerts", "সীমানা সতর্কতা"), android.app.NotificationManager.IMPORTANCE_HIGH)
            )
            val open = android.app.PendingIntent.getActivity(
                ctx, 77,
                android.content.Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS),
                android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
            )
            val nb = android.app.Notification.Builder(ctx, "powerlock_alert")
                .setSmallIcon(android.R.drawable.ic_dialog_alert)
                .setContentTitle(L.t("Protection is not working", "প্রটেকশন কাজ করছে না"))
                .setContentText(L.t(
                    "Accessibility shows ON but stopped. Turn it off and on again.",
                    "Accessibility ON দেখাচ্ছে কিন্তু থেমে গেছে। বন্ধ করে আবার চালু করুন।"
                ))
                .setContentIntent(open)
                .setAutoCancel(true)
            nm.notify(77, nb.build())
        } catch (_: Exception) { }
    }

    fun notificationsOn(ctx: Context): Boolean {
        if (Build.VERSION.SDK_INT < 33) return true
        return ctx.checkSelfPermission("android.permission.POST_NOTIFICATIONS") == PackageManager.PERMISSION_GRANTED
    }

    fun batteryOk(ctx: Context): Boolean {
        return try {
            (ctx.getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(ctx.packageName)
        } catch (e: Exception) {
            true
        }
    }

    fun exactAlarmOk(ctx: Context): Boolean {
        if (Build.VERSION.SDK_INT < 31) return true
        return try {
            (ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager).canScheduleExactAlarms()
        } catch (e: Exception) {
            false
        }
    }

    fun locationOn(ctx: Context): Boolean {
        return ctx.checkSelfPermission("android.permission.ACCESS_FINE_LOCATION") == PackageManager.PERMISSION_GRANTED ||
                ctx.checkSelfPermission("android.permission.ACCESS_COARSE_LOCATION") == PackageManager.PERMISSION_GRANTED
    }

    fun backgroundLocationOn(ctx: Context): Boolean {
        if (Build.VERSION.SDK_INT < 29) return true
        return ctx.checkSelfPermission("android.permission.ACCESS_BACKGROUND_LOCATION") == PackageManager.PERMISSION_GRANTED
    }
}

// ---------- Do Not Disturb during a lock ----------

/**
 * Silences notifications (and calls) while a lock runs, and restores the
 * previous interruption mode when the lock ends. Alarms always ring
 * (INTERRUPTION_FILTER_ALARMS). If the user revokes the DND permission,
 * the feature turns itself off instead of crashing.
 */
object Dnd {
    // One lock for apply/restore/restoreIfPending: a pending restore
    // must never interleave with apply and open DND inside a lock.
    private val dndLock = Any()

    fun isGranted(ctx: Context): Boolean {
        return try {
            (ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).isNotificationPolicyAccessGranted
        } catch (e: Exception) {
            false
        }
    }

    fun isOn(ctx: Context): Boolean = Store.safeBool(Store.settings(ctx), "dnd_on", false)

    /** Called when a lock starts: silence notifications/calls (alarms still ring). */
    fun apply(ctx: Context) {
        synchronized(dndLock) {
        try {
            if (!isOn(ctx)) return
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (!nm.isNotificationPolicyAccessGranted) return // keep user choice + stored prev
            val p = Store.lock(ctx)
            if (!p.contains("dnd_prev")) {
                val prev = nm.currentInterruptionFilter
                if (!Store.commitRetry(p) { it.putInt("dnd_prev", prev) }) {
                    p.edit().remove("dnd_prev").apply(); return
                }
            }
            nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALARMS)
        } catch (e: Exception) {
        }
        }
    }

    /** Called when a lock ends: restore the previous interruption mode. */
    fun restore(ctx: Context) {
        synchronized(dndLock) {
        try {
            val p = Store.lock(ctx)
            if (!p.contains("dnd_prev")) return
            val prev = Store.safeInt(p, "dnd_prev", NotificationManager.INTERRUPTION_FILTER_ALL)
                .coerceIn(NotificationManager.INTERRUPTION_FILTER_ALL, NotificationManager.INTERRUPTION_FILTER_ALARMS)
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.isNotificationPolicyAccessGranted) {
                nm.setInterruptionFilter(prev)
                Store.commitRetry(p) { it.remove("dnd_prev") }
            } else {
                // keep dnd_prev: restored when permission returns
            }
        } catch (e: Exception) {
        }
        }
    }

    /**
     * Permission-return trigger: if a previous mode is still stored
     * (restore() could not run because policy access was revoked) and
     * no lock is protecting now and access is granted again, restore
     * it. Called from the KeepAlive heartbeat and MainActivity
     * onCreate/onResume, so re-granting DND access in system Settings
     * unsticks the phone's interruption mode without waiting for the
     * next lock to end. An armed (not yet locking) session does not
     * block this: DND was never applied for it, and apply() re-stores
     * the then-current mode when it engages.
     */
    fun restoreIfPending(ctx: Context) {
        try {
            // Build 181: protecting check BEFORE dndLock - checking it
            // inside took the Store lock while finalize (holding Store
            // lock) waits for dndLock in restore(): deadlock.
            if (!Store.lock(ctx).contains("dnd_prev")) return
            if (Store.isSessionProtecting(ctx) || Store.isLocProtecting(ctx)) return
            if (!isGranted(ctx)) return
            synchronized(dndLock) {
                // re-check with raw prefs only (no Store lock inside)
                val p = Store.lock(ctx)
                if (Store.activeFlag(p) && Store.safeBool(p, "u_locked", true)) return
                restore(ctx)
            }
        } catch (e: Exception) {
        }
    }
}

// ---------- persistent storage ----------

/**
 * Network time (SNTP, build 111): the real time from the internet, so a
 * changed phone clock cannot end a lock early after a reboot. One tiny UDP
 * request — no library, no account, ~1 KB, and it runs
 * only when needed (lock start, service start after a boot), never
 * continuously, so the phone does not slow down. Runs on a background
 * thread; a failed check simply leaves the offset unset and the phone's
 * clock is used — a failed check never blocks the lock.
 * Build 149: fallback hosts — if time.google.com is blocked,
 * Cloudflare answers, then the NTP pool. A new anchor is trusted
 * only when at least two independent hosts agree (see queryOffset);
 * a single reply never replaces the previous anchor.
 * Build 150: also records which host answered (ntp_last_host) and the
 * sync time (ntp_at), so the NTP status line can show them; sync()
 * takes an optional onDone callback that runs on the main thread.
 */
object NtpTime {
    private val NTP_HOSTS = arrayOf(
        "time.google.com", "time.cloudflare.com", "pool.ntp.org",
        "time.nist.gov", "time.apple.com", "ntp.ubuntu.com"
    )
    private const val NTP_PORT = 123
    private const val TIMEOUT_MS = 3000
    private const val NTP_EPOCH_OFFSET = 2208988800L // seconds 1900 -> 1970

    @Volatile private var syncing = false
    private val doneCallbacks = ArrayList<() -> Unit>()

    /** Runs a sync on a background thread. [onDone] runs on the main thread
     * when it finishes (success or failure). If a sync is already running,
     * [onDone] waits for that one instead of starting another. */
    fun sync(ctx: Context, onDone: (() -> Unit)? = null) {
        var start = false
        synchronized(this) {
            if (onDone != null) doneCallbacks.add(onDone)
            if (!syncing) {
                syncing = true
                start = true
            }
        }
        if (!start) return
        Thread {
            try {
                val res = queryOffset()
                if (res != null) {
                    val elapsedNow = SystemClock.elapsedRealtime()
                    val wallNow = System.currentTimeMillis()
                    val realNow = res.real + (elapsedNow - res.elapsed)
                    // Build 201 (audit A10): bound the jump. NTP is not
                    // authenticated: a controlled network can fake two
                    // agreeing answers and push real_floor into the
                    // future, opening a lock early and poisoning the
                    // floor forever (it never moves backwards). A jump
                    // of more than 7 days past both the wall clock and
                    // the previous floor therefore needs at least THREE
                    // agreeing answers from three distinct addresses,
                    // and a jump over a year is refused outright (the
                    // previous anchor is kept; the A8 checkpoint keeps
                    // any lock bounded, and a phone whose clock is over
                    // a year behind can be corrected by hand once).
                    // Trade-off: a legitimately far-behind clock gets
                    // its large correction only with 3 agreeing hosts.
                    // Build 219 (serious batch 2): anti-ratchet. The
                    // old bound measured the jump against
                    // max(wall, floor), so setting the clock forward
                    // first made a fake answer look like a small
                    // jump, and +6 days per sync ratcheted the floor
                    // without limit. Now:
                    // (1) Same-boot anchor: real time must match the
                    // previous anchor projected by elapsedRealtime
                    // within 10 min - repeated syncs in one boot can
                    // never walk the floor forward (or back).
                    // (2) Advance is measured against prevFloor alone
                    // (never the wall clock): >7 days needs FOUR
                    // agreeing answers from four distinct addresses,
                    // >366 days is refused outright.
                    // (3) Cumulative debt: unexplained advance with
                    // fewer than 4 distinct agreeing answers accrues
                    // into ntp_jump_debt, capped at 7 days total; the
                    // debt decays 1:1 with verified elapsedRealtime
                    // between syncs on the same boot, and 4+ distinct
                    // agreeing answers reset it. Small steps across
                    // reboots therefore stop at 7 days cumulative.
                    // (4) Past bound: an answer more than 1 h behind
                    // the floor, or more than 366 days behind the
                    // wall clock, is refused (a fake past would
                    // anchor realNow in the past and stretch a lock).
                    // Trade-off: a legitimate correction after >7
                    // days away (phone off / app unused) now needs 4
                    // of the 6 hosts to answer from distinct
                    // addresses; on a network where only 2-3 hosts
                    // answer, that correction is refused until a
                    // better network is reached. Lock integrity is
                    // favoured over that case. Residual: a network
                    // that can fake 4+ distinct addresses can still
                    // move the floor - unauthenticated NTP cannot
                    // distinguish that from a long absence.
                    val lockPrefs = Store.lock(ctx)
                    val prevFloor = Store.safeLong(lockPrefs, "real_floor", 0)
                    val nowBoot = Store.currentBootCount(ctx)
                    val prevElapsed = Store.safeLong(lockPrefs, "ntp_elapsed", 0)
                    val prevBoot = Store.safeInt(lockPrefs, "ntp_boot", -1)
                    val prevAtWall = Store.safeLong(lockPrefs, "ntp_at", 0)
                    val prevOffset = Store.safeLong(lockPrefs, "ntp_offset", 0)
                    val sameBootAnchor = nowBoot >= 0 && prevBoot == nowBoot &&
                        prevElapsed > 0 && prevAtWall > 0 && elapsedNow >= prevElapsed
                    val projected = if (sameBootAnchor)
                        prevAtWall + prevOffset + (elapsedNow - prevElapsed) else null
                    val strong = res.agreeing >= 4 && res.distinctAddrs >= 4
                    // First sync ever has no floor: measure against
                    // the wall clock instead (era check already
                    // bounds the answer to 2024..2100).
                    val advance = if (prevFloor > 0) realNow - prevFloor
                        else realNow - wallNow
                    val debtBoot = Store.safeInt(lockPrefs, "ntp_jump_debt_boot", -1)
                    val debtElapsed = Store.safeLong(lockPrefs, "ntp_jump_debt_elapsed", 0)
                    // Verified passage since the debt stamp: same boot,
                    // the elapsed delta; a later boot, this boot's whole
                    // uptime (the boot itself happened after the stamp).
                    // Build 227: without the cross-boot credit and the
                    // unexplained adjustment below, debtNow + advance
                    // was invariant under waiting (decay -1/day, advance
                    // +1/day), so once the sum passed 7 days a weak
                    // (2-3 host) sync could NEVER succeed again, even
                    // for a legitimate clock. Now waiting booted pays
                    // the debt down and the waited time is explained,
                    // while the answer may still lead verified time by
                    // at most the 7-day cap.
                    val verifiedDecay = when {
                        nowBoot >= 0 && debtBoot == nowBoot &&
                            debtElapsed > 0 && elapsedNow > debtElapsed ->
                            elapsedNow - debtElapsed
                        nowBoot >= 0 && debtBoot >= 0 && debtBoot != nowBoot &&
                            debtElapsed > 0 -> elapsedNow
                        else -> 0L
                    }
                    // A corrupt debt outside 0..7d was never written by
                    // an accepted sync; clamp it instead of letting a
                    // huge value refuse every future sync.
                    val debtNow = maxOf(0L,
                        Store.safeLong(lockPrefs, "ntp_jump_debt", 0)
                            .coerceIn(0L, 7L * 24 * 3600 * 1000) - verifiedDecay)
                    // First sync ever measures advance against the
                    // current wall clock, which moves with waiting —
                    // subtracting decay there would double-count it.
                    val unexplained = when {
                        projected != null -> 0L
                        prevFloor > 0 -> maxOf(0L, advance - verifiedDecay)
                        else -> maxOf(0L, advance)
                    }
                    val implausible =
                        (projected != null &&
                            kotlin.math.abs(realNow - projected) > 10L * 60 * 1000) ||
                        (prevFloor > 0 && realNow < prevFloor - 3600_000L) ||
                        realNow < wallNow - 366L * 24 * 3600 * 1000 ||
                        advance > 366L * 24 * 3600 * 1000 ||
                        // The 7-day bound is on the UNEXPLAINED lead,
                        // not the raw advance: a same-boot anchor that
                        // projects exactly (unexplained 0) verifies a
                        // long advance, and verified waiting explains
                        // its share of a cross-boot advance.
                        (unexplained > 7L * 24 * 3600 * 1000 && !strong) ||
                        (!strong && debtNow + unexplained > 7L * 24 * 3600 * 1000)
                    if (implausible) {
                        // Still bank the verified decay so elapsed
                        // time is not lost (or double-counted).
                        lockPrefs.edit()
                            .putLong("ntp_jump_debt", debtNow)
                            .putLong("ntp_jump_debt_elapsed", elapsedNow)
                            .putInt("ntp_jump_debt_boot", nowBoot)
                            .apply()
                    } else {
                    // Build 190: real_floor never moves backwards, and a
                    // session started on untrusted time is repaired
                    // against this first trusted instant BEFORE the
                    // done callbacks run (they may finalize/display it).
                    val floor = maxOf(prevFloor, realNow)
                    lockPrefs.edit()
                        .putLong("ntp_offset", realNow - wallNow)
                        .putLong("ntp_elapsed", elapsedNow)
                        .putInt("ntp_boot", nowBoot)
                        .putLong("ntp_at", wallNow)
                        .putLong("real_floor", floor)
                        .putString("ntp_last_host", res.host)
                        .putLong("ntp_jump_debt",
                            if (strong) 0L else debtNow + unexplained)
                        .putLong("ntp_jump_debt_elapsed", elapsedNow)
                        .putInt("ntp_jump_debt_boot", nowBoot)
                        .apply()
                    Store.repairSessionAfterSync(ctx, realNow)
                    try { Scheduler.onAlarm(ctx) } catch (e: Exception) { }
                    }
                }
            } catch (_: Exception) {
            } finally {
                val cbs: List<() -> Unit>
                synchronized(this) {
                    syncing = false
                    cbs = doneCallbacks.toList()
                    doneCallbacks.clear()
                }
                Handler(Looper.getMainLooper()).post {
                    cbs.forEach { try { it() } catch (_: Exception) {} }
                }
            }
        }.apply { isDaemon = true }.start()
    }

    /** (real millis, elapsed at that instant, answering host) — null
     * when no trustworthy answer arrives. Every host is asked and at
     * least TWO independent answers must agree within 2 s before a
     * new anchor is trusted: a single reply (one fake/mitm answer on
     * a controlled network, or the only host that answered) returns
     * null, so sync() leaves the previous anchor untouched and real
     * time stays untrusted this boot instead of being poisoned. The
     * median of the agreeing answers is used. The offset itself is
     * never bounded against the wall clock: a tampered clock is
     * exactly the case this exists for. Offline: no answers, null,
     * previous anchor kept. */
    /** One accepted NTP answer (build 201, audit A10). */
    private data class NtpAnswer(
        val real: Long, val elapsed: Long, val host: String,
        val addr: String, val agreeing: Int = 0, val distinctAddrs: Int = 0
    )

    private fun queryOffset(): NtpAnswer? {
        val answers = ArrayList<NtpAnswer>()
        for (host in NTP_HOSTS) {
            try {
                queryHost(host)?.let { answers.add(it) }
            } catch (_: Exception) {
            }
        }
        // One answer is never enough, however well-formed the packet.
        if (answers.size < 2) return null
        // Compare real time projected to a common elapsed instant: a
        // wall-clock change between hosts then shows as disagreement.
        val refElapsed = answers.maxOf { it.elapsed }
        fun projected(a: NtpAnswer) = a.real + (refElapsed - a.elapsed)
        val sorted = answers.sortedBy { projected(it) }
        val median = projected(sorted[sorted.size / 2])
        val agreeing = sorted.filter { kotlin.math.abs(projected(it) - median) <= 2000 }
        if (agreeing.size < 2) return null
        // Build 201 (audit A10): agreeing answers must come from at
        // least two distinct addresses — one fake server answering
        // every hostname (DNS hijack to a single IP) no longer counts
        // as "two independent servers".
        val distinct = agreeing.map { it.addr }.distinct().size
        if (distinct < 2) return null
        val mid = agreeing[agreeing.size / 2]
        return mid.copy(agreeing = agreeing.size, distinctAddrs = distinct)
    }

    /** One SNTP query: (real millis, elapsedRealtime at that instant),
     * null on failure. Wall vs elapsed consistency is checked, so
     * changing the clock DURING the query poisons nothing - the
     * answer is rejected instead of anchoring a wrong real time. */
    private fun queryHost(host: String): NtpAnswer? {
        val buffer = ByteArray(48)
        buffer[0] = 0x1B // SNTP v3, client mode
        val address = InetAddress.getByName(host)
        val socket = DatagramSocket()
        socket.soTimeout = TIMEOUT_MS
        try {
            val sentAt = System.currentTimeMillis()
            val sentElapsed = SystemClock.elapsedRealtime()
            // Build 169: stamp our transmit time into the request; a real
            // server echoes it back as the originate timestamp, a blind
            // fake reply cannot know it.
            writeNtpTimestamp(buffer, 40, sentAt)
            socket.send(DatagramPacket(buffer, buffer.size, address, NTP_PORT))
            val response = DatagramPacket(buffer, buffer.size)
            socket.receive(response)
            // Build 201 (audit A10): the reply must come from the
            // exact address/port we queried, not any sender who
            // guessed the socket.
            if (response.address != address || response.port != NTP_PORT) return null
            val receivedAt = System.currentTimeMillis()
            val receivedElapsed = SystemClock.elapsedRealtime()
            if (response.length < 48) return null
            // packet validation: leap indicator not "alarm" (3), mode is
            // server (4) or broadcast (5), stratum 1..15 (0 = kiss-of-death)
            val leap = (buffer[0].toInt() shr 6) and 0x3
            val mode = buffer[0].toInt() and 0x7
            val stratum = buffer[1].toInt() and 0xFF
            if (leap == 3 || (mode != 4 && mode != 5) || stratum < 1 || stratum > 15) return null
            // originate timestamp must echo our transmit stamp exactly
            val stamp = ByteArray(8)
            writeNtpTimestamp(stamp, 0, sentAt)
            for (i in 0 until 8) if (buffer[24 + i] != stamp[i]) return null
            // a reply that took absurdly long cannot time anything
            if (receivedElapsed - sentElapsed > TIMEOUT_MS) return null
            // clock changed during the query: wall delta must match
            // the monotonic delta, else the anchor would be poisoned
            if (kotlin.math.abs((receivedAt - sentAt) - (receivedElapsed - sentElapsed)) > 2000) return null
            // transmit timestamp: bytes 40-47 (seconds + fraction since 1900)
            val seconds = ((buffer[40].toLong() and 0xFF) shl 24) or
                ((buffer[41].toLong() and 0xFF) shl 16) or
                ((buffer[42].toLong() and 0xFF) shl 8) or
                (buffer[43].toLong() and 0xFF)
            val fraction = ((buffer[44].toLong() and 0xFF) shl 24) or
                ((buffer[45].toLong() and 0xFF) shl 16) or
                ((buffer[46].toLong() and 0xFF) shl 8) or
                (buffer[47].toLong() and 0xFF)
            val ntpMillis = (seconds - NTP_EPOCH_OFFSET) * 1000 +
                (fraction * 1000L / 0x100000000L)
            // sanity: the claimed time must be in a plausible era
            // (2024..2100), whatever the phone clock says
            if (ntpMillis < 1704067200000L || ntpMillis > 4102444800000L) return null
            // real time at the receive instant (half RTT back)
            val rtt = receivedElapsed - sentElapsed
            return NtpAnswer(ntpMillis + rtt / 2, receivedElapsed, host, address.hostAddress ?: host)
        } finally {
            socket.close()
        }
    }

    /** Writes [millis] (Unix epoch) as an NTP timestamp at [off]. */
    private fun writeNtpTimestamp(buf: ByteArray, off: Int, millis: Long) {
        val secs = millis / 1000 + NTP_EPOCH_OFFSET
        val frac = (millis % 1000) * 0x100000000L / 1000
        for (i in 0 until 4) buf[off + i] = (secs shr (24 - 8 * i)).toByte()
        for (i in 0 until 4) buf[off + 4 + i] = (frac shr (24 - 8 * i)).toByte()
    }
}

object Store {
    fun lock(ctx: Context): SharedPreferences = ctx.getSharedPreferences("lock", Context.MODE_PRIVATE)
    fun settings(ctx: Context): SharedPreferences = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)

    // Build 198 (audit A5): type-safe prefs reads. A key holding the
    // wrong type (corrupt/restored data) makes getBoolean/getLong/
    // getString throw ClassCastException — in the accessibility
    // service that killed readState and silently disarmed every
    // guard while Accessibility still showed "on". These return the
    // default and remove the bad key so the next write repairs it.
    fun safeBool(p: SharedPreferences, key: String, def: Boolean): Boolean = try {
        p.getBoolean(key, def)
    } catch (e: ClassCastException) {
        // Build 234 (item 25): keep the wrong-type value recoverable
        // before removing it - JSON stores read through here used to
        // lose it with no backup at all.
        backupCorruptJson(p, key, rawPrefValue(p, key))
        try { p.edit().remove(key).apply() } catch (_: Exception) { }
        def
    }

    fun safeLong(p: SharedPreferences, key: String, def: Long): Long = try {
        p.getLong(key, def)
    } catch (e: ClassCastException) {
        backupCorruptJson(p, key, rawPrefValue(p, key)) // build 234 item 25
        try { p.edit().remove(key).apply() } catch (_: Exception) { }
        def
    }

    fun safeString(p: SharedPreferences, key: String, def: String?): String? = try {
        p.getString(key, def)
    } catch (e: ClassCastException) {
        backupCorruptJson(p, key, rawPrefValue(p, key)) // build 234 item 25
        try { p.edit().remove(key).apply() } catch (_: Exception) { }
        def
    }

    fun safeInt(p: SharedPreferences, key: String, def: Int): Int = try {
        p.getInt(key, def)
    } catch (e: ClassCastException) {
        backupCorruptJson(p, key, rawPrefValue(p, key)) // build 234 item 25
        try { p.edit().remove(key).apply() } catch (_: Exception) { }
        def
    }

    fun safeStringOr(p: SharedPreferences, key: String, def: String): String =
        safeString(p, key, def) ?: def

    /** Batch 3 (item 20): commit with bounded retry. A false commit
     * means the disk write failed while memory already changed -
     * claiming success then loses the lock/state on power loss.
     * The editor is rebuilt each attempt (a spent editor is cleared). */
    fun commitRetry(p: SharedPreferences, build: (SharedPreferences.Editor) -> Unit): Boolean {
        repeat(3) {
            val e = p.edit()
            build(e)
            if (e.commit()) return true
        }
        return false
    }

    /** Like commitRetry but [build] runs ONCE on a recording editor
     * and the captured writes are replayed each attempt - for builds
     * that read-modify-write (focus totals) and must not double-count
     * on a retry after a failed disk write updated memory. */
    fun commitRetryOnce(p: SharedPreferences, build: (SharedPreferences.Editor) -> Unit): Boolean {
        val writes = LinkedHashMap<String, Any?>()
        val removed = Any()
        lateinit var proxy: SharedPreferences.Editor
        proxy = java.lang.reflect.Proxy.newProxyInstance(
            SharedPreferences.Editor::class.java.classLoader,
            arrayOf(SharedPreferences.Editor::class.java)
        ) { _, method, args ->
            when {
                method.name.startsWith("put") && args != null && args.size >= 2 -> {
                    writes[args[0] as String] = args[1]; proxy
                }
                method.name == "remove" && args != null && args.isNotEmpty() -> {
                    writes[args[0] as String] = removed; proxy
                }
                method.name == "clear" -> { writes.clear(); proxy }
                method.name == "commit" -> true
                else -> null
            }
        } as SharedPreferences.Editor
        build(proxy)
        return commitRetry(p) { e ->
            for ((k, v) in writes) {
                when {
                    v === removed -> e.remove(k)
                    v is String -> e.putString(k, v)
                    v is Boolean -> e.putBoolean(k, v)
                    v is Int -> e.putInt(k, v)
                    v is Long -> e.putLong(k, v)
                    v is Float -> e.putFloat(k, v)
                    v is Set<*> -> @Suppress("UNCHECKED_CAST") e.putStringSet(k, v as Set<String>)
                    v == null -> e.putString(k, null)
                }
            }
        }
    }

    /** Delayed whole-map heal after a failed claim commit. */
    fun healLockPrefs(ctx: Context, attempt: Int = 0) {
        if (attempt >= 5) return
        Handler(Looper.getMainLooper()).postDelayed({
            try {
                if (!lock(ctx).edit().commit()) healLockPrefs(ctx, attempt + 1)
            } catch (_: Exception) { healLockPrefs(ctx, attempt + 1) }
        }, 60_000L)
    }

    /**
     * Build 218 (audit A5 remainder): the session "active" flag,
     * fail-closed. A corrupt (wrong-type) value used to read as
     * false and silently open the lock. If the flag is corrupt but
     * session evidence (end/total/checkpoint) exists, the session
     * is treated as active and the flag is repaired; finalize will
     * still end it normally if its time is really over.
     */
    fun activeFlag(p: SharedPreferences): Boolean = try {
        p.getBoolean("active", false)
    } catch (e: ClassCastException) {
        // Build 227: end/total alone are NOT evidence — they stay
        // behind after a session finishes, so a corrupt flag then
        // resurrected the finished session (and finalize recorded
        // it again). The checkpoint is written at start and removed
        // by clearUnlock on every finish, so its presence is the
        // running-session marker; a still-future end covers legacy
        // sessions from before checkpoints existed.
        val evidence = safeLong(p, "ckpt_remaining", -1) in 0..(15L * 24 * 3600_000L) ||
            (safeLong(p, "total", 0) > 0 &&
                safeLong(p, "end", 0) > System.currentTimeMillis())
        try {
            if (evidence) commitRetry(p) { it.putBoolean("active", true) }
            else p.edit().remove("active").apply()
        } catch (_: Exception) { }
        evidence
    }

    fun soundVib(ctx: Context): Boolean = safeBool(settings(ctx), "sound", true)

    /** System boot count, -1 when unavailable. Exact reboot detector:
     * unlike elapsedRealtime it can never "catch up" to a stale anchor. */
    fun currentBootCount(ctx: Context): Int = try {
        android.provider.Settings.Global.getInt(
            ctx.contentResolver, android.provider.Settings.Global.BOOT_COUNT, -1
        )
    } catch (e: Exception) {
        -1
    }

    /** The NTP offset (network time minus wall clock) when it was measured
     * on THIS boot, else null. An offset from a previous boot is untrusted:
     * the clock may have been changed since. The boot count decides -
     * elapsed-backwards alone was not enough: after a reboot the elapsed
     * clock passes the old anchor again within hours, and the stale
     * offset (measured against the pre-reboot clock) then "corrected" a
     * clock the user had moved forward, ending the lock early offline.
     * A legacy offset with no boot count is likewise untrusted until the
     * next sync stamps one (needsNtpCheck then holds a rebooted session
     * instead of trusting the wall clock). */
    fun ntpOffset(ctx: Context): Long? {
        if (!safeBool(settings(ctx), "ntp_on", true)) return null
        val p = lock(ctx)
        val atElapsed = safeLong(p, "ntp_elapsed", 0)
        if (atElapsed <= 0) return null
        val savedBoot = safeInt(p, "ntp_boot", -1)
        val nowBoot = currentBootCount(ctx)
        if (savedBoot < 0 || nowBoot < 0 || savedBoot != nowBoot) return null
        // elapsed time went backwards since the check = a reboot happened
        if (SystemClock.elapsedRealtime() < atElapsed) return null
        return safeLong(p, "ntp_offset", 0)
    }

    /** Wall-clock millis of the last successful NTP sync, 0 when never.
     * Only meaningful together with a valid [ntpOffset] (same boot). */
    fun ntpLastSyncAt(ctx: Context): Long = safeLong(lock(ctx), "ntp_at", 0)

    /** Host that answered the last successful NTP sync, null when never. */
    fun ntpLastHost(ctx: Context): String? = safeString(lock(ctx), "ntp_last_host", null)

    /** The best estimate of the real wall-clock time: the phone's clock
     * corrected by the network-time offset, when one exists for this boot. */
    /** True when real time is anchored this boot (or NTP is off by
     * the user's own choice, so the wall clock is the chosen clock). */
    fun realTimeTrusted(ctx: Context): Boolean =
        !safeBool(settings(ctx), "ntp_on", true) || ntpOffset(ctx) != null

    fun realNow(ctx: Context): Long {
        val off = ntpOffset(ctx) ?: run {
            // No anchor this boot: real time never goes backwards, so
            // the last synced real time is a floor. A clock set back
            // before giving a lock cannot make its end lie in the past.
            val floor = safeLong(lock(ctx), "real_floor", 0)
            return maxOf(System.currentTimeMillis(), floor)
        }
        // Anchor to elapsedRealtime at sync: real time then advances
        // with the monotonic clock, so moving the wall clock forward
        // after sync (offline) cannot end a lock early. ntp_at is the
        // wall time at sync, so real-at-sync = ntp_at + offset.
        val p = lock(ctx)
        val atWall = safeLong(p, "ntp_at", 0)
        val atElapsed = safeLong(p, "ntp_elapsed", 0)
        if (atWall > 0 && atElapsed > 0) {
            val delta = SystemClock.elapsedRealtime() - atElapsed
            if (delta >= 0) return atWall + off + delta
        }
        return System.currentTimeMillis() + off
    }

    /** Day key from anchored real time (routine consequence must not
     * be evadable by moving the wall clock forward). */
    fun realDayKey(ctx: Context, daysAgo: Int): String {
        val c = Calendar.getInstance()
        c.timeInMillis = realNow(ctx)
        c.add(Calendar.DAY_OF_YEAR, -daysAgo)
        return String.format(Locale.US, "%04d%02d%02d", c.get(Calendar.YEAR), c.get(Calendar.MONTH) + 1, c.get(Calendar.DAY_OF_MONTH))
    }

    /** True when the session's fate rests on the wall clock after a reboot
     * and no network-time offset exists yet for this boot — the lock must
     * wait for the network time instead of ending on a possibly-tampered
     * clock. Build 141: no give-up — after a reboot with no internet the
     * lock keeps waiting for network time instead of ending on the wall
     * clock, so changing the date/time cannot end the lock. */
    /** Build 173: true when the phone rebooted since the session
     * started. The elapsed clock alone cannot tell: after a reboot its
     * value can pass the old startElapsed again and the stale anchors
     * look valid (a 15-day lock could restart at ~15 days). The system
     * boot count is exact; elapsed-backwards stays as fallback for
     * sessions saved before this build. */
    fun rebootedSinceStart(ctx: Context): Boolean {
        val p = lock(ctx)
        val savedBoot = safeInt(p, "boot_count", -1)
        if (savedBoot >= 0) {
            val nowBoot = currentBootCount(ctx)
            if (nowBoot >= 0) return nowBoot != savedBoot
        }
        val startElapsed = safeLong(p, "startElapsed", 0)
        if (startElapsed > 0 && SystemClock.elapsedRealtime() < startElapsed) return true
        // old-build session (no boot_count): if it started before this
        // boot began, a reboot happened even if elapsed anchors align
        val startWall = safeLong(p, "start", 0)
        val bootTime = System.currentTimeMillis() - SystemClock.elapsedRealtime()
        return startWall > 0 && startWall < bootTime - 60_000L
    }

    fun needsNtpCheck(ctx: Context): Boolean {
        if (!safeBool(settings(ctx), "ntp_on", true)) return false
        val p = lock(ctx)
        if (!activeFlag(p)) return false
        val startElapsed = safeLong(p, "startElapsed", 0)
        if (startElapsed <= 0) return false
        // no reboot: the elapsed clock decides, NTP is irrelevant
        if (!rebootedSinceStart(ctx)) return false
        // fresh offset already? nothing to wait for
        if (ntpOffset(ctx) != null) return false
        return true
    }

    /**
     * Build 193 (audit A8): remaining-time checkpoint. While a session
     * runs on this boot, the remaining time is written to prefs about
     * once a minute (KeepAlive heartbeat) with commit(), so it survives
     * a sudden power loss. After a reboot the countdown resumes from
     * the last checkpoint on the new boot's elapsed clock — see
     * resumeAfterReboot. Time with the phone off is not counted, and
     * at most the last minute served is re-served: fail-closed, but
     * bounded. The old behaviour held the session active forever when
     * no NTP answer arrived after a reboot (offline / UDP 123 blocked /
     * only one host answering), and restarted the FULL duration on the
     * first sync after an untrusted start.
     */
    /**
     * Build 227: bank verified uptime against the NTP jump debt.
     * The heartbeat calls checkpointSession every minute or so even
     * with no session running, so a phone that stays on pays its
     * debt down continuously instead of only at the next sync —
     * before, a weak-sync user who rebooted daily accrued a day of
     * debt per boot and was refused forever once it passed 7 days.
     * Only elapsedRealtime on the stamp's own boot counts; a boot
     * change just re-stamps (the sync itself credits this boot's
     * uptime). Caller holds the Store monitor (checkpointSession).
     */
    private fun bankNtpDebtDecay(ctx: Context) {
        val p = lock(ctx)
        val debt = safeLong(p, "ntp_jump_debt", 0)
            .coerceIn(0L, 7L * 24 * 3600 * 1000)
        if (debt <= 0L) return
        val boot = currentBootCount(ctx)
        val elapsedNow = SystemClock.elapsedRealtime()
        val stampBoot = safeInt(p, "ntp_jump_debt_boot", -1)
        val stampElapsed = safeLong(p, "ntp_jump_debt_elapsed", 0)
        if (boot < 0 || stampBoot != boot || stampElapsed <= 0 ||
            elapsedNow <= stampElapsed) {
            // No verified interval to bank yet; start measuring from
            // here on this boot (a later sync still credits uptime).
            if (boot >= 0 && (stampBoot != boot || stampElapsed <= 0)) {
                p.edit().putLong("ntp_jump_debt", debt)
                    .putLong("ntp_jump_debt_elapsed", elapsedNow)
                    .putInt("ntp_jump_debt_boot", boot).apply()
            }
            return
        }
        p.edit()
            .putLong("ntp_jump_debt", maxOf(0L, debt - (elapsedNow - stampElapsed)))
            .putLong("ntp_jump_debt_elapsed", elapsedNow)
            .putInt("ntp_jump_debt_boot", boot)
            .apply()
    }

    @Synchronized
    fun checkpointSession(ctx: Context) {
        bankNtpDebtDecay(ctx)
        val p = lock(ctx)
        if (!activeFlag(p)) return
        if (rebootedSinceStart(ctx)) {
            resumeAfterReboot(ctx)
            // Still rebooted = resume declined (waiting on NTP repair);
            // the stale endElapsed must not be checkpointed as truth.
            if (rebootedSinceStart(ctx)) return
        }
        // Build 227: never checkpoint a corrupt anchor as truth —
        // repair it first (bounded), then checkpoint the result.
        repairCorruptSession(ctx)
        val endElapsed = safeLong(p, "endElapsed", 0)
        if (endElapsed <= 0) return
        val elapsedNow = SystemClock.elapsedRealtime()
        val boot = currentBootCount(ctx)
        // Throttle: at most one write a minute on the same boot.
        if (safeInt(p, "ckpt_boot", -2) == boot) {
            val since = elapsedNow - safeLong(p, "ckpt_elapsed", 0)
            if (since in 0 until 60_000L) return
        }
        val total = validSessionTotal(ctx, p)
        var remaining = (endElapsed - elapsedNow).coerceAtLeast(0)
        if (total > 0) remaining = minOf(remaining, total)
        val prevRem = safeLong(p, "ckpt_remaining", -1)
        val prevElapsed = safeLong(p, "ckpt_elapsed", 0)
        val prevBoot = safeInt(p, "ckpt_boot", -2)
        val ok = commitRetry(p) { e ->
            e.putLong("ckpt_remaining", remaining)
                .putLong("ckpt_elapsed", elapsedNow)
                .putInt("ckpt_boot", boot)
        }
        if (!ok) {
            val e = p.edit()
            if (prevRem >= 0) e.putLong("ckpt_remaining", prevRem) else e.remove("ckpt_remaining")
            e.putLong("ckpt_elapsed", prevElapsed).putInt("ckpt_boot", prevBoot).apply()
        }
    }

    /** Longest a session can ever be (startSession/extend cap): 15 days. */
    private val MAX_SESSION_MS = MAX_MIN * 60_000L

    /**
     * Build 224 (batch 2): bounded fallback when every piece of session
     * evidence (total, start/end, checkpoint) is corrupt. One hour,
     * fail-closed but never an infinite wait for NTP and never a
     * 15-day trap from a corrupt value.
     */
    private const val CORRUPT_SESSION_FALLBACK_MS = 60L * 60_000L

    /**
     * Build 224 (batch 2): the session total, validated. A corrupt
     * total (<= 0, or past the 15-day cap no real session can pass)
     * falls back to end - start when that is sane; 0 when neither is.
     */
    private fun validSessionTotal(ctx: Context, p: SharedPreferences): Long {
        val total = safeLong(p, "total", 0)
        val derived = safeLong(p, "end", 0) - safeLong(p, "start", 0)
        // Batch 3 edge: total corrupt-small while start/end agree on
        // a longer sane duration - derived wins, else the small
        // total cuts a legit lock short via the caps.
        if (derived in 10_000L..MAX_SESSION_MS &&
            (total !in 10_000L..MAX_SESSION_MS || derived > total + 120_000L)) return derived
        if (total in 10_000L..MAX_SESSION_MS) return total
        if (derived in 10_000L..MAX_SESSION_MS) return derived
        // Same boot, the elapsed anchors are exact evidence too.
        if (!rebootedSinceStart(ctx)) {
            val elapsedDiff = safeLong(p, "endElapsed", 0) - safeLong(p, "startElapsed", 0)
            if (elapsedDiff in 10_000L..MAX_SESSION_MS) return elapsedDiff
        }
        return 0L
    }

    /** Build 224: the remaining-time checkpoint, validated (-1 = none/corrupt). */
    private fun validCheckpoint(p: SharedPreferences): Long {
        val ckpt = safeLong(p, "ckpt_remaining", -1)
        return if (ckpt in 0..MAX_SESSION_MS) ckpt else -1L
    }

    /**
     * Build 227: repair corrupt session anchors, bounded both ways.
     * resumeAfterReboot already re-anchors after a reboot, but on
     * the SAME boot nothing validated the anchors: a corrupt
     * endElapsed far in the future (or startElapsed in the future,
     * or end huge with anchors zeroed) held the lock indefinitely,
     * and a corrupt endElapsed in the past / end zeroed opened it
     * at once even though the checkpoint said time remained.
     * Sane anchors (start not in the future, duration 10 s..15 d)
     * are left untouched, except the early-open case: anchors say
     * expired while a same-boot checkpoint (exact remaining at its
     * stamp) or a sane wall end says over a minute remains.
     * Insane anchors are re-anchored from the best remaining
     * evidence — checkpoint, then sane wall end, then total, then
     * the bounded 1-hour fallback — never past the 15-day cap.
     */
    @Synchronized
    private fun repairCorruptSession(ctx: Context) {
        val p = lock(ctx)
        if (!activeFlag(p)) return
        val elapsedNow = SystemClock.elapsedRealtime()
        val startElapsed = safeLong(p, "startElapsed", 0)
        val endElapsed = safeLong(p, "endElapsed", 0)
        val boot = currentBootCount(ctx)
        val anchorsSane = startElapsed in 1..elapsedNow &&
            endElapsed > startElapsed &&
            (endElapsed - startElapsed) in 1..MAX_SESSION_MS
        // Batch 3 (item 15): sane-looking anchors cross-checked
        // against total/checkpoint below; short anchors near expiry
        // are sane so the last seconds do not commit-churn.
        val ckpt = validCheckpoint(p)
        val ckptElapsed = safeLong(p, "ckpt_elapsed", 0)
        // Exact remaining implied by a same-boot checkpoint stamp.
        val ckptExpected: Long? =
            if (ckpt >= 0 && boot >= 0 && safeInt(p, "ckpt_boot", -2) == boot &&
                ckptElapsed in 1..elapsedNow)
                ckpt - (elapsedNow - ckptElapsed) else null
        val total = validSessionTotal(ctx, p)
        val wallStart = safeLong(p, "start", 0)
        val wallEnd = safeLong(p, "end", 0)
        val wallSane = wallStart > 0 && wallEnd > wallStart &&
            (wallEnd - wallStart) in 10_000L..MAX_SESSION_MS
        val wallRemaining = if (wallSane) wallEnd - realNow(ctx) else -1L
        val wallCap = when {
            total > 0 -> total
            realTimeTrusted(ctx) -> MAX_SESSION_MS
            else -> CORRUPT_SESSION_FALLBACK_MS
        }

        fun reanchor(remainingRaw: Long) {
            val remaining = remainingRaw.coerceIn(0, MAX_SESSION_MS)
            val effTotal = when {
                total > 0 -> total
                remaining > 0 -> remaining
                else -> CORRUPT_SESSION_FALLBACK_MS
            }.coerceAtMost(MAX_SESSION_MS)
            val wallBase = realNow(ctx)
            var startWall = wallBase + remaining - effTotal
            if (boot < 0) {
                // No boot count: rebootedSinceStart falls back to
                // start-vs-boot-time, so an old start would
                // re-trigger resume/repair on every check.
                val bootWall = System.currentTimeMillis() - elapsedNow
                if (startWall < bootWall) startWall = bootWall
            }
            val fStartElapsed = maxOf(1L, elapsedNow - (effTotal - remaining))
            val fLockedSince = safeBool(p, "u_locked", true) &&
                safeLong(p, "u_locked_since", 0) > 0
            commitRetry(p) { ed ->
                ed.putLong("startElapsed", fStartElapsed)
                    .putLong("endElapsed", elapsedNow + remaining)
                    .putInt("boot_count", boot)
                    .putLong("ckpt_remaining", remaining)
                    .putLong("ckpt_elapsed", elapsedNow)
                    .putInt("ckpt_boot", boot)
                    .putLong("total", effTotal)
                    .putLong("start", startWall)
                    .putLong("end", wallBase + remaining)
                if (fLockedSince) ed.putLong("u_locked_since", System.currentTimeMillis())
            }
        }

        if (anchorsSane) {
            val remNow = endElapsed - elapsedNow
            if (remNow > 0) {
                var cap = MAX_SESSION_MS
                if (total > 0) cap = minOf(cap, total)
                val exp = ckptExpected
                if (exp != null) cap = minOf(cap, exp + 120_000L)
                if (remNow <= cap) return
                // Anchor + wall agreeing corroborate each other: a
                // corrupt-small checkpoint/total must not cut it.
                if (wallSane && wallRemaining > 0 &&
                    kotlin.math.abs(wallRemaining - remNow) <= 120_000L) return
                reanchor(if (exp != null && cap == exp + 120_000L) maxOf(0L, exp) else maxOf(0L, cap))
                return
            }
            // Anchors say expired: only a checkpoint / wall end that
            // clearly disagrees proves corruption (a legit expiry
            // has both at ~0 too) — then fail closed on that proof.
            val expected = ckptExpected
            when {
                expected != null && expected > 60_000L -> reanchor(expected)
                wallRemaining > 60_000L &&
                    (expected == null || realTimeTrusted(ctx)) ->
                    reanchor(minOf(wallRemaining, wallCap))
                else -> Unit
            }
            return
        }
        val remainingRaw = when {
            ckptExpected != null -> maxOf(0L, ckptExpected)
            ckpt >= 0 -> ckpt
            wallRemaining in 1..MAX_SESSION_MS ->
                minOf(wallRemaining, wallCap)
            // Sane wall window already past, anchors corrupt: could
            // be a real expiry or a moved clock — bounded fallback,
            // never the full total re-served, never instant open.
            wallSane && total > 0 ->
                minOf(total, CORRUPT_SESSION_FALLBACK_MS)
            total > 0 -> total
            else -> CORRUPT_SESSION_FALLBACK_MS
        }
        reanchor(if (total > 0) minOf(remainingRaw, total) else remainingRaw)
    }

    /**
     * Build 193 (audit A8): re-anchor a running session to this boot
     * after a reboot, so its fate never rests on an untrusted wall
     * clock and never waits forever for NTP.
     * - Trusted NTP offset this boot (and the start was trusted):
     *   remaining = end - realNow, the exact truth.
     * - NTP off by the user's choice: remaining = end - wall clock,
     *   the clock they chose. Build 224: but never more than the
     *   checkpoint — a clock moved BACK before the reboot used to
     *   stretch end - wall past the total and restart the full
     *   duration; the checkpoint is what was really left. The wall
     *   start/end are then rewritten and start_untrusted set, so
     *   turning NTP on later cannot resurrect the stretched end.
     * - No trusted time: remaining = last checkpoint (downtime not
     *   counted). A legacy session with no checkpoint (started before
     *   build 193 and rebooted before the new build ever ran) resumes
     *   with the full duration — bounded, never infinite, and the
     *   same fail-closed direction as the old repair.
     * Build 224: a corrupt total no longer declines the resume (that
     * left needsNtpCheck true forever — an infinite NTP wait). The
     * total is validated/derived (validSessionTotal), the remaining
     * is capped by the checkpoint and the total, and with no sane
     * evidence at all a bounded 1-hour fallback re-anchors the
     * session so finalize can end it normally.
     * The wall start/end are rewritten only in the checkpoint case
     * (they rested on an untrusted clock) and start_untrusted is set,
     * so the first later NTP sync re-anchors them exactly via
     * repairSessionAfterSync's same-boot branch, preserving the
     * elapsed remaining. Returns true when it re-anchored.
     */
    @Synchronized
    fun resumeAfterReboot(ctx: Context): Boolean {
        val p = lock(ctx)
        if (!activeFlag(p)) return false
        if (!rebootedSinceStart(ctx)) return false
        val total = validSessionTotal(ctx, p)
        val ckpt = validCheckpoint(p)
        val end = safeLong(p, "end", 0)
        val ntpOn = safeBool(settings(ctx), "ntp_on", true)
        val trusted = ntpOffset(ctx) != null && !safeBool(p, "start_untrusted", false)
        // Batch 3 (item 15): a corrupt wall window (end=0, end<=start,
        // absurd duration) must not open the lock - checkpoint/total
        // fallback instead of trusting end.
        val wallStart0 = safeLong(p, "start", 0)
        val wallSane = wallStart0 > 0 && end > wallStart0 &&
            (end - wallStart0) in 10_000L..MAX_SESSION_MS
        var rewriteWall = false
        var remaining: Long = when {
            !wallSane -> {
                rewriteWall = true
                if (ckpt >= 0) ckpt else if (total > 0) total else CORRUPT_SESSION_FALLBACK_MS
            }
            trusted -> end - realNow(ctx)
            !ntpOn -> {
                val wallRemaining = end - System.currentTimeMillis()
                if (ckpt >= 0 && wallRemaining < ckpt - 120_000L) {
                    // Clock moved forward (or phone off past end):
                    // fail closed on the checkpoint, like NTP-on.
                    // Trade-off: a legit expiry while off re-serves
                    // the last checkpoint instead of opening.
                    rewriteWall = true
                    ckpt
                } else if (ckpt >= 0 && wallRemaining > ckpt) {
                    // Clock moved back: trust the checkpoint, not the
                    // stretched wall end (build 224, batch 2).
                    rewriteWall = true
                    ckpt
                } else wallRemaining
            }
            else -> {
                rewriteWall = true
                if (ckpt >= 0) ckpt
                else if (total > 0) total
                else CORRUPT_SESSION_FALLBACK_MS
            }
        }
        // Remaining can never exceed what the checkpoint / total say
        // was left, whichever clock produced the estimate above.
        if (ckpt >= 0 && !(trusted && wallSane)) remaining = minOf(remaining, ckpt)
        if (total > 0) remaining = minOf(remaining, total)
        if (total <= 0 && ckpt < 0 && remaining > CORRUPT_SESSION_FALLBACK_MS) {
            remaining = CORRUPT_SESSION_FALLBACK_MS
        }
        val capped = remaining.coerceIn(0, MAX_SESSION_MS)
        val elapsedNow = SystemClock.elapsedRealtime()
        val e = p.edit()
            .putLong("startElapsed", elapsedNow)
            .putLong("endElapsed", elapsedNow + capped)
            .putInt("boot_count", currentBootCount(ctx))
            .putLong("ckpt_remaining", capped)
            .putLong("ckpt_elapsed", elapsedNow)
            .putInt("ckpt_boot", currentBootCount(ctx))
            // Build 224: write the validated total back, so a corrupt
            // total is repaired once instead of re-judged every boot.
            .putLong("total", if (total > 0) total else capped)
        if (rewriteWall) {
            val wallBase = maxOf(System.currentTimeMillis(), safeLong(p, "real_floor", 0))
            e.putLong("end", wallBase + capped)
            // Never before this boot began: with no boot count,
            // rebootedSinceStart falls back to start-vs-boot-time,
            // and an old start would re-trigger resume forever,
            // resetting the countdown on every check.
            val bootWall = System.currentTimeMillis() - elapsedNow
            val effTotal = if (total > 0) total else capped
            e.putLong("start", maxOf(wallBase + capped - effTotal, bootWall))
            e.putBoolean("start_untrusted", true)
            // lockedTotalMs counts from u_locked_since on the wall
            // clock: re-base it so a moved clock cannot inflate it.
            if (safeBool(p, "u_locked", true) && safeLong(p, "u_locked_since", 0) > 0) {
                e.putLong("u_locked_since", System.currentTimeMillis())
            }
        }
        // Item 20: bounded retry; in-memory anchors already sane,
        // a disk failure re-derives bounded on next boot.
        val snap = HashMap<String, Any?>()
        // Rebuild by replaying through a fresh editor is not possible
        // from a spent editor, so commit the built one with retries
        // on an empty editor (whole-map rewrite heals it).
        if (!e.commit()) {
            if (!p.edit().commit()) p.edit().commit()
        }
        return true
    }

    /**
     * Build 190: first trusted sync after a session was started on
     * untrusted time (start_untrusted, recorded in startSession).
     * Such a start was max(wall, real_floor): with the clock set back
     * days and a stale floor, start/end lie in the past relative to
     * true time, so without repair this sync would jump realNow past
     * end and the lock would finish instantly (or run short by the
     * clock error). Repair, fail-closed:
     * - Same boot as the start: the elapsed anchors are exact, so
     *   only the wall start/end are re-anchored to true time,
     *   preserving the elapsed remaining to the millisecond. An
     *   already-elapsed session is left for finalize to end.
     * - Rebooted since the start: build 193 resumes from the last
     *   remaining-time checkpoint instead of restarting the full
     *   duration (audit A8); only a legacy session with no checkpoint
     *   still restarts in full. Either way the lock is extended,
     *   never shortened - the safe direction.
     * Location/either sessions are repaired the same way (their
     * duration is the 15-day cap). Raw prefs only - never isActive/
     * finalize here, which would judge the session by the unrepaired
     * end. Synchronized on Store like start/finalize; the sync
     * thread holds no NtpTime lock while calling this, and
     * startSession's own sync call is non-blocking, so no inversion.
     */
    @Synchronized
    fun repairSessionAfterSync(ctx: Context, realNow: Long) {
        val p = lock(ctx)
        if (!activeFlag(p)) return
        if (!safeBool(p, "start_untrusted", false)) return
        // Build 224 (batch 2): a corrupt total used to just clear the
        // flag and leave the session to the unrepaired end (or, after
        // a reboot, waiting on NTP). Validate/derive the total; with
        // no sane total the checkpoint bounds it, and with neither a
        // bounded 1-hour fallback re-anchors below.
        val ckpt0 = validCheckpoint(p)
        val total = validSessionTotal(ctx, p).let {
            if (it > 0) it else if (ckpt0 > 0) ckpt0 else CORRUPT_SESSION_FALLBACK_MS
        }
        val elapsedNow = SystemClock.elapsedRealtime()
        val endElapsed = safeLong(p, "endElapsed", 0)
        if (!rebootedSinceStart(ctx) && endElapsed > 0) {
            // Cap at total: if a reboot went undetected (no boot
            // count), a stale endElapsed must not extend past it.
            var remaining = (endElapsed - elapsedNow).coerceAtMost(total)
            // Batch 3 (item 15): corrupt endElapsed in the past must
            // not open the lock when a same-boot checkpoint says
            // time remains.
            val ckE = safeLong(p, "ckpt_elapsed", 0)
            if (remaining <= 60_000L && ckpt0 >= 0 &&
                safeInt(p, "ckpt_boot", -2) == currentBootCount(ctx) &&
                ckE in 1..elapsedNow) {
                val exp = ckpt0 - (elapsedNow - ckE)
                if (exp > 60_000L) remaining = minOf(exp, total)
            }
            val e = p.edit().putBoolean("start_untrusted", false)
                .putLong("total", total) // build 224: repaired total written back
            if (remaining > 0) {
                // Build 227: rewrite the elapsed anchors too — a
                // corrupt endElapsed was capped for the wall end
                // but left in place, so sessionTimeLeft still
                // judged by the corrupt anchor and could trap.
                e.putLong("end", realNow + remaining)
                    .putLong("start", realNow + remaining - total)
                    .putLong("startElapsed", elapsedNow)
                    .putLong("endElapsed", elapsedNow + remaining)
                    .putInt("boot_count", currentBootCount(ctx))
                    .putLong("ckpt_remaining", remaining)
                    .putLong("ckpt_elapsed", elapsedNow)
                    .putInt("ckpt_boot", currentBootCount(ctx))
            }
            if (!e.commit()) { if (!p.edit().commit()) p.edit().commit() }
            return
        }
        // Build 193 (audit A8): resume from the checkpoint, not from
        // the full duration. No checkpoint (legacy) = full duration.
        // Build 224: checkpoint validated, total already bounded.
        val ckpt = validCheckpoint(p)
        val remaining = if (ckpt >= 0) ckpt.coerceAtMost(total) else total
        val e = p.edit()
            .putBoolean("start_untrusted", false)
            .putLong("total", total)
            .putLong("start", realNow + remaining - total)
            .putLong("end", realNow + remaining)
            .putLong("startElapsed", elapsedNow)
            .putLong("endElapsed", elapsedNow + remaining)
            .putInt("boot_count", currentBootCount(ctx))
            .putLong("ckpt_remaining", remaining)
            .putLong("ckpt_elapsed", elapsedNow)
            .putInt("ckpt_boot", currentBootCount(ctx))
        // lockedTotalMs counts from u_locked_since on the WALL clock:
        // re-base it to the current wall time so a corrected clock
        // cannot inflate the locked total. Armed (not locked) keeps 0.
        if (safeBool(p, "u_locked", true) && safeLong(p, "u_locked_since", 0) > 0) {
            e.putLong("u_locked_since", System.currentTimeMillis())
        }
        if (!e.commit()) { if (!p.edit().commit()) p.edit().commit() }
    }

    /** Real remaining time of the running session in ms — from the elapsed
     * clock when possible (build 110+), else the NTP-corrected wall clock.
     * Every countdown display and timer must use this, NOT (end - wall
     * clock): changing the phone's clock would otherwise show 00:00:00
     * while the lock is still really on. */
    fun remainingMs(ctx: Context): Long {
        val p = lock(ctx)
        if (!activeFlag(p)) return 0
        resumeAfterReboot(ctx) // build 193: re-anchor after a reboot first
        repairCorruptSession(ctx) // build 227: bounded corrupt anchors
        val endElapsed = safeLong(p, "endElapsed", 0)
        val startElapsed = safeLong(p, "startElapsed", 0)
        if (endElapsed > 0 && startElapsed > 0 && !rebootedSinceStart(ctx)) {
            val nowElapsed = SystemClock.elapsedRealtime()
            if (nowElapsed >= startElapsed) return (endElapsed - nowElapsed).coerceAtLeast(0)
        }
        // Build 142: after a reboot with NTP on and no trusted offset yet,
        // the session is held active pending network time (see
        // sessionTimeLeft) — never show 00:00 while the lock is still on.
        // Floor the countdown at one minute until the real remaining time
        // is known again. needsNtpCheck() is exactly that held state.
        val remaining = safeLong(p, "end", 0) - realNow(ctx)
        return if (needsNtpCheck(ctx)) maxOf(remaining, 60_000L) else remaining.coerceAtLeast(0)
    }

    /**
     * True while the running session's time has not run out — measured on the
     * monotonic elapsed clock (SystemClock.elapsedRealtime), NOT the phone's
     * date/time. Changing the date/time forward can no longer end a lock
     * early: the elapsed clock never jumps when the clock is changed, and it
     * works offline (no internet needed). Falls back to the wall clock for
     * sessions started by an older build, or after a reboot (the elapsed
     * clock resets at boot, so a backwards jump means reboot). The wall
     * clock is corrected by the network time when one exists (build 111).
     * Build 142: after a reboot with NTP on and no trusted offset for this
     * boot, the session is HELD active instead of trusting the wall clock
     * (see below) — moving the clock forward past the end cannot end the
     * lock before a network-time check has run.
     */
    fun sessionTimeLeft(ctx: Context): Boolean {
        val p = lock(ctx)
        if (!activeFlag(p)) return false
        resumeAfterReboot(ctx) // build 193: re-anchor after a reboot first
        repairCorruptSession(ctx) // build 227: bounded corrupt anchors
        val endElapsed = safeLong(p, "endElapsed", 0)
        val startElapsed = safeLong(p, "startElapsed", 0)
        if (endElapsed > 0 && startElapsed > 0) {
            val nowElapsed = SystemClock.elapsedRealtime()
            if (!rebootedSinceStart(ctx) && nowElapsed >= startElapsed) return nowElapsed < endElapsed
            // Build 142: reboot since the session started. When the NTP
            // toggle is ON and no trusted network-time offset exists for
            // this boot, the wall clock cannot be trusted — the user may
            // have moved it forward past the end. Hold the session active
            // and trigger a fresh NTP sync instead of ending the lock on
            // a tampered clock. needsNtpCheck() is exactly this state
            // (active + reboot + no offset); when an offset exists,
            // realNow() below is NTP-corrected and decides. NTP OFF is
            // the user's choice: keep the old wall-clock behaviour.
            // Sessions from older builds (no elapsed anchors) also keep
            // the wall-clock fallback — no anchor to judge a reboot by.
            if (needsNtpCheck(ctx)) {
                NtpTime.sync(ctx) // guarded by its syncing flag; cheap
                return true
            }
        }
        return realNow(ctx) < safeLong(p, "end", 0)
    }

    fun isActive(ctx: Context): Boolean {
        finalizeIfExpired(ctx)
        return activeFlag(lock(ctx)) && sessionTimeLeft(ctx)
    }

    /** Records the session once when its time is over. Safe to call many times. */
    @Synchronized
    fun finalizeIfExpired(ctx: Context) {
        val p = lock(ctx)
        if (!activeFlag(p)) return
        resumeAfterReboot(ctx) // build 193: re-anchor after a reboot first
        // Build 227: repair before the NTP hold / expiry judgement —
        // corrupt anchors (zeroed startElapsed) made needsNtpCheck
        // false and sessionTimeLeft judge by a corrupt end, opening
        // the lock at once instead of holding for network time.
        repairCorruptSession(ctx)
        repairCorruptLocationSession(ctx) // batch 3 (item 16)
        val end = safeLong(p, "end", 0)
        // Build 111: after a reboot the wall clock is the fallback — but if
        // the clock was changed, it lies. Wait for the network time instead
        // of ending the lock on a possibly-tampered clock.
        if (needsNtpCheck(ctx)) {
            NtpTime.sync(ctx)
            return
        }
        if (sessionTimeLeft(ctx)) return
        val src = safeStringOr(p, "src", "manual") ?: "manual"
        val session = if (unlockMode(ctx) != UNLOCK_TIME) {
            // Build 159: a location session that never engaged (armed
            // wait, timer ran out) is not a completed lock.
            val lockedMs = lockedTotalMs(ctx).coerceIn(0, MAX_SESSION_MS)
            Session(safeLong(p, "start", end), end, lockedMs, lockedMs > 0, src)
        } else {
            // Build 224: validated total — a corrupt total must not
            // record an absurd duration into the history/focus stats.
            Session(safeLong(p, "start", end), end, validSessionTotal(ctx, p), true, src)
        }
        // Build 224 (batch 2): record + claim (active=false) in ONE
        // commit. Before, addSession committed first and the claim
        // second; dying between them left the session active and
        // expired, so the next finalize recorded it a second time.
        val claimed = addSession(ctx, session) { e ->
            e.putBoolean("active", false).putLong("lastDone", end)
            clearUnlock(e)
        }
        if (!claimed) healLockPrefs(ctx)
        Scheduler.cancelSessionEnd(ctx)
        Dnd.restore(ctx) // lock over: notifications come back
        SiteBlockService.stopIfRunning(ctx) // lock over: the site-block VPN stops
        LockWidget.refresh(ctx)
        PlaceWatcher.sync(ctx) // no session left: stop watching unless the location lock needs it
        PlaceWatcher.checkNow(ctx) // build 157: location lock takes over at once if at a place
        // Build 171: if a schedule window is running now, its lock starts
        // at once instead of being silently skipped for the day (it used
        // to be missed when another lock was running at the window start
        // and ended inside the window). Manual stop sets "suppress", so
        // stopping a schedule lock by code does not restart it.
        try { Scheduler.onAlarm(ctx) } catch (e: Exception) { }
    }

    /** The running session's unlock destination, or null for a time-only session. */
    fun unlockTarget(ctx: Context): UnlockTarget? {
        val p = lock(ctx)
        // Batch 3 (item 16): validate mode/coords without safe*
        // deleting the evidence. Invalid = null target + corrupt
        // repair (repairCorruptLocationSession), never silent
        // time-only and never a NaN/ocean target.
        val mode = p.all["u_mode"] as? String ?: return null
        if (mode != UNLOCK_LOC && mode != UNLOCK_EITHER) return null
        val latBits = p.all["u_lat"] as? Long ?: return null
        val lngBits = p.all["u_lng"] as? Long ?: return null
        val lat = Double.fromBits(latBits)
        val lng = Double.fromBits(lngBits)
        if (!lat.isFinite() || !lng.isFinite() ||
            lat !in -90.0..90.0 || lng !in -180.0..180.0) return null
        return UnlockTarget(
            lat, lng,
            safeInt(p, "u_radius", 200).coerceIn(50, 10_000),
            safeStringOr(p, "u_name", "") ?: ""
        )
    }

    /** Batch 3 (item 16): bounded repair of a corrupt location
     * session. Inconsistent u_* evidence converts to a locked time
     * session capped at 1 hour (either keeps its chosen remaining),
     * instead of a 15-day trap or an instant open. */
    @Synchronized
    fun repairCorruptLocationSession(ctx: Context) {
        val p = lock(ctx)
        if (!activeFlag(p)) return
        val modeRaw = p.all["u_mode"]
        val mode = modeRaw as? String
        val hasEvidence = p.contains("u_lat") || p.contains("u_lng") ||
            p.contains("u_rule") || p.contains("u_locked") ||
            p.contains("u_inside_start") || p.contains("u_locked_since") ||
            p.contains("u_locked_total") || p.contains("u_radius")
        if (mode == UNLOCK_TIME && !hasEvidence) return
        if (mode == null && !hasEvidence) return // plain time session
        val target = unlockTarget(ctx)
        val ruleRaw = p.all["u_rule"] as? Int
        val ruleOk = ruleRaw == PLACE_MODE_INSIDE || ruleRaw == PLACE_MODE_OUTSIDE
        val lockedRaw = p.all["u_locked"] as? Boolean
        if ((mode == UNLOCK_LOC || mode == UNLOCK_EITHER) && target != null &&
            (mode == UNLOCK_EITHER || ruleOk)) {
            // Valid session; only repair a missing/wrong-type
            // u_locked from evidence (armed: since/total are 0).
            if (lockedRaw == null && mode == UNLOCK_LOC) {
                // Armed only when since/total are explicitly 0;
                // corrupt/missing evidence fails closed to locked.
                val sinceRaw = p.all["u_locked_since"] as? Long
                val totalRaw = p.all["u_locked_total"] as? Long
                val inferred = !(sinceRaw == 0L && totalRaw == 0L)
                commitRetry(p) { it.putBoolean("u_locked", inferred) }
            }
            if (mode == UNLOCK_EITHER && p.all["u_inside_start"] !is Boolean) {
                // Start side unknown: location exit cannot be
                // trusted; keep the chosen timer only.
                convertCorruptLocation(ctx, capHour = false)
            }
            return
        }
        convertCorruptLocation(ctx, capHour = mode != UNLOCK_EITHER)
    }

    private fun convertCorruptLocation(ctx: Context, capHour: Boolean) {
        val p = lock(ctx)
        val elapsedNow = SystemClock.elapsedRealtime()
        val endElapsed = safeLong(p, "endElapsed", 0)
        val ckpt = validCheckpoint(p)
        // Checkpoint only as same-boot expected remaining, never a
        // stale full value resurrecting an expired session.
        val ckElapsed = safeLong(p, "ckpt_elapsed", 0)
        val ckExpected = if (ckpt >= 0 && currentBootCount(ctx) >= 0 &&
            safeInt(p, "ckpt_boot", -2) == currentBootCount(ctx) &&
            ckElapsed in 1..elapsedNow) ckpt - (elapsedNow - ckElapsed) else -1L
        var remaining = when {
            endElapsed > elapsedNow -> endElapsed - elapsedNow
            ckExpected > 0 -> ckExpected
            else -> CORRUPT_SESSION_FALLBACK_MS
        }
        val saneTotal = validSessionTotal(ctx, p)
        if (saneTotal > 0) remaining = minOf(remaining, saneTotal)
        if (capHour) remaining = minOf(remaining, CORRUPT_SESSION_FALLBACK_MS)
        remaining = remaining.coerceIn(0, MAX_SESSION_MS)
        val total = maxOf(remaining, 10_000L).coerceAtMost(MAX_SESSION_MS)
        val wallBase = realNow(ctx)
        commitRetry(p) { e ->
            e.putString("u_mode", UNLOCK_TIME)
            clearUnlock(e)
            e.putLong("startElapsed", maxOf(1L, elapsedNow - (total - remaining)))
                .putLong("endElapsed", elapsedNow + remaining)
                .putInt("boot_count", currentBootCount(ctx))
                .putLong("ckpt_remaining", remaining)
                .putLong("ckpt_elapsed", elapsedNow)
                .putInt("ckpt_boot", currentBootCount(ctx))
                .putLong("total", total)
                .putLong("start", wallBase + remaining - total)
                .putLong("end", wallBase + remaining)
        }
        Scheduler.armSessionEnd(ctx)
        Dnd.apply(ctx); SiteBlockService.sync(ctx)
        LockWidget.refresh(ctx)
        PlaceWatcher.sync(ctx)
        kickService(ctx)
    }

    /** Saves the picked unlock destination (for the next location lock).
     * Stored in settings, separate from the running session's target. */
    fun saveUnlockDest(ctx: Context, t: UnlockTarget?) {
        val e = settings(ctx).edit()
        if (t == null) {
            e.remove("unlock_dest").apply()
            return
        }
        val o = JSONObject()
        o.put("la", t.lat)
        o.put("lo", t.lng)
        o.put("r", t.radius)
        o.put("n", t.name)
        e.putString("unlock_dest", o.toString()).apply()
    }

    /** The running session's unlock mode: "time", "loc" or "either". */
    fun unlockMode(ctx: Context): String = safeStringOr(lock(ctx), "u_mode", UNLOCK_TIME) ?: UNLOCK_TIME

    /** Build 159: the running location session's place rule —
     * PLACE_MODE_OUTSIDE locks while outside the place (home: free at
     * home, locked away), PLACE_MODE_INSIDE locks while inside it.
     * The session follows the rule for one cycle: it may start armed
     * (given but not yet locked), engages when the rule says lock,
     * and ends the first time it opens again (user rule 2026-12-11). */
    fun sessionRule(ctx: Context): Int {
        val r = lock(ctx).all["u_rule"] as? Int
        return if (r == PLACE_MODE_INSIDE || r == PLACE_MODE_OUTSIDE) r else PLACE_MODE_OUTSIDE
    }

    /** Build 167: side of the boundary the either-lock started on. */
    fun sessionStartInside(ctx: Context): Boolean = safeBool(lock(ctx), "u_inside_start", true)

    /** Build 159: true while the running session is actually locking.
     * An armed location session (given at home, engages when away)
     * is active but not locked yet. Time sessions always lock. */
    fun sessionLocked(ctx: Context): Boolean {
        // Batch 3 (item 16): false only for a valid armed location
        // session; time/either/corrupt always lock (fail-closed).
        val p = lock(ctx)
        if ((p.all["u_mode"] as? String) != UNLOCK_LOC) return true
        if (unlockTarget(ctx) == null) return true
        val ruleRaw = p.all["u_rule"] as? Int
        if (ruleRaw != PLACE_MODE_INSIDE && ruleRaw != PLACE_MODE_OUTSIDE) return true
        return (p.all["u_locked"] as? Boolean) ?: true
    }

    fun isSessionProtecting(ctx: Context): Boolean = isActive(ctx) && sessionLocked(ctx)

    /** Total time the running location session has actually been locked. */
    fun lockedTotalMs(ctx: Context): Long {
        val p = lock(ctx)
        var total = safeLong(p, "u_locked_total", 0)
        val since = safeLong(p, "u_locked_since", 0)
        if (safeBool(p, "u_locked", true) && since > 0) {
            total += (System.currentTimeMillis() - since).coerceAtLeast(0)
        }
        return total
    }

    /** Build 159: engage/release the running location session's lock. */
    fun setSessionLocked(ctx: Context, locked: Boolean) {
        val p = lock(ctx)
        val now = System.currentTimeMillis()
        val e = p.edit().putBoolean("u_locked", locked)
        if (locked) {
            e.putLong("u_locked_since", now)
        } else {
            val since = safeLong(p, "u_locked_since", 0)
            if (since > 0) {
                e.putLong("u_locked_total", safeLong(p, "u_locked_total", 0) + (now - since).coerceAtLeast(0))
            }
            e.putLong("u_locked_since", 0)
        }
        e.apply()
    }

    /**
     * Ends the running session because the device arrived at its unlock destination.
     * Works like a time expiry (a completed session) and bypasses strict mode, because
     * arriving was the agreed unlock condition. Returns true when a session was ended.
     */
    @Synchronized
    fun finalizeByLocation(ctx: Context): Boolean {
        val p = lock(ctx)
        if (!activeFlag(p)) return false
        if (unlockTarget(ctx) == null) return false
        val now = System.currentTimeMillis()
        val start = safeLong(p, "start", now)
        val src = safeStringOr(p, "src", "manual") ?: "manual"
        // Build 159: history counts only the time actually locked —
        // an armed wait at home is not focus time.
        // Build 224: record + claim in one commit (see finalizeIfExpired).
        val claimed = addSession(ctx, Session(start, now, lockedTotalMs(ctx).coerceIn(0, MAX_SESSION_MS), true, src)) { e ->
            e.putBoolean("active", false).putLong("lastDone", now).putLong("end", now)
            clearUnlock(e)
        }
        if (!claimed) healLockPrefs(ctx)
        Scheduler.cancelSessionEnd(ctx)
        Dnd.restore(ctx) // lock over: notifications come back
        SiteBlockService.stopIfRunning(ctx) // lock over: the site-block VPN stops
        LockWidget.refresh(ctx)
        PlaceWatcher.sync(ctx) // no session left: stop watching unless the location lock needs it
        PlaceWatcher.checkNow(ctx) // build 157: location lock takes over at once if at a place
        kickService(ctx) // refresh the notification: the lock is off now
        // Build 171: schedule catch-up, same as finalizeIfExpired
        try { Scheduler.onAlarm(ctx) } catch (e: Exception) { }
        return claimed
    }

    private fun clearUnlock(e: SharedPreferences.Editor) {
        e.remove("u_mode").remove("u_lat").remove("u_lng").remove("u_radius").remove("u_name")
            .remove("u_inside_start").remove("u_need_exit")
            .remove("u_rule").remove("u_locked").remove("u_locked_since").remove("u_locked_total")
            .remove("ckpt_remaining").remove("ckpt_elapsed").remove("ckpt_boot")
    }

    fun startSession(ctx: Context, durationMs: Long, src: String): Boolean =
        startSession(ctx, durationMs, src, null, UNLOCK_TIME)

    /**
     * Starts a session. [unlock] + [mode] make it a location session: "loc" ends only
     * by the place rule (durationMs is then just the 15-day safety cap), "either" ends
     * by the rule or when the time runs out, whichever comes first. Build 159: the
     * session follows the destination place's rule ([rule]) for one cycle — it may
     * start armed ([initiallyLocked] false: given at home, engages when away) and
     * ends the first time it opens again.
     */
    @Synchronized
    fun startSession(
        ctx: Context, durationMs: Long, src: String, unlock: UnlockTarget?, mode: String,
        rule: Int = PLACE_MODE_OUTSIDE, initiallyLocked: Boolean = true,
        startInside: Boolean = true, strictOverride: Boolean? = null
    ): Boolean {
        // Build 257: Device Admin is the real uninstall wall.
        // Manual lock refuses to start without it; scheduled/
        // routine locks still start (warn below, never trap).
        if (src == "manual" && !UninstallBlock.isActive(ctx)) return false
        if (isActive(ctx)) return false
        // Build 227: isActive finalizes an expired session and its
        // schedule catch-up may start a schedule lock in the same
        // call — that new lock is then active and the check above
        // refuses. But a session finalize could not claim (held
        // for NTP, corrupt anchors) reads not-active while its
        // flag is still set; starting here would silently
        // overwrite that unfinalized session (e.g. the schedule
        // catch-up lock) with the new one. Fail closed instead:
        // an unfinalized session is never overwritten.
        if (activeFlag(lock(ctx))) return false
        // Build 157: one lock at a time (user rule) — while the location
        // lock is protecting, no session can be given on top of it. The
        // three systems (time / location / either) all block the same;
        // only one runs.
        if (isLocProtecting(ctx)) return false
        // Build 202 (audit B): validate duration/radius/coords — corrupt
        // or absurd values used to be able to trap the user for 15 days.
        val safeDuration = durationMs.coerceIn(10_000L, 15L * 24 * 3600_000L)
        if (unlock != null && mode != UNLOCK_TIME &&
            (!unlock.lat.isFinite() || !unlock.lng.isFinite() ||
             unlock.lat !in -90.0..90.0 || unlock.lng !in -180.0..180.0)) return false
        // Batch 3 (item 16): mode/rule/combo validated at start.
        if (mode != UNLOCK_TIME && mode != UNLOCK_LOC && mode != UNLOCK_EITHER) return false
        if (mode != UNLOCK_TIME && unlock == null) return false
        if (rule != PLACE_MODE_INSIDE && rule != PLACE_MODE_OUTSIDE) return false
        val effLocked = if (mode == UNLOCK_EITHER) true else initiallyLocked
        val safeUnlock = unlock?.copy(radius = unlock.radius.coerceIn(50, 10_000))
        val now = realNow(ctx)
        val st = settings(ctx)
        val started = commitRetryOnce(lock(ctx)) { e ->
          e.putBoolean("s_strict", strictOverride ?: safeBool(st, "strict", false))
            .putBoolean("s_guard", safeBool(st, "guard", true))
            .putBoolean("active", true)
            .putLong("session_gen", safeLong(lock(ctx), "session_gen", 0) + 1) // batch 4 (item 39)
            // Build 190: remember whether start/end rest on untrusted
            // time (no NTP anchor this boot; NTP off = user's chosen
            // clock, trusted). The first trusted sync then repairs
            // the session (repairSessionAfterSync) instead of letting
            // a clock set back before the lock end it early. Overwritten
            // by every start; repair only acts while active.
            .putBoolean("start_untrusted", !realTimeTrusted(ctx))
            .putLong("start", now)
            .putLong("end", now + safeDuration)
            .putLong("startElapsed", SystemClock.elapsedRealtime())
            .putLong("endElapsed", SystemClock.elapsedRealtime() + safeDuration)
            .putInt("boot_count", currentBootCount(ctx))
            .putLong("total", safeDuration)
            .putString("src", src)
            .putLong("lastDone", 0)
            // Armed-freeze ratchet snapshot: strengthening after start
            // may be reverted to these values while armed, never below.
            .putBoolean("snap_site_on", safeBool(st, "site_on", false))
            .putBoolean("snap_site_url_on", safeBool(st, "site_url_on", false))
            .putBoolean("snap_site_kw_on", safeBool(st, "site_kw_on", true))
            .putString("snap_dl_limits", safeStringOr(st, "dl_limits", "{}"))
            .putString("snap_uninstall", safeStringOr(st, "uninstall_protect_apps", ""))
        if (safeUnlock != null && mode != UNLOCK_TIME) {
            e.putString("u_mode", mode)
                .putLong("u_lat", safeUnlock.lat.toRawBits())
                .putLong("u_lng", safeUnlock.lng.toRawBits())
                .putInt("u_radius", safeUnlock.radius)
                .putString("u_name", safeUnlock.name)
                .putInt("u_rule", rule)
                .putBoolean("u_inside_start", startInside)
                .putBoolean("u_locked", effLocked)
                .putLong("u_locked_since", if (effLocked) now else 0)
                .putLong("u_locked_total", 0)
        } else {
            clearUnlock(e)
        }
        // Batch 3 (item 15): checkpoint written AFTER clearUnlock -
        // before, time-only starts deleted their own checkpoint.
        e.putLong("ckpt_remaining", safeDuration)
            .putLong("ckpt_elapsed", SystemClock.elapsedRealtime())
            .putInt("ckpt_boot", currentBootCount(ctx))
        }
        if (!started) {
            // Item 20: disk write failed - roll memory back, claim
            // nothing. Schedule/routine callers retry on their ticks.
            val rb = lock(ctx).edit().putBoolean("active", false)
                .putLong("end", 0).putLong("total", 0)
            clearUnlock(rb)
            rb.apply()
            return false
        }
        Scheduler.armSessionEnd(ctx)
        // Build 149: warn when network time is off — the lock then rests on
        // the wall clock and moving it forward can end the lock early. Warn
        // only; the lock still starts. Posted to the main thread because
        // startSession is also called from scheduled/routine starts.
        // Build 245: warn when the device-admin uninstall block is
        // off - without it, a fast launcher long-press uninstall
        // during the lock rests only on the accessibility race.
        // Warn only; the lock still starts.
        if (!UninstallBlock.isActive(ctx)) {
            val warnAdmin = L.t(
                "Uninstall block (device admin) is OFF — turn it on in Settings so PowerLock cannot be uninstalled during a lock.",
                "আনইনস্টল ব্লক (ডিভাইস অ্যাডমিন) বন্ধ — Settings থেকে চালু করুন, নাহলে লক চলাকালীন PowerLock আনইনস্টল করা যেতে পারে।"
            )
            Handler(Looper.getMainLooper()).post {
                try { Toast.makeText(ctx, warnAdmin, Toast.LENGTH_LONG).show() } catch (_: Exception) {}
                // Build 256: prominent high-priority notification too -
                // a toast alone is easy to miss, and without Device
                // Admin the uninstall wall is only the cover.
                try {
                    val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
                    nm.createNotificationChannel(
                        android.app.NotificationChannel("powerlock_alert", L.t("Boundary alerts", "সীমানা সতর্কতা"), android.app.NotificationManager.IMPORTANCE_HIGH)
                    )
                    val nb = android.app.Notification.Builder(ctx, "powerlock_alert")
                        .setSmallIcon(android.R.drawable.ic_dialog_alert)
                        .setContentTitle(L.t("Uninstall block is OFF", "আনইনস্টল ব্লক বন্ধ"))
                        .setContentText(warnAdmin)
                        .setStyle(android.app.Notification.BigTextStyle().bigText(warnAdmin))
                        .setAutoCancel(true)
                    nm.notify(78, nb.build())
                } catch (_: Exception) {}
            }
        }
        if (!safeBool(st, "ntp_on", true)) {
            val warn = L.t(
                "Network time check is OFF — this lock relies on the phone clock; moving the clock forward can end it early.",
                "নেটওয়ার্ক সময় যাচাই বন্ধ — এই লক ফোনের ঘড়ির ওপর চলবে; ঘড়ি এগিয়ে দিলে লক আগেই শেষ হয়ে যাবে।"
            )
            Handler(Looper.getMainLooper()).post {
                try { Toast.makeText(ctx, warn, Toast.LENGTH_LONG).show() } catch (_: Exception) {}
            }
        }
        NtpTime.sync(ctx) // fresh network-time offset for this lock (build 111)
        // Build 159: an armed session is not locking yet — DND, focus
        // sound and the site VPN start when the lock engages, not now.
        if (safeUnlock == null || effLocked) {
            Dnd.apply(ctx) // lock started: silence notifications if the user wants it
            SiteBlockService.sync(ctx) // lock started: start the site-block VPN, if enabled
        }
        LockWidget.refresh(ctx)
        kickService(ctx)
        return true
    }

    /** True while a running session was started in strict mode (no early stop). */
    fun isStrict(ctx: Context): Boolean = isActive(ctx) && safeBool(lock(ctx), "s_strict", false)

    /** Session-start snapshot of a site toggle; null for old sessions. */
    fun armedSnapshotBool(ctx: Context, pref: String): Boolean? {
        val p = lock(ctx)
        val k = "snap_" + pref
        return if (p.contains(k)) safeBool(p, k, false) else null
    }

    /** Session-start daily limit for [pkg] (0 = none); null = no snapshot. */
    fun armedSnapshotLimit(ctx: Context, pkg: String): Int? {
        val raw = safeString(lock(ctx), "snap_dl_limits", null) ?: return null
        return try { JSONObject(raw).optInt(pkg, 0) } catch (_: Exception) { null }
    }

    /** Session-start uninstall-protect set (empty for old sessions:
     * removal then stays frozen by the protecting check; armed old
     * sessions simply allow reverting additions). */
    fun armedSnapshotUninstall(ctx: Context): Set<String> {
        val s = safeStringOr(lock(ctx), "snap_uninstall", "") ?: ""
        return s.split(",").filter { it.isNotEmpty() }.toSet()
    }

    /** True when the running session was started by the location lock (only those may be auto-stopped). */
    fun isLocationSession(ctx: Context): Boolean =
        isActive(ctx) && (safeStringOr(lock(ctx), "src", "manual") ?: "manual") == "location"

    /**
     * Location protection: the power menu is blocked while at a saved place, without any Home
     * session. The single location switch controls it — the main lock does not need to be on.
     */
    fun setLocProtecting(ctx: Context, on: Boolean) {
        val p = lock(ctx)
        val was = safeBool(p, "loc_protecting", false)
        val e = p.edit().putBoolean("loc_protecting", on)
        // Build 155: remember when location protection began, so Home can
        // show how long the lock has been running (count-up, the timer's
        // countdown in reverse).
        if (on && !was) e.putLong("loc_since", System.currentTimeMillis())
        if (!on) e.remove("loc_since")
        if (!e.commit()) { if (!p.edit().commit()) p.edit().commit() }
    }

    fun isLocProtecting(ctx: Context): Boolean = safeBool(lock(ctx), "loc_protecting", false)

    /** When location protection began (0 = unknown / not protecting). */
    fun locProtectingSince(ctx: Context): Long = safeLong(lock(ctx), "loc_since", 0)

    /**
     * [force] is only for the location lock: leaving/arriving ends the session even in strict
     * mode, because the lock follows presence. The manual Stop button never passes force.
     */
    /** Batch 4 (item 39): generation of the current session, captured
     * when a Stop/Extend dialog opens and re-checked when confirmed.
     * Incremented ONLY by startSession (never cleared), so extend,
     * location engage and repair re-anchors keep the same generation
     * while any NEW session (schedule/routine/manual after the old
     * one ended) differs. Legacy sessions read 0; the next start
     * writes 1, so a pre-update dialog mismatches - correct. */
    fun sessionIdentity(ctx: Context): String =
        safeLong(lock(ctx), "session_gen", 0).toString()

    @Synchronized
    fun stopSession(ctx: Context, force: Boolean = false, expectedIdentity: String? = null): Boolean {
        // Batch 4 (item 39): a dialog opened for an earlier session
        // must never stop the session running now.
        if (expectedIdentity != null && sessionIdentity(ctx) != expectedIdentity) return false
        // Build 227: identity guard. isActive finalizes an expired
        // session and schedule catch-up may start a NEW schedule
        // lock inside that call; without this, the stop aimed at
        // the old session then stopped (and suppressed) the new
        // schedule lock it never meant to touch. A repair/resume
        // re-anchor can also change the identity once — the stop
        // is refused that once and works on the next press.
        val before = lock(ctx)
        val beforeStart = safeLong(before, "start", 0)
        val beforeStartElapsed = safeLong(before, "startElapsed", 0)
        val beforeSrc = safeStringOr(before, "src", "manual") ?: "manual"
        if (!isActive(ctx)) return false
        val after = lock(ctx)
        if (safeLong(after, "start", 0) != beforeStart ||
            safeLong(after, "startElapsed", 0) != beforeStartElapsed ||
            (safeStringOr(after, "src", "manual") ?: "manual") != beforeSrc) return false
        if (expectedIdentity != null && sessionIdentity(ctx) != expectedIdentity) return false
        if (!force && safeBool(lock(ctx), "s_strict", false)) return false
        val p = lock(ctx)
        val now = System.currentTimeMillis()
        val start = safeLong(p, "start", now)
        val src = safeStringOr(p, "src", "manual") ?: "manual"
        val durMs = (if (unlockMode(ctx) != UNLOCK_TIME) lockedTotalMs(ctx) else now - start)
            .coerceIn(0, MAX_SESSION_MS) // build 224: a moved clock cannot record a negative/absurd duration
        // Build 220 (serious batch 3): suppress the schedule window
        // ONLY when the stopped session was itself started by the
        // schedule. Before, stopping ANY session (manual, routine,
        // location) inside a schedule window suppressed that window,
        // so the scheduled lock silently never started that day.
        // Batch 3 (item 18): suppress only from a trusted schedule
        // session - an untrusted-clock fake window must not poison
        // the real window's suppress.
        val w = if (src == "schedule")
            Scheduler.activeWindowEnd(ctx, realNow(ctx)) else null
        val suppressTrusted = realTimeTrusted(ctx) &&
            safeBool(settings(ctx), "ntp_on", true) &&
            !safeBool(p, "start_untrusted", false)
        // Build 224: record + claim in one commit (see finalizeIfExpired);
        // a stopped lock must not return after power loss (build 202).
        val claimed = addSession(ctx, Session(start, now, durMs, false, src)) { e ->
            e.putBoolean("active", false).putLong("end", now)
            if (w != null) {
                e.putLong("suppress", w)
                e.putString("suppress_basis", if (suppressTrusted) "trusted" else "wall")
            }
            clearUnlock(e)
        }
        if (!claimed) healLockPrefs(ctx)
        Scheduler.cancelSessionEnd(ctx)
        Dnd.restore(ctx) // lock over: notifications come back
        SiteBlockService.stopIfRunning(ctx) // lock over: the site-block VPN stops
        LockWidget.refresh(ctx)
        PlaceWatcher.sync(ctx) // no session left: stop watching unless the location lock needs it
        PlaceWatcher.checkNow(ctx) // build 157: location lock takes over at once if at a place
        kickService(ctx)
        return claimed
    }

    fun kickService(ctx: Context) {
        try {
            ctx.startForegroundService(Intent(ctx, KeepAliveService::class.java))
            lock(ctx).edit().remove("svc_start_fail").apply()
        } catch (e: Exception) {
            // Build 202 (audit B): background FGS start can be refused on
            // Android 12+. Record it so the UI can warn, and fall back to
            // the alarm-clock restart, which the system lets start the
            // service from the background.
            try {
                lock(ctx).edit().putLong("svc_start_fail", System.currentTimeMillis()).apply()
                KeepAliveService.restartSoon(ctx, 1000)
            } catch (e2: Exception) {
            }
        }
    }

    /** When the last background service start was refused (0 = fine). */
    fun serviceStartFailAt(ctx: Context): Long = safeLong(lock(ctx), "svc_start_fail", 0)

    // ----- route (30 days) + entry/exit history (30 days) -----

    fun locData(ctx: Context): SharedPreferences = ctx.getSharedPreferences("locdata", Context.MODE_PRIVATE)

    private fun todayKey(): String {
        val c = Calendar.getInstance()
        return String.format(Locale.US, "%04d%02d%02d", c.get(Calendar.YEAR), c.get(Calendar.MONTH) + 1, c.get(Calendar.DAY_OF_MONTH))
    }


    /** Build 216 (audit C): day key from anchored real time, so moving
     * the phone clock cannot shift statistics/streak/today. Same value
     * as [dayKey] when the clock is honest. */
    fun dayKey(ctx: Context, daysAgo: Int): String = realDayKey(ctx, daysAgo)

    /** Day key ("yyyyMMdd") for an arbitrary timestamp. */
    fun dayKeyFor(ms: Long): String {
        val c = Calendar.getInstance()
        c.timeInMillis = ms
        return String.format(Locale.US, "%04d%02d%02d", c.get(Calendar.YEAR), c.get(Calendar.MONTH) + 1, c.get(Calendar.DAY_OF_MONTH))
    }

    /** Stored day keys, newest first (max 30). */
    fun routeDays(ctx: Context): List<String> {
        val out = ArrayList<String>()
        var raw: String? = null
        try {
            raw = safeStringOr(locData(ctx), "route_days", "[]")
            val arr = JSONArray(raw ?: "[]")
            var droppedEntry = false
            for (i in 0 until arr.length()) try { out.add(arr.getString(i)) } catch (_: Exception) { droppedEntry = true }
            if (droppedEntry) backupCorruptJson(locData(ctx), "route_days", raw)
        } catch (e: Exception) {
            backupCorruptJson(locData(ctx), "route_days", raw)
        }
        return out
    }

    /** Points recorded on one day ("yyyyMMdd"). */
    fun routeForDay(ctx: Context, day: String): List<RoutePoint> {
        val out = ArrayList<RoutePoint>()
        var raw: String? = null
        var srcKey = "route_$day"
        try {
            // one-time fallback: the first version kept only today under "route"
            raw = safeString(locData(ctx), srcKey, null)
            if (raw == null && day == todayKey()) {
                srcKey = "route"
                raw = safeString(locData(ctx), "route", null)
            }
            if (raw == null) return out
            val arr = JSONArray(raw)
            var droppedEntry = false
            for (i in 0 until arr.length()) {
                try {
                    val o = arr.getJSONObject(i)
                    out.add(RoutePoint(o.getDouble("la"), o.getDouble("lo"), o.getLong("t")))
                } catch (_: Exception) { droppedEntry = true; continue }
            }
            if (droppedEntry) backupCorruptJson(locData(ctx), srcKey, raw)
        } catch (e: Exception) {
            backupCorruptJson(locData(ctx), srcKey, raw)
        }
        return out
    }

    /** Points recorded today. */
    fun todayRoute(ctx: Context): List<RoutePoint> = routeForDay(ctx, realDayKey(ctx, 0))

    /** Distance of one day's route, in metres. */
    fun distanceForDay(ctx: Context, day: String): Float {
        var total = 0f
        val pts = routeForDay(ctx, day)
        for (i in 1 until pts.size) {
            // Build 175: a long time gap means recording was off (no
            // lock) - the straight line across it is not travelled route
            if (pts[i].t - pts[i - 1].t > 10 * 60_000L || pts[i].t < pts[i - 1].t) continue
            val res = FloatArray(1)
            android.location.Location.distanceBetween(pts[i - 1].lat, pts[i - 1].lng, pts[i].lat, pts[i].lng, res)
            total += res[0]
        }
        return total
    }

    /** Total distance walked/driven today, in metres. */
    fun todayDistanceM(ctx: Context): Float = distanceForDay(ctx, realDayKey(ctx, 0))

    /** Total distance of all stored days (up to 30), in metres. */
    fun monthDistanceM(ctx: Context): Float {
        var total = 0f
        for (day in routeDays(ctx)) total += distanceForDay(ctx, day)
        return total
    }

    /** Record a point (at most one per 20 m / 60 s, max 2000 points a day, kept 30 days). */
    fun addRoutePoint(ctx: Context, lat: Double, lng: Double) {
        try {
            val p = locData(ctx)
            val now = realNow(ctx)
            val day = dayKeyFor(now)
            val pts = routeForDay(ctx, day).toMutableList()
            val last = pts.lastOrNull()
            if (last != null) {
                val res = FloatArray(1)
                android.location.Location.distanceBetween(last.lat, last.lng, lat, lng, res)
                if (res[0] < 20f && now - last.t < 60_000L) return
            }
            pts.add(RoutePoint(lat, lng, now))
            while (pts.size > 2000) pts.removeAt(0)
            val arr = JSONArray()
            for (pt in pts) {
                val o = JSONObject()
                o.put("la", pt.lat)
                o.put("lo", pt.lng)
                o.put("t", pt.t)
                arr.put(o)
            }
            val e = p.edit().putString("route_$day", arr.toString())
            // keep the day index (newest first, max 30) and drop older days
            val days = ArrayList<String>()
            days.add(day)
            for (d in routeDays(ctx)) if (d != day) days.add(d)
            val kept = days.take(30)
            for (d in days.drop(30)) e.remove("route_$d")
            val daysArr = JSONArray()
            for (d in kept) daysArr.put(d)
            e.putString("route_days", daysArr.toString())
            e.apply()
        } catch (e: Exception) {
        }
    }

    /** Entry/exit events, newest first (max 500, kept 30 days). outTime 0 means still inside. */
    fun placeEvents(ctx: Context): List<PlaceEvent> {
        val out = ArrayList<PlaceEvent>()
        var raw: String? = null
        try {
            raw = safeStringOr(locData(ctx), "events", "[]")
            val arr = JSONArray(raw ?: "[]")
            var droppedEntry = false
            for (i in 0 until arr.length()) {
                // Build 176: one corrupt entry must not drop the rest
                try {
                    val o = arr.getJSONObject(i)
                    out.add(PlaceEvent(o.getLong("id"), o.getString("n"), o.getLong("in"), o.optLong("out", 0)))
                } catch (_: Exception) { droppedEntry = true; continue }
            }
            if (droppedEntry) backupCorruptJson(locData(ctx), "events", raw)
        } catch (e: Exception) {
            backupCorruptJson(locData(ctx), "events", raw)
        }
        return out
    }

    private fun saveEvents(ctx: Context, list: List<PlaceEvent>) {
        // drop closed events older than 30 days; an open visit is always kept
        val cutoff = System.currentTimeMillis() - 30L * 24 * 60 * 60 * 1000
        val kept = list.filter { it.outTime == 0L || it.inTime > cutoff }.take(500)
        val arr = JSONArray()
        for (e in kept) {
            val o = JSONObject()
            o.put("id", e.placeId)
            o.put("n", e.name)
            o.put("in", e.inTime)
            o.put("out", e.outTime)
            arr.put(o)
        }
        locData(ctx).edit().putString("events", arr.toString()).apply()
    }

    /** A place was entered: open a new event (only if none is open for it). */
    fun recordEnter(ctx: Context, pl: Place) {
        val list = placeEvents(ctx).toMutableList()
        if (list.any { it.placeId == pl.id && it.outTime == 0L }) return
        list.add(0, PlaceEvent(pl.id, pl.name, System.currentTimeMillis(), 0))
        saveEvents(ctx, list)
    }

    /** A place was left: close the open event for it. */
    fun recordExit(ctx: Context, pl: Place) {
        val list = placeEvents(ctx).toMutableList()
        val idx = list.indexOfFirst { it.placeId == pl.id && it.outTime == 0L }
        if (idx < 0) return
        list[idx] = list[idx].copy(outTime = System.currentTimeMillis())
        saveEvents(ctx, list)
    }

    fun clearEvents(ctx: Context) {
        locData(ctx).edit().remove("events").apply()
    }

    // ----- sessions -----

    fun sessions(ctx: Context): List<Session> {
        val out = ArrayList<Session>()
        var raw: String? = null
        try {
            raw = safeStringOr(lock(ctx), "sessions", "[]")
            val arr = JSONArray(raw ?: "[]")
            var droppedEntry = false
            for (i in 0 until arr.length()) {
                // Build 176: one corrupt entry must not drop the rest
                try {
                    val o = arr.getJSONObject(i)
                    out.add(Session(o.getLong("s"), o.getLong("e"), o.getLong("d"), o.getBoolean("ok"), o.optString("src", "manual")))
                } catch (_: Exception) { droppedEntry = true; continue }
            }
            if (droppedEntry) backupCorruptJson(lock(ctx), "sessions", raw)
        } catch (e: Exception) {
            backupCorruptJson(lock(ctx), "sessions", raw)
        }
        return out
    }

    // Build 215 (audit C): synchronized + commit - completed_total/sessions
    // are read-modify-write and can be reached from service + UI threads.
    // Build 224 (batch 2): atomic finalize. The caller's claim
    // (active=false, lastDone/end, clearUnlock, suppress) is applied
    // to the SAME editor as the session record, focus totals and
    // summary, so one commit either records-and-claims or neither —
    // dying mid-finalize can no longer leave an active expired
    // session that a second finalize records again. As a second
    // line, an identical last record (same start/end/dur/ok/src to
    // the millisecond — no real sequential session can match) is
    // treated as already recorded: the claim still applies, but the
    // record, counters and side effects do not run twice.
    @Synchronized
    private fun addSession(
        ctx: Context, s: Session,
        claim: ((SharedPreferences.Editor) -> Unit)? = null
    ): Boolean {
        val list = sessions(ctx).toMutableList()
        val duplicate = list.lastOrNull() == s
        if (!duplicate) list.add(s)
        val trimmed = if (list.size > 500) list.subList(list.size - 500, list.size) else list
        val arr = JSONArray()
        for (x in trimmed) {
            val o = JSONObject()
            o.put("s", x.start)
            o.put("e", x.end)
            o.put("d", x.dur)
            o.put("ok", x.ok)
            o.put("src", x.src)
            arr.put(o)
        }
        val ok = commitRetryOnce(lock(ctx)) { le ->
        if (!duplicate) {
            le.putString("sessions", arr.toString())
            // Build 176: lifetime completed count - the 500-session trim
            // must not rewind garden/wheel progress
            if (s.ok) {
                val cur = if (lock(ctx).contains("completed_total")) safeInt(lock(ctx), "completed_total", 0)
                else list.count { it.ok } - 1
                le.putInt("completed_total", cur + 1)
                recordFocus(ctx, s, le) // build 224: same commit
                saveSessionSummary(ctx, s, le) // build 224: same commit
            }
        }
        claim?.invoke(le)
        }
        if (ok && !duplicate && s.ok) Badges.check(ctx)
        if (ok && !duplicate && s.ok) Garden.onLockCompleted(ctx)
        return ok
    }

    /** The last completed lock's summary (duration + blocks fired in its window),
     * shown once as a dialog and kept as a line on Home. Build 224:
     * written into the finalize editor so it commits with the record. */
    private fun saveSessionSummary(ctx: Context, s: Session, e: SharedPreferences.Editor) {
        try {
            val blocks = Extra.attempts(ctx).count { it.first >= s.start && it.first <= s.end }
            val o = JSONObject()
            o.put("d", s.dur)
            o.put("b", blocks)
            o.put("e", s.end)
            e.putString("last_summary", o.toString()).putBoolean("sum_pending", true)
        } catch (ex: Exception) {
        }
    }

    fun lastSummary(ctx: Context): SessionSummary? {
        return try {
            val raw = safeString(lock(ctx), "last_summary", null) ?: return null
            val o = JSONObject(raw)
            SessionSummary(o.getLong("d"), o.getInt("b"), o.getLong("e"))
        } catch (e: Exception) {
            backupCorruptJson(lock(ctx), "last_summary", rawPrefValue(lock(ctx), "last_summary"))
            null
        }
    }

    /** True when a fresh summary is waiting to be shown as a dialog. */
    fun summaryPending(ctx: Context): Boolean = safeBool(lock(ctx), "sum_pending", false)

    fun clearSummaryPending(ctx: Context) {
        lock(ctx).edit().putBoolean("sum_pending", false).apply()
    }

    /** A completed lock counts toward the streak + focus totals (date-keyed, kept 90 days).
     * Build 224: written into the finalize editor, one commit with the record. */
    @Synchronized
    private fun recordFocus(ctx: Context, s: Session, e: SharedPreferences.Editor) {
        try {
            val p = lock(ctx)
            val min = (s.dur / 60000L).toInt().coerceAtLeast(1)
            // Build 198 (audit A5): corrupt focus_days used to throw
            // here on every completed lock, freezing the streak
            // forever. Back it up and start fresh so recording resumes.
            val obj = try {
                JSONObject(safeString(p, "focus_days", "{}") ?: "{}")
            } catch (e: Exception) {
                // No backup slot = do not overwrite the only copy.
                if (!backupCorruptJson(p, "focus_days", rawPrefValue(p, "focus_days"))) return
                JSONObject()
            }
            // Build 172: a lock crossing midnight splits its minutes
            // across the two days instead of dumping them all on the
            // end day (streak/last-7 now match when the time was spent)
            var remainingMin = min
            var cursor = s.end - s.dur
            var guard = 0
            while (remainingMin > 0 && guard < 16) {
                guard++
                val dayEnd = dayStart(cursor, 1)
                val minsThisDay = ((minOf(dayEnd, s.end) - cursor) / 60000L).toInt()
                val put = if (dayEnd >= s.end) remainingMin else minsThisDay.coerceIn(0, remainingMin)
                if (put > 0) {
                    val day = dayKeyFor(cursor)
                    obj.put(day, obj.optInt(day, 0) + put)
                    remainingMin -= put
                }
                if (dayEnd >= s.end) break
                cursor = dayEnd
            }
            if (remainingMin > 0) {
                val day = dayKeyFor(s.end)
                obj.put(day, obj.optInt(day, 0) + remainingMin)
            }
            val keep = (0 until 90).map { dayKey(ctx, it) }.toSet() // build 216: real-time days
            val keys = obj.keys()
            val drop = ArrayList<String>()
            while (keys.hasNext()) {
                val k = keys.next()
                if (k !in keep) drop.add(k)
            }
            for (k in drop) obj.remove(k)
            e.putString("focus_days", obj.toString())
                .putLong("focus_total_min", safeLong(p, "focus_total_min", 0) + min)
        } catch (e: Exception) {
        }
    }

    /** Streak (consecutive days with a completed lock, ending today or yesterday),
     * total focus minutes, completed locks, and focus minutes for the last 7 days
     * (oldest first). */
    fun focusStats(ctx: Context): FocusStats {
        val p = lock(ctx)
        // one-time backfill: older builds recorded sessions but no focus store
        if (!p.contains("focus_days")) {
            try {
                val all = sessions(ctx)
                val obj = JSONObject()
                var total = 0L
                for (s in all) {
                    if (!s.ok) continue
                    val day = dayKeyFor(s.end)
                    val min = (s.dur / 60000L).toInt().coerceAtLeast(1)
                    obj.put(day, obj.optInt(day, 0) + min)
                    total += min
                }
                p.edit().putString("focus_days", obj.toString()).putLong("focus_total_min", total).apply()
            } catch (e: Exception) {
                if (backupCorruptJson(p, "focus_days", rawPrefValue(p, "focus_days")))
                    p.edit().putString("focus_days", "{}").apply()
            }
        }
        val obj = try {
            JSONObject(safeString(p, "focus_days", "{}") ?: "{}")
        } catch (e: Exception) {
            // Build 198 (audit A5): reset after backup so the next
            // recordFocus writes into a clean store instead of
            // throwing on the same corrupt value forever.
            if (backupCorruptJson(p, "focus_days", rawPrefValue(p, "focus_days")))
                p.edit().putString("focus_days", "{}").apply()
            JSONObject()
        }
        fun hasDay(daysAgo: Int) = obj.optInt(dayKey(ctx, daysAgo), 0) > 0 // build 216
        var streak = 0
        if (hasDay(0) || hasDay(1)) {
            var i = if (hasDay(0)) 0 else 1
            while (hasDay(i)) {
                streak++
                i++
            }
        }
        val last7 = (6 downTo 0).map { obj.optInt(dayKey(ctx, it), 0) } // build 216
        val completedTotal = if (p.contains("completed_total")) safeInt(p, "completed_total", 0)
        else sessions(ctx).count { it.ok }
        return FocusStats(streak, safeLong(p, "focus_total_min", 0), completedTotal, last7)
    }

    /** Focus minutes per day key (a day counts when a lock completed on it). */
    fun focusDayMap(ctx: Context): Map<String, Int> {
        val p = lock(ctx)
        if (!p.contains("focus_days")) focusStats(ctx) // one-time backfill, then cheap reads
        val out = HashMap<String, Int>()
        try {
            val obj = JSONObject(safeString(p, "focus_days", "{}") ?: "{}")
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                out[k] = obj.optInt(k, 0)
            }
        } catch (e: Exception) {
            if (backupCorruptJson(p, "focus_days", rawPrefValue(p, "focus_days")))
                p.edit().putString("focus_days", "{}").apply() // build 198: repair, see focusStats
        }
        return out
    }

    /** Lifetime block count (the attempts list is capped at 1000): seeded once from the list. */
    fun totalBlocks(ctx: Context): Long {
        val p = lock(ctx)
        // Build 215 (audit C): seed under the same monitor logAttempt
        // increments with, so a first log cannot be overwritten by the seed.
        synchronized(Extra) {
            if (!p.contains("blocks_total")) {
                p.edit().putLong("blocks_total", Extra.attempts(ctx).size.toLong()).commit()
            }
            return safeLong(p, "blocks_total", 0)
        }
    }

    fun dayStart(ms: Long, offsetDays: Int): Long {
        val c = Calendar.getInstance()
        c.timeInMillis = ms
        c.set(Calendar.HOUR_OF_DAY, 0)
        c.set(Calendar.MINUTE, 0)
        c.set(Calendar.SECOND, 0)
        c.set(Calendar.MILLISECOND, 0)
        c.add(Calendar.DAY_OF_YEAR, offsetDays)
        return c.timeInMillis
    }

    fun monthStart(ms: Long): Long {
        val c = Calendar.getInstance()
        c.timeInMillis = ms
        c.set(Calendar.DAY_OF_MONTH, 1)
        c.set(Calendar.HOUR_OF_DAY, 0)
        c.set(Calendar.MINUTE, 0)
        c.set(Calendar.SECOND, 0)
        c.set(Calendar.MILLISECOND, 0)
        return c.timeInMillis
    }

    fun sumRange(list: List<Session>, from: Long, to: Long): Long {
        var total = 0L
        for (s in list) {
            // Build 176: stopped-early sessions are not focus time
            if (s.ok && s.start >= from && s.start < to) total += s.dur
        }
        return total
    }

    // ----- schedules -----

    fun schedules(ctx: Context): List<Schedule> {
        val out = ArrayList<Schedule>()
        val raw = safeStringOr(settings(ctx), "schedules", "[]")
        try {
            val arr = JSONArray(raw)
            var droppedEntry = false
            for (i in 0 until arr.length()) {
                try {
                    val o = arr.getJSONObject(i)
                    val s = Schedule(o.getLong("id"), o.getInt("d"), o.getInt("s"), o.getInt("e"), o.getBoolean("on"))
                    // Build 224: corrupt values are skipped, never
                    // widened into a full-day / every-day lock.
                    if (isValidSchedule(s)) out.add(s)
                    else { droppedEntry = true }
                } catch (_: Exception) { droppedEntry = true; continue }
            }
            if (droppedEntry) backupCorruptJson(settings(ctx), "schedules", raw)
        } catch (e: Exception) {
            backupCorruptJson(settings(ctx), "schedules", raw)
        }
        return out
    }

    /**
     * Saves schedules. While a session is active (armed or protecting)
     * or location protection runs, existing schedules are frozen:
     * deleting, disabling or editing one would weaken a FUTURE lock
     * from inside a running one, so the whole save is refused (false).
     * Adding a schedule and enabling a disabled one (strengthening)
     * stay allowed. Callers toast + refresh on false.
     */
    // Build 227: @Synchronized on the Store monitor, the same one
    // startSession/stopSession/finalize hold. Before, the freeze
    // check and the write were not atomic: a lock could start
    // between "not active" and the write, and the weakened
    // schedules landed inside the running lock.
    @Synchronized
    fun saveSchedules(ctx: Context, list: List<Schedule>): Boolean {
        // Build 224: never persist a corrupt schedule (see isValidSchedule).
        var clean = list.filter { isValidSchedule(it) }
        if (isActive(ctx) || isLocProtecting(ctx)) {
            val old = schedules(ctx)
            // Build 227: multiset match, not firstOrNull by id. With
            // duplicate ids (same-millisecond creation or corrupt
            // data) firstOrNull let one matching copy vouch for
            // every old schedule sharing the id, so a duplicate
            // window could be deleted/edited/disabled under freeze.
            // Each old schedule must consume a distinct new entry
            // with the same id and window, not disabled if it was on.
            val remaining = clean.toMutableList()
            for (o in old) {
                val idx = remaining.indexOfFirst {
                    it.id == o.id && it.days == o.days &&
                        it.startMin == o.startMin && it.endMin == o.endMin &&
                        (!o.enabled || it.enabled)
                }
                if (idx < 0) return false // deleted, edited or disabled
                remaining.removeAt(idx)
            }
            // Extras are additions (strengthening). They must not
            // reuse an existing id or duplicate each other: a
            // same-id decoy makes later edit/delete/toggle by id
            // ambiguous and can mask a weakening.
            val oldIds = old.map { it.id }.toSet()
            if (remaining.any { it.id in oldIds }) return false
            if (remaining.map { it.id }.distinct().size != remaining.size) return false
        } else {
            // Not frozen: give later duplicate ids fresh ids instead
            // of persisting the ambiguity. Windows are preserved;
            // only the identity is repaired.
            val seen = HashSet<Long>()
            var nextId = maxOf(
                clean.maxOfOrNull { it.id } ?: 0L,
                System.currentTimeMillis()
            )
            clean = clean.map {
                if (seen.add(it.id)) it else {
                    var fresh = nextId + 1
                    while (!seen.add(fresh)) fresh++
                    nextId = fresh
                    it.copy(id = fresh)
                }
            }
        }
        val arr = JSONArray()
        for (x in clean) {
            val o = JSONObject()
            o.put("id", x.id)
            o.put("d", x.days)
            o.put("s", x.startMin)
            o.put("e", x.endMin)
            o.put("on", x.enabled)
            arr.put(o)
        }
        val oldRaw = safeStringOr(settings(ctx), "schedules", "[]")
        val ok = commitRetry(settings(ctx)) { it.putString("schedules", arr.toString()) }
        if (!ok) {
            // Item 20: memory must match disk truth again.
            settings(ctx).edit().putString("schedules", oldRaw).apply()
        }
        return ok
    }
}

// ---------- milestone badges ----------

object Badges {
    val ALL = listOf(
        BadgeDef("first_lock", Ic.CHECK, "First lock", "প্রথম লক", "Complete your first lock", "প্রথম লক সম্পন্ন করুন"),
        BadgeDef("streak_7", Ic.CAL, "7-day streak", "৭ দিনের স্ট্রিক", "Lock every day for 7 days", "টানা ৭ দিন প্রতিদিন লক করুন"),
        BadgeDef("streak_30", Ic.CAL, "30-day streak", "৩০ দিনের স্ট্রিক", "Lock every day for 30 days", "টানা ৩০ দিন প্রতিদিন লক করুন"),
        BadgeDef("locks_10", Ic.LOCK, "10 locks", "১০টা লক", "Complete 10 locks", "১০টা লক সম্পন্ন করুন"),
        BadgeDef("locks_50", Ic.LOCK, "50 locks", "৫০টা লক", "Complete 50 locks", "৫০টা লক সম্পন্ন করুন"),
        BadgeDef("focus_100h", Ic.CLOCK, "100 hours", "১০০ ঘণ্টা", "100 hours of total focus", "মোট ১০০ ঘণ্টা ফোকাস"),
        BadgeDef("blocks_1000", Ic.BARS, "1000 blocks", "১০০০ বার ব্লক", "1000 blocked attempts", "১০০০ বার ব্লক হয়েছে")
    )

    fun byId(id: String): BadgeDef? = ALL.firstOrNull { it.id == id }

    /** Earned badges: id → timestamp earned. */
    fun earned(ctx: Context): Map<String, Long> {
        val out = HashMap<String, Long>()
        try {
            val rawBadges = Store.safeString(Store.lock(ctx), "badges", "{}") ?: "{}"
            val obj = JSONObject(rawBadges)
            val keys = obj.keys()
            var droppedEntry = false
            while (keys.hasNext()) {
                val k = keys.next()
                try { out[k] = obj.getLong(k) } catch (_: Exception) { droppedEntry = true }
            }
            if (droppedEntry) backupCorruptJson(Store.lock(ctx), "badges", rawBadges)
        } catch (e: Exception) {
            // Build 198 (audit A5): back up, then reset so award()
            // can write again instead of failing on the same value.
            if (backupCorruptJson(Store.lock(ctx), "badges", rawPrefValue(Store.lock(ctx), "badges")))
                Store.lock(ctx).edit().putString("badges", "{}").apply()
        }
        return out
    }

    /** Awards a badge the first time it is earned; sets the one-time dialog flag. */
    fun award(ctx: Context, id: String): Boolean {
        val got = earned(ctx)
        if (got.containsKey(id)) return false
        try {
            // Build 198 (audit A5): earned() already repaired a
            // corrupt store; this parse is the belt to its braces.
            val obj = try {
                JSONObject(Store.safeString(Store.lock(ctx), "badges", "{}") ?: "{}")
            } catch (e: Exception) {
                if (!backupCorruptJson(Store.lock(ctx), "badges",
                        rawPrefValue(Store.lock(ctx), "badges"))) return false
                JSONObject()
            }
            obj.put(id, System.currentTimeMillis())
            Store.lock(ctx).edit().putString("badges", obj.toString()).putString("badge_pending", id).apply()
            return true
        } catch (e: Exception) {
            return false
        }
    }

    /** Checks every lock-completion milestone. Called whenever a lock completes. */
    fun check(ctx: Context) {
        try {
            val fs = Store.focusStats(ctx)
            if (fs.completed >= 1) award(ctx, "first_lock")
            if (fs.streak >= 7) award(ctx, "streak_7")
            if (fs.streak >= 30) award(ctx, "streak_30")
            if (fs.completed >= 10) award(ctx, "locks_10")
            if (fs.completed >= 50) award(ctx, "locks_50")
            if (fs.totalMin >= 6000) award(ctx, "focus_100h")
            if (Store.totalBlocks(ctx) >= 1000) award(ctx, "blocks_1000")
        } catch (e: Exception) {
        }
    }

    /** A freshly earned badge waiting for its one-time dialog, or null. */
    fun pending(ctx: Context): BadgeDef? {
        val id = Store.safeString(Store.lock(ctx), "badge_pending", null) ?: return null
        return byId(id)
    }

    fun clearPending(ctx: Context) {
        Store.lock(ctx).edit().remove("badge_pending").apply()
    }
}
