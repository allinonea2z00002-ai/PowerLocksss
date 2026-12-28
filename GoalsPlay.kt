package com.powerlock.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import org.json.JSONArray
import org.json.JSONObject

/** Unique ids for routine tasks: wall-clock millis, bumped by 1 when two
 * are created in the same millisecond. */
private var lastRoutineId = 0L
private fun nextRoutineId(): Long {
    val n = System.currentTimeMillis()
    lastRoutineId = maxOf(n, lastRoutineId + 1)
    return lastRoutineId
}

// =====================================================================
// DAILY ROUTINE — a standing task checklist, plus a 30-minute
// consequence lock when the day ends with tasks undone.
//
// This is a daily task list, NOT a habit tracker: there are no habit
// streaks and no habit UI. A task is either done today or it is not.
//
// The consequence trigger is deliberately conservative — it must NEVER
// fire spuriously. It fires only when ALL of these hold:
//   1. the routine is enabled, right now;
//   2. a snapshot proves tasks existed YESTERDAY (no snapshot = no fire);
//   3. at least one of yesterday's tasks was not done;
//   4. yesterday has not already been settled (full or fired);
//   5. it is still morning (first 12 hours after midnight);
//   6. no lock session is running.
// The settled mark is written BEFORE the lock starts, so the consequence
// for one day can fire at most once, even if the app is killed mid-fire.
// =====================================================================

/** One standing routine task: the same list repeats every day. */
data class RoutineTask(val id: Long, val text: String, val createdAt: Long = 0L)

object Routine {
    /** Length of the consequence lock, in minutes. */
    const val CONSEQUENCE_MIN = 30
    private const val MAX_TASKS = 20
    private const val KEY_ON = "routine_on"
    private const val KEY_TASKS = "routine_tasks"
    private const val KEY_DONE = "routine_done"
    private const val KEY_SNAP = "routine_snap"
    private const val KEY_SETTLED = "routine_settled"
    private const val KEY_TIME_UNKNOWN = "routine_time_unknown"
    private const val NOTIF_ID = 6
    private const val CHANNEL_ID = "powerlock_routine"
    /** The consequence may only fire in the first 12 hours of the new day:
     * it must follow the missed day closely, never days later. */
    private const val FIRE_WINDOW_MS = 12 * 60 * 60_000L

    fun isOn(ctx: Context): Boolean = Store.settings(ctx).getBoolean(KEY_ON, false)

    /** False when refused by the future-lock freeze (turning OFF, or
     * deleting/editing a task, while a session is active/armed or
     * location protection runs - that would weaken the consequence
     * lock from inside a running lock). Turning ON / adding tasks
     * (strengthening) stays allowed. */
    fun frozen(ctx: Context): Boolean = Store.isActive(ctx) || Store.isLocProtecting(ctx)

    /** Batch 3 (item 19): sealed task ids. Before 20:00 a task may
     * be deleted/edited and never punishes. From 20:00, today's
     * undone snapshot tasks are sealed until judged next morning
     * (or noon); yesterday's undone unsettled tasks stay sealed
     * through the fire window, and while time is untrusted. */
    fun sealedIds(ctx: Context): Set<Long> {
        if (!isOn(ctx)) return emptySet()
        val out = HashSet<Long>()
        val settledMap = settled(ctx)
        if (!Store.realTimeTrusted(ctx)) {
            // No snapshot yet (phone off all day, reboot offline):
            // current tasks are sealed until time is trusted.
            out.addAll(list(ctx).map { it.id })
            for ((day, ids) in readIdMap(ctx, KEY_SNAP)) {
                if (settledMap.containsKey(day)) continue
                val done = doneIds(ctx, day)
                out.addAll(ids.filter { it !in done })
            }
            return out
        }
        val now = Store.realNow(ctx)
        val today = Store.realDayKey(ctx, 0)
        if (now >= Store.dayStart(now, 0) + 20 * 60 * 60_000L &&
            !settledMap.containsKey(today)) {
            val done = doneIds(ctx, today)
            out.addAll((snapshotFor(ctx, today) ?: emptyList()).filter { it !in done })
        }
        val yday = Store.realDayKey(ctx, 1)
        val morning = now - Store.dayStart(now, 0) <= FIRE_WINDOW_MS
        if (morning && !settledMap.containsKey(yday)) {
            val done = doneIds(ctx, yday)
            out.addAll((snapshotFor(ctx, yday) ?: emptyList()).filter { it !in done })
        }
        return out
    }

