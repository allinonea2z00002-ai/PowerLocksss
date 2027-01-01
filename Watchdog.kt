package com.powerlock.app

import android.content.Context
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/**
 * Safety net: every 15 minutes the system wakes this worker and it restarts the
 * foreground service if protection should be running. WorkManager re-schedules
 * itself even after the app process is killed, so this survives a swipe from
 * Recents and a dismissed notification — the two cases an alarm alone cannot
 * always survive on Vivo phones.
 */
class WatchdogWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
    override fun doWork(): Result {
        return try {
            val c = applicationContext
            L.load(c)
            // daily routine: a missed day starts a strict 30-min consequence
            // lock (fires at most once per day, morning only). Runs BEFORE
            // the isActive check so a newly started lock gets its service restart.
            Routine.checkDayEnd(c)
            // Build 202 (audit B): schedule catch-up — if the exact alarm
            // was denied/delayed past the window start, this 15-minute
            // check still starts the schedule lock inside its window
            // instead of losing the whole day.
            try { Scheduler.onAlarm(c) } catch (e: Exception) { }
            try { Scheduler.armSessionEnd(c) } catch (e: Exception) { }
            try { Dnd.restoreIfPending(c) } catch (e: Exception) { }
            LockWidget.refresh(c) // keep the widget countdown fresh (at least every 15 min)
            // Build 264: 15-minute icon restore - even if every other
            // restore point was missed, a hidden icon with no lock
            // comes back here, and a protecting lock keeps it hidden.
            try { IconHide.sync(c) } catch (e: Exception) { }
            if (Store.isActive(c) || Store.isLocProtecting(c)) {
                // startForegroundService from a background worker throws on Android 12+,
                // so ask for an alarm-clock restart instead: it needs no permission and
                // the system lets the alarm start the foreground service when it fires
                KeepAliveService.restartSoon(c, 1000)
                PlaceWatcher.checkNow(c)
                PlaceWatcher.checkUnlockNow(c) // location-unlock session? check arrival
            }
            Result.success()
        } catch (e: Exception) {
            Result.retry()
        }
    }
}

object Watchdog {
    private const val NAME = "powerlock-watchdog"

    /** Enqueue once; KEEP means calling this again never creates a second worker. */
    fun enqueue(ctx: Context) {
        try {
            val req = PeriodicWorkRequestBuilder<WatchdogWorker>(15, TimeUnit.MINUTES).build()
            WorkManager.getInstance(ctx).enqueueUniquePeriodicWork(NAME, ExistingPeriodicWorkPolicy.KEEP, req)
        } catch (e: Exception) {
        }
    }
}
