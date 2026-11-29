package com.powerlock.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings

/**
 * Dial *#*#1#*#* in the phone dialer to open PowerLock 2, even with the
 * launcher icon hidden. The dialer broadcasts
 * android.provider.Telephony.SECRET_CODE (data android_secret_code://1).
 *
 * Build 141: Android 10+ silently blocks startActivity() from a broadcast
 * receiver unless the app has a visible window or the "display over other
 * apps" permission, with no exception thrown — so the code appeared to do
 * nothing. Now the receiver (1) writes a Diagnostics line proving the
 * broadcast arrived, (2) still tries the direct launch, and (3) when the
 * direct launch is not allowed it posts a high-priority "Tap to open"
 * notification — a notification tap is always allowed to start the app.
 */
class SecretCodeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val canOverlay = try { Settings.canDrawOverlays(context) } catch (_: Exception) { false }
        try {
            Extra.logAttempt(context, "diag", context.packageName, "secret code received (overlay permission: " + canOverlay + ")")
        } catch (_: Exception) { }
        val open = Intent(context, MainActivity::class.java)
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        try {
            context.startActivity(open)
        } catch (_: Exception) { }
        // Direct launch is only certain with the overlay permission; otherwise
        // always offer the notification so the user is never left with nothing.
        if (!canOverlay) {
            try {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                if (Build.VERSION.SDK_INT >= 26) {
                    nm.createNotificationChannel(
                        NotificationChannel("powerlock_open", "Open PowerLock", NotificationManager.IMPORTANCE_HIGH)
                    )
                }
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                val pi = PendingIntent.getActivity(context, 4101, open, flags)
                val b = if (Build.VERSION.SDK_INT >= 26) android.app.Notification.Builder(context, "powerlock_open")
                else android.app.Notification.Builder(context)
                b.setSmallIcon(android.R.drawable.ic_lock_idle_lock)
                    .setContentTitle("PowerLock 2")
                    .setContentText("Tap to open")
                    .setContentIntent(pi)
                    .setAutoCancel(true)
                nm.notify(4101, b.build())
            } catch (_: Exception) { }
        }
    }
}