    fun editFrozen(ctx: Context, id: Long? = null): Boolean =
        frozen(ctx) || (id != null && id in sealedIds(ctx))

    fun setOn(ctx: Context, on: Boolean): Boolean {
        if (!on && (frozen(ctx) || sealedIds(ctx).isNotEmpty())) return false
        if (!Store.commitRetry(Store.settings(ctx)) { it.putBoolean(KEY_ON, on) }) {
            Store.settings(ctx).edit().putBoolean(KEY_ON, !on).apply()
            return false
        }
        // Turning off settles yesterday only: today stays open, so
        // off->on the same day does not forgive today's tasks.
        // But a yesterday that was fully done keeps its "full" credit:
        // settling it as "off" here (before checkDayEnd ever ran) would
        // erase a completed day from the full-days count.
        if (!on && Store.realTimeTrusted(ctx)) {
            val yday = Store.realDayKey(ctx, 1)
            if (!settled(ctx).containsKey(yday)) {
                val snap = snapshotFor(ctx, yday)
                val full = !snap.isNullOrEmpty() && snap.all { it in doneIds(ctx, yday) }
                markSettled(ctx, yday, if (full) "full" else "off")
            }
        }
        // Enabling starts the record today, so the first day is covered
        // from the moment the user opts in.
        if (on) snapshotToday(ctx)
        return true
    }

    // ----- tasks -----

    fun list(ctx: Context): List<RoutineTask> {
        val out = ArrayList<RoutineTask>()
        var raw: String? = null
        try {
            raw = Store.settings(ctx).getString(KEY_TASKS, "[]")
            val arr = JSONArray(raw ?: "[]")
            var droppedEntry = false
            for (i in 0 until arr.length()) {
                try {
                    val o = arr.getJSONObject(i)
                    out.add(RoutineTask(o.getLong("id"), o.getString("t"), o.optLong("c", 0L)))
                } catch (_: Exception) { droppedEntry = true; continue }
            }
            // A skipped entry would be erased by the next saveTasks:
            // keep the original raw string recoverable first.
            if (droppedEntry) backupCorruptJson(Store.settings(ctx), KEY_TASKS, raw)
        } catch (e: Exception) {
            // raw stays null when the stored value has the wrong type
            // (getString itself throws): back up its string form.
            backupCorruptJson(Store.settings(ctx), KEY_TASKS,
                raw ?: Store.settings(ctx).all[KEY_TASKS]?.toString())
        }
        return out
    }

    private fun saveTasks(ctx: Context, list: List<RoutineTask>) {
        try {
            val arr = JSONArray()
            for (t in list) {
                val o = JSONObject()
                o.put("id", t.id)
                o.put("t", t.text)
                o.put("c", t.createdAt)
                arr.put(o)
            }
            Store.settings(ctx).edit().putString(KEY_TASKS, arr.toString()).apply()
        } catch (e: Exception) {
        }
        // Any edit changes what "today's tasks" means: re-snapshot at once.
        snapshotToday(ctx, list)
    }

    /** Returns false when the text is blank or the list is full. */
    fun add(ctx: Context, text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return false
        val cur = list(ctx)
        if (cur.size >= MAX_TASKS) return false
        saveTasks(ctx, cur + RoutineTask(nextRoutineId(), t, Store.realNow(ctx)))
        return true
    }

    /** Returns false when blank, gone, or frozen (edit during a lock). */
    fun update(ctx: Context, id: Long, text: String): Boolean {
        if (editFrozen(ctx, id)) return false
        val t = text.trim()
        if (t.isEmpty()) return false
        val cur = list(ctx)
        if (cur.none { it.id == id }) return false
        saveTasks(ctx, cur.map { if (it.id == id) it.copy(text = t) else it })
        return true
    }

    /** False when frozen (delete during a lock). */
    fun delete(ctx: Context, id: Long): Boolean {
        if (editFrozen(ctx, id)) return false
        saveTasks(ctx, list(ctx).filter { it.id != id })
        return true
    }

