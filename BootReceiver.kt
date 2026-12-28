package com.powerlock.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/** Runs after reboot, app update and time changes: restores the protection state and schedules. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        // Build 202 (audit B): every restore step isolated — one failing
        // step used to abort all the rest, leaving schedules, the
        // watchdog or the service unrestored after a reboot.
        fun step(name: String, block: () -> Unit) {
            try { block() } catch (e: Exception) { Log.e(TAG, "BootReceiver step $name failed", e) }
        }
        step("lang") { L.load(context) }
        step("resume") { Store.resumeAfterReboot(context) } // build 193 (A8): resume countdown from checkpoint, no NTP wait
        step("schedule") { Scheduler.onAlarm(context) }
        step("session-end") { Scheduler.armSessionEnd(context) } // lock-end alarm re-armed after reboot
        step("morning") { MorningReminder.reschedule(context) }
        step("capsule") { CapsuleAlarms.rescheduleAll(context) }
        step("watchdog") { Watchdog.enqueue(context) }
        step("service") {
            if (Store.isActive(context) || Store.isLocProtecting(context)) Store.kickService(context)
        }
        step("sound") {
            if (Store.isSessionProtecting(context) || Store.isLocProtecting(context)) FocusSound.restoreMix(context)
        }
        step("dnd") { Dnd.restoreIfPending(context) }
        step("widget") { LockWidget.refresh(context) }
    }
}
