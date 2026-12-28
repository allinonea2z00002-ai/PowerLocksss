package com.powerlock.app

import android.graphics.drawable.Icon
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Path
import android.graphics.Paint
import android.graphics.Canvas
import android.graphics.Bitmap
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log

/** Foreground service: keeps the process alive and shows the countdown notification. */
class KeepAliveService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private val finishTask = Runnable { onFinished() }

    /** Writes a fresh timestamp every 60s while alive; the accessibility service revives us if it goes stale. */
    private val heartbeatTask = Runnable { onHeartbeat() }

    private fun onHeartbeat() {
        try {
            // Build 202 (audit B): monotonic heartbeat — a wall clock
            // moved backwards used to make a dead service look alive.
            Store.lock(this).edit()
                .putLong("kas_heartbeat", System.currentTimeMillis())
                .putLong("kas_hb_elapsed", SystemClock.elapsedRealtime())
                .remove("svc_start_fail")
                .apply()
            Store.checkpointSession(this) // build 193 (A8): remaining-time checkpoint for reboot resume
            // backup arrival check for a location-unlock session (cheap, last known fix only)
            PlaceWatcher.checkUnlockLastKnown(this)
            // Build 174: revive the site-block VPN if the system killed
            // it mid-lock (sync is a no-op when it should not run)
            SiteBlockService.sync(this)
            Dnd.restoreIfPending(this) // DND access re-granted while no lock runs: unstick the stored mode
            LockWidget.refresh(this) // keep the widget countdown fresh while the app is closed
        } catch (e: Exception) {
            Log.e(TAG, "heartbeat failed", e)
        }
        // Build 202 (audit B): idle = light. With no lock running the
        // heartbeat slows to 5 minutes (the 15-minute Watchdog and the
        // accessibility revive still guard a real lock).
        val busy = try {
            Store.isActive(this) || Store.isLocProtecting(this)
        } catch (e: Exception) { true }
        // Build 226 (batch 5): handler delays run on the uptime
        // clock, which PAUSES in deep sleep — so during a long
        // sleep no heartbeat/checkpoint was written, and a reboot
        // or power loss before the next wake resumed from the
        // pre-sleep checkpoint, re-serving the whole sleep. While
        // busy, also arm an ELAPSED_REALTIME_WAKEUP alarm (that
        // clock includes sleep) so the checkpoint stays fresh;
        // whichever of handler/alarm fires first reschedules both.
        // Idle cancels the alarm: no wake-ups with no lock running.
        handler.removeCallbacks(heartbeatTask)
        handler.postDelayed(heartbeatTask, if (busy) 60_000 else 300_000)
        if (busy) scheduleHeartbeatAlarm() else cancelHeartbeatAlarm()
    }

    /** Last notification shown, re-posted as-is on an alarm heartbeat
     * so waking from sleep does not flash a minimal notification. */
    private var lastNotification: Notification? = null

    private fun minimalNotification(): Notification =
        Notification.Builder(this, "powerlock")
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentTitle("PowerLock 2")
            .setOngoing(true)
            .build()

    private fun heartbeatPendingIntent(): PendingIntent =
        PendingIntent.getForegroundService(
            this, 7,
            Intent(this, KeepAliveService::class.java).setAction(ACTION_HEARTBEAT),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

    /**
     * Wake-up heartbeat alarm, 65 s out on the elapsed-realtime
     * clock (includes deep sleep, unlike the handler's uptime
     * clock). 65 s, not 60, so checkpointSession's once-a-minute
     * throttle has always expired when the alarm fires. While the
     * phone is awake the 60 s handler heartbeat fires first and
     * pushes this alarm out, so it only ever fires after sleep.
     * Exact when the permission is granted (same pattern as
     * scheduleRestart); in Doze the system still quotas
     * allow-while-idle alarms to roughly one per 9 minutes, so in
     * deep Doze the checkpoint can be that old — bounded, instead
     * of the whole sleep being re-served after a reboot.
     */
    private fun scheduleHeartbeatAlarm() {
        try {
            val am = getSystemService(ALARM_SERVICE) as AlarmManager
            val at = SystemClock.elapsedRealtime() + 65_000L
            if (Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()) {
                try {
                    am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, heartbeatPendingIntent())
                    return
                } catch (e: Exception) {
                    Log.e(TAG, "exact heartbeat alarm failed, falling back", e)
                }
            }
            am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, heartbeatPendingIntent())
        } catch (e: Exception) {
            Log.e(TAG, "heartbeat alarm failed", e)
        }
    }

    private fun cancelHeartbeatAlarm() {
        try {
            val am = getSystemService(ALARM_SERVICE) as AlarmManager
            am.cancel(heartbeatPendingIntent())
        } catch (e: Exception) {
            Log.e(TAG, "heartbeat alarm cancel failed", e)
        }
    }

    private val smallIcon: Icon by lazy { buildStatusIcon() }
    private val largeIcon: Bitmap? by lazy { buildLogo() }

    /** Status-bar icon: a shield with a lock cut-out (single colour, the system tints it). */
    private fun buildStatusIcon(): Icon {
        val s = 96
        val u = s / 24f
        val bmp = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.color = Color.WHITE
        p.style = Paint.Style.FILL
        val path = Path()
        path.fillType = Path.FillType.EVEN_ODD
        path.moveTo(12f * u, 2f * u)
        path.lineTo(20f * u, 5f * u)
        path.lineTo(20f * u, 11.5f * u)
        path.cubicTo(20f * u, 16.5f * u, 16.5f * u, 20f * u, 12f * u, 22f * u)
        path.cubicTo(7.5f * u, 20f * u, 4f * u, 16.5f * u, 4f * u, 11.5f * u)
        path.lineTo(4f * u, 5f * u)
        path.close()
        // lock body (cut out)
        path.addRect(9f * u, 11f * u, 15f * u, 16.2f * u, Path.Direction.CW)
        // lock shackle (cut out)
        path.moveTo(9.8f * u, 11f * u)
        path.lineTo(9.8f * u, 9.4f * u)
        path.arcTo(RectF(9.8f * u, 7.2f * u, 14.2f * u, 11.6f * u), 180f, 180f)
        path.lineTo(14.2f * u, 11f * u)
        path.lineTo(13f * u, 11f * u)
        path.lineTo(13f * u, 9.4f * u)
        path.arcTo(RectF(11f * u, 8.4f * u, 13f * u, 10.4f * u), 0f, -180f)
        path.lineTo(11f * u, 11f * u)
        path.close()
        c.drawPath(path, p)
        return Icon.createWithBitmap(bmp)
    }

    /**
     * Large icon: the app logo (dark tile, glowing green shield, white padlock), drawn here directly.
     * It does not depend on the launcher icon or on any icon cache of the phone.
     */
    private fun buildLogo(): Bitmap? {
        return try {
            val size = dp(64)
            val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            val dark = Color.parseColor("#0B1F16")
            val green = Color.parseColor("#1FCB85")
            val milk = Color.parseColor("#F6F3EA")

            val tile = Paint(Paint.ANTI_ALIAS_FLAG)
            tile.color = dark
            c.drawRoundRect(RectF(0f, 0f, size.toFloat(), size.toFloat()), size * 0.24f, size * 0.24f, tile)

            // soft glow behind the shield (radial gradient, same as the launcher icon)
            val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
            glowPaint.shader = RadialGradient(
                size / 2f, size / 2f, size * 0.48f,
                intArrayOf(Color.argb(140, 0x1F, 0xCB, 0x85), Color.TRANSPARENT),
                null, Shader.TileMode.CLAMP
            )
            c.drawCircle(size / 2f, size / 2f, size * 0.48f, glowPaint)

            // same shapes as the launcher icon (108 x 108 viewport), zoomed on the shield
            c.save()
            c.scale(size / 72f, size / 72f)
            c.translate(-18f, -18f)

            val fill = Paint(Paint.ANTI_ALIAS_FLAG)
            fill.style = Paint.Style.FILL
            fill.color = green
            val shield = Path()
            shield.moveTo(54f, 28f)
            shield.lineTo(74f, 36f)
            shield.lineTo(74f, 53f)
            shield.cubicTo(74f, 67f, 64f, 74.5f, 54f, 80f)
            shield.cubicTo(44f, 74.5f, 34f, 67f, 34f, 53f)
            shield.lineTo(34f, 36f)
            shield.close()
            c.drawPath(shield, fill)

            fill.color = milk
            c.drawRoundRect(RectF(44f, 53f, 64f, 67.5f), 2.5f, 2.5f, fill)

            val line = Paint(Paint.ANTI_ALIAS_FLAG)
            line.style = Paint.Style.STROKE
            line.strokeWidth = 2.6f
            line.strokeCap = Paint.Cap.ROUND
            line.color = milk
            val shackle = Path()
            shackle.moveTo(48.5f, 53f)
            shackle.lineTo(48.5f, 49.5f)
            shackle.arcTo(RectF(48.5f, 44f, 59.5f, 55f), 180f, 180f)
            shackle.lineTo(59.5f, 53f)
            c.drawPath(shackle, line)

            fill.color = green
            c.drawCircle(54f, 58.5f, 1.8f, fill)
            c.restore()
            bmp
        } catch (e: Exception) {
            Log.e(TAG, "logo failed", e)
            null
        }
    }

    /** MIUI / HyperOS hint: use the PowerLock logo as the notification's app icon (ignored by other phones). */
    private fun addLogoExtras(b: Notification.Builder) {
        try {
            val bmp = largeIcon ?: return
            val ex = Bundle()
            ex.putParcelable("miui.appIcon", Icon.createWithBitmap(bmp))
            b.addExtras(ex)
        } catch (e: Exception) {
            Log.e(TAG, "logo extras failed", e)
        }
    }

    /**
     * Go foreground with the explicit dataSync type (build 217, audit C —
     * same pattern as SiteBlockService). The manifest already declares
     * foregroundServiceType="dataSync"; naming it here too keeps the
     * service valid if targetSdk is raised later, where an untyped
     * startForeground is rejected. dataSync needs no runtime permission.
     */
    private fun goForeground(n: Notification) {
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(1, n)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            L.load(this)
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(
                NotificationChannel("powerlock", "PowerLock 2", NotificationManager.IMPORTANCE_LOW)
            )
            // Build 226 (batch 5): wake-up heartbeat alarm (deep
            // sleep paused the handler). Go foreground first with
            // the notification already showing (no flash), then
            // refresh — finalizes a lock that expired during sleep
            // and re-arms the finish task from the real remaining
            // time — and write a fresh checkpoint via onHeartbeat,
            // which reschedules handler + alarm (or cancels the
            // alarm when the lock is over).
            if (intent?.action == ACTION_HEARTBEAT) {
                goForeground(lastNotification ?: minimalNotification())
                refresh()
                onHeartbeat()
                return START_STICKY
            }
            // Build 198 (audit A9): go foreground FIRST with a minimal
            // notification. Started via startForegroundService, Android
            // kills the process if startForeground is not called in
            // time — and refresh() below does real work (finalize, VPN
            // sync, icon building) that could throw or stall before
            // reaching its own startForeground at the end. refresh()
            // replaces this notification with the real one.
            goForeground(minimalNotification())
            val done = NotificationChannel("powerlock_done", "Session finished", NotificationManager.IMPORTANCE_HIGH)
            done.enableVibration(true)
            nm.createNotificationChannel(done)
            nm.createNotificationChannel(
                NotificationChannel("powerlock_done_quiet", "Session finished (quiet)", NotificationManager.IMPORTANCE_LOW)
            )
            nm.createNotificationChannel(
                NotificationChannel("powerlock_alert", "Boundary alerts", NotificationManager.IMPORTANCE_DEFAULT)
            )
            refresh()
            handler.removeCallbacks(heartbeatTask)
            handler.post(heartbeatTask) // fresh heartbeat every 60s so the accessibility service can tell we are alive
            FocusSound.sync(this) // resume the focus sound after a restart if a lock is running
            if (Store.isSessionProtecting(this) || Store.isLocProtecting(this)) FocusSound.restoreMix(this)
            // location lock no longer uses sessions: end any old location session, the flag takes over
            if (Store.isLocationSession(this)) Store.stopSession(this, force = true)
            PlaceWatcher.sync(this) // resume location watching after a restart/reboot
            PlaceWatcher.checkNow(this) // already at a saved place? lock right away
            PlaceWatcher.checkUnlockNow(this) // location-unlock session? check arrival right away
            Watchdog.enqueue(this) // safety net: restart the service every 15 min if it dies
        } catch (e: Exception) {
            Log.e(TAG, "KeepAliveService start failed", e)
        }
        return START_STICKY
    }

    private fun openApp(): PendingIntent =
        PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)

    private fun refresh() {
        handler.removeCallbacks(finishTask)
        Store.finalizeIfExpired(this)
        SiteBlockService.sync(this) // keep the site-block VPN in step with the lock
        val p = Store.lock(this)
        // Build 113: `active` and every timer/display must use the REAL
        // remaining time, not the wall clock — changing the phone's clock
        // made the notification say "Protection is off" and the finish
        // task fire early while the lock was still really on.
        val active = Store.isActive(this)
        val remaining = Store.remainingMs(this)
        val realEnd = Store.realNow(this) + remaining
        // Build 224 (batch 2): the chronometer counts down from
        // setWhen against the WALL clock, so it must be given the
        // wall-clock end (now + remaining). Passing realEnd made
        // the notification countdown wrong by exactly the NTP
        // offset whenever the phone clock was off. The "Ends at"
        // text still shows realEnd (the true clock time).
        val chronometerEnd = System.currentTimeMillis() + remaining

        val b = Notification.Builder(this, "powerlock")
            .setSmallIcon(smallIcon)
            .setLargeIcon(largeIcon)
            .setColor(Color.parseColor("#16C784"))
            .setOngoing(true)
            .setContentIntent(openApp())
        addLogoExtras(b)

        if (active) {
            val mode = Store.unlockMode(this)
            val target = Store.unlockTarget(this)
            // Build 159: armed session — lock given, not yet engaged.
            val armed = target != null && !Store.sessionLocked(this)
            val ruleOutside = Store.sessionRule(this) == PLACE_MODE_OUTSIDE
            b.setContentTitle(
                if (armed) L.t("Lock is set", "লক দেওয়া আছে")
                else L.t("Protection active", "প্রটেকশন সক্রিয়")
            )
            when {
                armed && target != null -> {
                    b.setContentText(
                        if (ruleOutside) L.t("Locks when you go away from ${target.name}", "${target.name} থেকে দূরে গেলেই লক হবে")
                        else L.t("Locks when you arrive at ${target.name}", "${target.name} পৌঁছালেই লক হবে")
                    )
                    if (mode == UNLOCK_EITHER) {
                        b.setUsesChronometer(true)
                            .setChronometerCountDown(true)
                            .setShowWhen(true)
                            .setWhen(chronometerEnd)
                    }
                }
                mode == UNLOCK_LOC && target != null -> {
                    // no countdown: the place rule ends it (the 15-day end is only a safety cap)
                    b.setContentText(
                        if (ruleOutside) L.t("Opens at ${target.name}", "${target.name} পৌঁছালে খুলবে")
                        else L.t("Opens when you leave ${target.name}", "${target.name} ছাড়লেই খুলবে")
                    )
                }
                mode == UNLOCK_EITHER && target != null -> {
                    // Build 171: either opens by crossing the boundary from
                    // the side it started on (build 167 rule), not by the
                    // place rule - the wording now follows the start side
                    b.setContentText(
                        L.t("Ends at ", "শেষ হবে ") + fmtClock(realEnd) +
                            if (Store.sessionStartInside(this)) L.t(" or when you go away from ${target.name}", " অথবা ${target.name} থেকে দূরে গেলে")
                            else L.t(" or when you reach ${target.name}", " অথবা ${target.name} পৌঁছালে")
                    )
                        .setUsesChronometer(true)
                        .setChronometerCountDown(true)
                        .setShowWhen(true)
                        .setWhen(chronometerEnd)
                }
                else -> {
                    b.setContentText(L.t("Ends at ", "শেষ হবে ") + fmtClock(realEnd))
                        .setUsesChronometer(true)
                        .setChronometerCountDown(true)
                        .setShowWhen(true)
                        .setWhen(chronometerEnd)
                }
            }
            handler.postDelayed(finishTask, remaining)
        } else {
            // Build 202 (audit B): idle notification is minimal-importance
            // so it stays out of the way when no lock is running.
            try {
                val nm2 = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
                nm2.createNotificationChannel(
                    NotificationChannel("powerlock_idle", "PowerLock 2 (idle)", NotificationManager.IMPORTANCE_MIN)
                )
            } catch (e: Exception) { Log.e(TAG, "idle channel failed", e) }
            b.setChannelId("powerlock_idle")
            b.setContentTitle(L.t("PowerLock 2 is ready", "PowerLock 2 প্রস্তুত"))
                .setContentText(L.t("Protection is off", "প্রটেকশন বন্ধ আছে"))
        }
        val shown = b.build()
        lastNotification = shown // alarm heartbeat re-posts this as-is (build 226)
        goForeground(shown)
        LockWidget.refresh(this) // the notification and the widget show the same state
    }

    private fun onFinished() {
        try {
            L.load(this)
            if (Store.isActive(this)) { // clock changed, not finished yet
                refresh()
                return
            }
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            val channel = if (Store.soundVib(this)) "powerlock_done" else "powerlock_done_quiet"
            val nb = Notification.Builder(this, channel)
                .setSmallIcon(smallIcon)
                .setLargeIcon(largeIcon)
                .setColor(Color.parseColor("#16C784"))
                .setContentTitle(L.t("Protection finished", "প্রটেকশন শেষ"))
                .setContentText(L.t("You can use the power menu now.", "এখন পাওয়ার মেনু ব্যবহার করতে পারবেন।"))
                .setAutoCancel(true)
                .setContentIntent(openApp())
            addLogoExtras(nb)
            nm.notify(2, nb.build())
            refresh()
        } catch (e: Exception) {
            Log.e(TAG, "onFinished failed", e)
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        try {
            // swiped away from Recents: restart so the lock keeps working
            try {
                startForegroundService(Intent(this, KeepAliveService::class.java))
            } catch (e: Exception) {
                Log.e(TAG, "onTaskRemoved start failed", e)
            }
            scheduleRestart(500)
        } catch (e: Exception) {
            Log.e(TAG, "onTaskRemoved restart failed", e)
        }
        super.onTaskRemoved(rootIntent)
    }

    /**
     * Restart alarm. Build 215 (audit C): when the exact-alarm permission
     * is granted use setExactAndAllowWhileIdle (no status-bar alarm icon);
     * only without it fall back to setAlarmClock, which needs no exact
     * permission, is always exact, and lets the alarm start a foreground
     * service from the background - the restart that survives a Recents
     * swipe when exact alarms were never granted.
     *
     * Build 226 (batch 4): the PendingIntent is getForegroundService,
     * not getService. A plain getService PendingIntent sent by an alarm
     * is a background service start, which Android 8+ rejects
     * (IllegalStateException) and Android 12+ rejects even harder for
     * foreground-service starts from the background
     * (ForegroundServiceStartNotAllowedException) - so the restart
     * alarm could fire and still never bring the service back.
     * getForegroundService (API 26+, and minSdk is 26) starts it as a
     * foreground service, and onStartCommand already calls
     * startForeground first thing. Exact-alarm permission is checked
     * before setExactAndAllowWhileIdle, with setAlarmClock (no exact
     * permission needed, always exact) and then inexact as fallbacks,
     * so no path throws SecurityException on Android 12+.
     */
    private fun scheduleRestart(delayMs: Long) {
        try {
            val intent = Intent(this, KeepAliveService::class.java)
            val pi = PendingIntent.getForegroundService(
                this, 0, intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val am = getSystemService(ALARM_SERVICE) as AlarmManager
            val at = System.currentTimeMillis() + delayMs
            if (Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()) {
                try {
                    am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
                    return
                } catch (e: Exception) {
                    Log.e(TAG, "exact restart alarm failed, falling back", e)
                }
            }
            try {
                am.setAlarmClock(AlarmManager.AlarmClockInfo(at, openApp()), pi)
                return
            } catch (e: Exception) {
                Log.e(TAG, "setAlarmClock failed, falling back", e)
            }
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
        } catch (e: Exception) {
            Log.e(TAG, "scheduleRestart failed", e)
        }
    }

    companion object {
        /** Wake-up heartbeat alarm action (build 226, deep-sleep checkpoint). */
        private const val ACTION_HEARTBEAT = "com.powerlock.app.HEARTBEAT"

        /** Any component (Watchdog, accessibility service, receiver) can ask for a restart. */
        fun restartSoon(ctx: Context, delayMs: Long) {
            try {
                val intent = Intent(ctx, KeepAliveService::class.java)
                val pi = PendingIntent.getForegroundService(
                    ctx, 0, intent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
                val show = PendingIntent.getActivity(
                    ctx, 0, Intent(ctx, MainActivity::class.java),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
                val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
                val at = System.currentTimeMillis() + delayMs
                // build 215: exact alarm first (no alarm icon), alarm-clock fallback
                // build 226: getForegroundService PI (see scheduleRestart) -
                // a getService PI from an alarm is a rejected background start
                var armed = false
                if (Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()) {
                    try {
                        am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
                        armed = true
                    } catch (e: Exception) {
                        Log.e(TAG, "restartSoon exact alarm failed", e)
                    }
                }
                if (!armed) {
                    try {
                        am.setAlarmClock(AlarmManager.AlarmClockInfo(at, show), pi)
                    } catch (e: Exception) {
                        Log.e(TAG, "restartSoon alarm-clock failed", e)
                        am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "restartSoon failed", e)
            }
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(finishTask)
        handler.removeCallbacks(heartbeatTask)
        try {
            // system stopped the service (e.g. notification dismissed): come back
            scheduleRestart(2000)
        } catch (e: Exception) {
            Log.e(TAG, "onDestroy restart failed", e)
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