    // ----- per-day maps (day key -> task ids), pruned to 90 days -----

    /** Days to keep, or null = keep everything. While real time is
     * untrusted (no NTP anchor this boot) the wall clock may be days
     * ahead: pruning against it would erase the proof of missed days. */
    private fun keep90(ctx: Context): Set<String>? =
        if (!Store.realTimeTrusted(ctx)) null
        else (0 until 90).map { Store.realDayKey(ctx, it) }.toSet()

    private fun readIdMap(ctx: Context, key: String): MutableMap<String, MutableList<Long>> {
        val out = HashMap<String, MutableList<Long>>()
        var raw: String? = null
        try {
            raw = Store.settings(ctx).getString(key, "{}")
            val obj = JSONObject(raw ?: "{}")
            val keys = obj.keys()
            var droppedEntry = false
            while (keys.hasNext()) {
                val k = keys.next()
                try {
                    val arr = obj.getJSONArray(k)
                    val list = ArrayList<Long>()
                    for (i in 0 until arr.length()) try { list.add(arr.getLong(i)) } catch (_: Exception) { droppedEntry = true }
                    out[k] = list
                } catch (_: Exception) { droppedEntry = true; continue }
            }
            // Skipped days/ids would be erased by the next saveIdMap.
            if (droppedEntry) backupCorruptJson(Store.settings(ctx), key, raw)
        } catch (e: Exception) {
            backupCorruptJson(Store.settings(ctx), key,
                raw ?: Store.settings(ctx).all[key]?.toString())
        }
        return out
    }

    private fun saveIdMap(ctx: Context, key: String, map: Map<String, List<Long>>) {
        try {
            val keep = keep90(ctx)
            val obj = JSONObject()
            for ((k, v) in map) {
                if (keep != null && k !in keep) continue
                val arr = JSONArray()
                for (x in v) arr.put(x)
                obj.put(k, arr)
            }
            Store.settings(ctx).edit().putString(key, obj.toString()).apply()
        } catch (e: Exception) {
        }
    }

    /** Task ids marked done on one day ("yyyyMMdd"). */
    fun doneIds(ctx: Context, day: String): Set<Long> =
        readIdMap(ctx, KEY_DONE)[day]?.toSet() ?: emptySet()

    fun doneToday(ctx: Context): Set<Long> = doneIds(ctx, Store.realDayKey(ctx, 0))

    /** Toggles one task's done state for today. False when refused:
     * ticking done while a lock runs would avert tomorrow's
     * consequence lock from inside a lock (future-lock weakening).
     * Build 190: ticking done is also refused while real time is
     * untrusted (no NTP anchor this boot) - reboot + offline + clock
     * moved a day forward would otherwise save the tick under
     * tomorrow's day key and evade the consequence; a sync is
     * triggered so the tick can be retried once time is anchored.
     * Unticking (strengthening) stays allowed even then: it only
     * removes from the floor-based realDayKey list, so a wrong day
     * can at worst un-tick an older day, never forgive one. */
    fun toggleDone(ctx: Context, id: Long): Boolean {
        val day = Store.realDayKey(ctx, 0)
        val map = readIdMap(ctx, KEY_DONE)
        val cur = map[day]?.toMutableList() ?: ArrayList()
        if (id in cur) cur.remove(id) else {
            if (frozen(ctx)) return false
            if (!Store.realTimeTrusted(ctx)) {
                NtpTime.sync(ctx)
                return false
            }
            cur.add(id)
        }
        map[day] = cur
        saveIdMap(ctx, KEY_DONE, map)
        return true
    }

    /**
     * Records which tasks exist today. Written on every check pass and on
     * every edit, so tomorrow's check knows exactly which tasks existed
     * today — even if the app stayed closed all day (the Watchdog runs
     * the check every 15 minutes). Writes only when the list changed.
     */
    fun snapshotToday(ctx: Context, tasks: List<RoutineTask> = list(ctx)) {
        // Routine off: never snapshot. Editing tasks or merely viewing
        // the routine card while off used to record today, so turning
        // the routine on tomorrow fired a consequence lock for a day
        // it was never enabled. Enabling snapshots that same day
        // (setOn writes KEY_ON first), so no coverage is lost.
        if (!isOn(ctx)) return
        // Untrusted clock: a future-dated snapshot would corrupt the
        // accounting. Deferred until the next trusted check pass.
        if (!Store.realTimeTrusted(ctx)) return
        val day = Store.realDayKey(ctx, 0)
        val map = readIdMap(ctx, KEY_SNAP)
        // Union, never replace: deleting/editing a task later today must
        // not erase it from today's snapshot (consequence evasion).
        // Grace: a task first added after 20:00 starts counting tomorrow.
        val now = Store.realNow(ctx)
        val cutoff = Store.dayStart(now, 0) + 20 * 60 * 60_000L
        val eligible = tasks.filter { it.createdAt <= 0L || it.createdAt < cutoff || Store.dayKeyFor(it.createdAt) < day }.map { it.id }
        // Build 221 (serious batch 4): a DELETED task must not trigger
        // tomorrow's consequence. The union kept deleted ids in
        // today's snapshot forever, so removing a task (allowed
        // whenever no lock runs) still fired the lock next morning.
        // Today's snapshot now keeps only ids that still exist;
        // checkDayEnd likewise judges only still-existing tasks, so
        // deleting next morning also forgives. Trade-off: deleting a
        // missed task before the morning check evades that day's
        // consequence - accepted, because a task the user removed
        // must never punish them.
        val existing = tasks.map { it.id }.toSet()
        // Batch 3 (item 19): before 20:00 a deleted task leaves the
        // snapshot (never punishes); at/after 20:00 the raw union is
        // sealed, so no path can erase an undone task before judging.
        val sealed = now >= cutoff
        val prior = if (sealed) (map[day] ?: emptyList())
            else (map[day] ?: emptyList()).filter { it in existing }
        val ids = (prior + eligible).distinct()
        if (map[day] == ids) return
        map[day] = ids.toMutableList()
        saveIdMap(ctx, KEY_SNAP, map)
    }

    private fun snapshotFor(ctx: Context, day: String): List<Long>? =
        readIdMap(ctx, KEY_SNAP)[day]

    // ----- settled days: day key -> "full" (all done) or "fired" -----

    /** Days already decided: "full" when every task was done, "fired" when
     * the consequence lock started. A settled day is never re-evaluated. */
    fun settled(ctx: Context): Map<String, String> {
        val out = HashMap<String, String>()
        var raw: String? = null
        try {
            raw = Store.settings(ctx).getString(KEY_SETTLED, "{}")
            val obj = JSONObject(raw ?: "{}")
            val keys = obj.keys()
            var droppedEntry = false
            while (keys.hasNext()) {
                val k = keys.next()
                try { out[k] = obj.getString(k) } catch (_: Exception) { droppedEntry = true; continue }
            }
            // A skipped day would be erased by the next markSettled.
            if (droppedEntry) backupCorruptJson(Store.settings(ctx), KEY_SETTLED, raw)
        } catch (e: Exception) {
            backupCorruptJson(Store.settings(ctx), KEY_SETTLED,
                raw ?: Store.settings(ctx).all[KEY_SETTLED]?.toString())
        }
        return out
    }

    private fun markSettled(ctx: Context, day: String, how: String): Boolean {
        return try {
            val map = settled(ctx).toMutableMap()
            map[day] = how
            val keep = keep90(ctx)
            val obj = JSONObject()
            for ((k, v) in map) if (keep == null || k in keep) obj.put(k, v)
            val raw = obj.toString()
            val oldRaw = Store.safeStringOr(Store.settings(ctx), KEY_SETTLED, "{}")
            val ok = Store.commitRetry(Store.settings(ctx)) { it.putString(KEY_SETTLED, raw) }
            if (!ok) Store.settings(ctx).edit().putString(KEY_SETTLED, oldRaw).apply()
            ok
        } catch (e: Exception) {
            false
        }
    }

    private fun unmarkSettled(ctx: Context, day: String) {
        try {
            val map = settled(ctx).toMutableMap()
            map.remove(day)
            val obj = JSONObject()
            for ((k, v) in map) obj.put(k, v)
            val raw = obj.toString()
            val oldRaw = Store.safeStringOr(Store.settings(ctx), KEY_SETTLED, "{}")
            if (!Store.commitRetry(Store.settings(ctx)) { it.putString(KEY_SETTLED, raw) }) {
                Store.settings(ctx).edit().putString(KEY_SETTLED, oldRaw).apply()
            }
        } catch (e: Exception) {
        }
    }

    /** Full-routine days in the last 7 days (today included). */
    fun fullDaysLast7(ctx: Context): Int {
        val s = settled(ctx)
        return (0 until 7).count { s[Store.realDayKey(ctx, it)] == "full" }
    }

    // ----- the day-end check -----

    /**
     * Evaluates YESTERDAY and, only when every guard holds, starts the
     * 30-minute strict consequence lock. Called on app open (MainActivity)
     * and every 15 minutes by the Watchdog, so it also fires while the
     * app is closed. Safe to call often: it returns early in every case
     * where firing would be wrong, and each day settles at most once.
     */
    @Synchronized
    fun checkDayEnd(ctx: Context) {
        try {
            if (!isOn(ctx)) return
            if (!Store.realTimeTrusted(ctx)) {
                // No NTP anchor this boot: the wall clock may be moved
                // forward to skip the consequence. Settle nothing,
                // prune nothing, remember the unknown period, and ask
                // for network time. The missed day is judged (and can
                // still fire) once real time is known again.
                Store.settings(ctx).edit().putBoolean(KEY_TIME_UNKNOWN, true).apply()
                NtpTime.sync(ctx)
                return
            }
            val timeWasUnknown = Store.settings(ctx).getBoolean(KEY_TIME_UNKNOWN, false)
            val tasks = list(ctx)
            snapshotToday(ctx, tasks)
            val now = Store.realNow(ctx)
            val morning = now - Store.dayStart(now, 0) <= FIRE_WINDOW_MS
            // settle every past snapshot day (app closed for days must
            // not lose accounting); only yesterday can still fire
            val settledMap = settled(ctx)
            val snapMap = readIdMap(ctx, KEY_SNAP)
            for (day in snapMap.keys.sorted()) {
                if (day >= Store.realDayKey(ctx, 0) || settledMap.containsKey(day)) continue
                if (day == Store.realDayKey(ctx, 1)) continue // handled below (may fire)
                val snapOld = snapMap[day]
                if (snapOld.isNullOrEmpty()) markSettled(ctx, day, "off")
                else {
                    val doneOld = doneIds(ctx, day)
                    val missedOld = !snapOld.all { it in doneOld }
                    // A missed day hidden by an unknown-clock period
                    // still fires once (within a week), instead of
                    // being settled away by the clock jump.
                    if (missedOld && timeWasUnknown && morning &&
                        day >= Store.realDayKey(ctx, 7) && !Store.isActive(ctx) &&
                        !Store.isLocProtecting(ctx) && !Store.activeFlag(Store.lock(ctx))
                    ) {
                        if (!markSettled(ctx, day, "fired")) return
                        val missedCount = snapOld.count { it !in doneOld }
                        if (Store.startSession(ctx, CONSEQUENCE_MIN * 60_000L, "routine",
                                null, UNLOCK_TIME, strictOverride = true)) {
                            Store.settings(ctx).edit().putBoolean(KEY_TIME_UNKNOWN, false).apply()
                            notifyConsequence(ctx, missedCount)
                        } else {
                            unmarkSettled(ctx, day) // retry a later pass
                        }
                        return
                    }
                    markSettled(ctx, day, if (!missedOld) "full" else "missed")
                }
            }
            val yday = Store.realDayKey(ctx, 1)
            if (settled(ctx).containsKey(yday)) return
            // No snapshot for yesterday means we cannot prove tasks existed
            // then (routine was off, or no tasks yet): never fire on a guess.
            val snap = snapshotFor(ctx, yday)
            if (snap.isNullOrEmpty()) {
                // still settle after the window so accounting is not lost
                if (!morning) markSettled(ctx, yday, "off")
                return
            }
            val done = doneIds(ctx, yday)
            if (snap.all { it in done }) {
                // Every task done: a full day — record it, never fire.
                markSettled(ctx, yday, "full")
                return
            }
            if (!morning) {
                // penalty window passed: settle without firing
                markSettled(ctx, yday, "missed")
                return
            }
            // A lock is already running: wait for a later pass (still morning).
            if (Store.isActive(ctx) || Store.isLocProtecting(ctx) ||
                Store.activeFlag(Store.lock(ctx))) return
            // Fire, exactly once: durable decision BEFORE the lock;
            // if the start fails, roll back so a later pass retries
            // instead of forgiving the day (batch 3, items 19+20).
            if (!markSettled(ctx, yday, "fired")) return
            val missed = snap.count { it !in done }
            val ok = Store.startSession(ctx, CONSEQUENCE_MIN * 60_000L, "routine",
                null, UNLOCK_TIME, strictOverride = true)
            if (ok) {
                Store.settings(ctx).edit().putBoolean(KEY_TIME_UNKNOWN, false).apply()
                notifyConsequence(ctx, missed)
            } else {
                unmarkSettled(ctx, yday)
            }
        } catch (e: Exception) {
        }
    }

    private fun notifyConsequence(ctx: Context, missed: Int) {
        try {
            L.load(ctx)
            if (!Perm.notificationsOn(ctx)) return
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, L.t("Daily routine", "দৈনিক রুটিন"), NotificationManager.IMPORTANCE_DEFAULT)
            )
            val open = PendingIntent.getActivity(
                ctx, 0, Intent(ctx, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val text = if (missed == 1) {
                L.t(
                    "1 task left undone yesterday — a 30-minute lock has started.",
                    "গতকাল ১টি কাজ বাকি ছিল — ৩০ মিনিটের লক শুরু হয়েছে।"
                )
            } else {
                L.num(
                    L.t(
                        "$missed tasks left undone yesterday — a 30-minute lock has started.",
                        "$missed টি কাজ গতকাল বাকি ছিল — ৩০ মিনিটের লক শুরু হয়েছে।"
                    )
                )
            }
            val nb = Notification.Builder(ctx, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                .setContentTitle(L.t("Routine consequence lock", "রুটিনের শাস্তি লক"))
                .setContentText(text)
                .setAutoCancel(true)
                .setContentIntent(open)
            nm.notify(NOTIF_ID, nb.build())
        } catch (e: Exception) {
        }
    }
}

// =====================================================================
// MINI-GAMES — best scores only; the games themselves are small dialogs
// in Features.kt. All three are breathers: nothing here can touch a lock.
// =====================================================================

object MiniGames {
    /** Best (fewest) moves in memory match, 0 = never played. */
    fun memoryBest(ctx: Context): Int = Store.settings(ctx).getInt("game_memory_best", 0)

    @Synchronized
    fun recordMemory(ctx: Context, moves: Int) {
        if (moves <= 0) return
        val st = Store.settings(ctx)
        val best = st.getInt("game_memory_best", 0)
        if (best <= 0 || moves < best) st.edit().putInt("game_memory_best", moves).apply()
    }

    /** Best (fastest) reaction in ms, 0 = never played. */
    fun reactionBest(ctx: Context): Long = Store.settings(ctx).getLong("game_reaction_best", 0L)

    @Synchronized
    fun recordReaction(ctx: Context, ms: Long) {
        // build 215: 0 means "never played", so a 0/negative time must
        // never be stored as the best
        if (ms <= 0L) return
        val st = Store.settings(ctx)
        val best = st.getLong("game_reaction_best", 0L)
        if (best <= 0L || ms < best) st.edit().putLong("game_reaction_best", ms).apply()
    }

    /** Best (fewest) guesses in number guess, 0 = never played. */
    fun guessBest(ctx: Context): Int = Store.settings(ctx).getInt("game_guess_best", 0)

    @Synchronized
    fun recordGuess(ctx: Context, tries: Int) {
        if (tries <= 0) return
        val st = Store.settings(ctx)
        val best = st.getInt("game_guess_best", 0)
        if (best <= 0 || tries < best) st.edit().putInt("game_guess_best", tries).apply()
    }
}

// =====================================================================
// DRAWING — the lucky wheel and the journey track, both Canvas-drawn
// (no image assets).
// =====================================================================


