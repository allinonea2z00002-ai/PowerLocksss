package com.powerlock.app

import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Device Admin receiver for the uninstall block. It does nothing on its own:
 * the protection comes from Android itself — while this admin is active, the
 * app cannot be uninstalled until the admin is removed first (in system
 * Settings, or from the in-app button when no lock is running).
 *
 * Note: the Device Admin API is deprecated, but it still works for this
 * purpose on current Android versions. The implementation is deliberately
 * minimal: no policies are requested, no lock/wipe is ever used.
 */
class DeviceAdmin : DeviceAdminReceiver() {
    override fun onEnabled(context: Context, intent: Intent) {
        Log.e(TAG, "device admin enabled")
        super.onEnabled(context, intent)
    }

    /** Build 202 (audit B): Android cannot be stopped from removing
     *  the admin in Settings, but the user is warned first — and if a
     *  lock is running the warning says so plainly. */
    override fun onDisableRequested(context: Context, intent: Intent): CharSequence {
        return try {
            L.load(context)
            if (Store.isActive(context) || Store.isLocProtecting(context)) {
                L.t(
                    "A lock is running. Removing this lets PowerLock 2 be uninstalled and ends the protection.",
                    "লক চলছে। এটি সরালে PowerLock 2 আনইনস্টল করা যাবে আর সুরক্ষা শেষ হয়ে যাবে।"
                )
            } else {
                L.t(
                    "Removing this lets PowerLock 2 be uninstalled.",
                    "এটি সরালে PowerLock 2 আনইনস্টল করা যাবে।"
                )
            }
        } catch (e: Exception) {
            "Removing this lets PowerLock 2 be uninstalled."
        }
    }

    override fun onDisabled(context: Context, intent: Intent) {
        Log.e(TAG, "device admin disabled")
        try {
            if (Store.isActive(context) || Store.isLocProtecting(context)) {
                L.load(context)
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
                nm.createNotificationChannel(
                    android.app.NotificationChannel("powerlock_alert", "Boundary alerts", android.app.NotificationManager.IMPORTANCE_DEFAULT)
                )
                val nb = android.app.Notification.Builder(context, "powerlock_alert")
                    .setSmallIcon(android.R.drawable.ic_lock_lock)
                    .setContentTitle(L.t("Uninstall protection removed", "আনইনস্টল সুরক্ষা সরানো হয়েছে"))
                    .setContentText(L.t("Device admin was removed while a lock is running.", "লক চলাকালীন ডিভাইস অ্যাডমিন সরানো হয়েছে।"))
                    .setAutoCancel(true)
                nm.notify(9, nb.build())
            }
        } catch (e: Exception) {
            Log.e(TAG, "device admin disabled notify failed", e)
        }
        super.onDisabled(context, intent)
    }
}

object UninstallBlock {

    private fun component(ctx: Context): ComponentName = ComponentName(ctx, DeviceAdmin::class.java)

    private fun dpm(ctx: Context): DevicePolicyManager =
        ctx.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager

    /** True while the app is an active device admin (uninstall is blocked). */
    fun isActive(ctx: Context): Boolean {
        return try {
            dpm(ctx).isAdminActive(component(ctx))
        } catch (e: Exception) {
            Log.e(TAG, "device admin check failed", e)
            false
        }
    }

    /** The system flow that asks the user to make the app a device admin. */
    fun enableIntent(ctx: Context): Intent {
        return Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN)
            .putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, component(ctx))
            .putExtra(
                DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                L.t(
                    "PowerLock 2 will prevent its own uninstall while this is active. Remove the admin in Settings to uninstall.",
                    "এটি চালু থাকলে PowerLock 2 নিজের আনইনস্টল আটকাবে। আনইনস্টল করতে Settings থেকে অ্যাডমিন সরাতে হবে।"
                )
            )
    }

    /** Removes the app as device admin. Returns false when it failed, or
     * when a lock is running (build 141): removing the admin mid-lock
     * would let the app be uninstalled while the lock is on. The in-app
     * button already blocks this in the UI; this check is in the service
     * itself so no caller — in-app or from system Settings via this
     * helper — can remove the admin during a session or while location
     * protection is on. With no lock running it behaves as before. */
    fun remove(ctx: Context): Boolean {
        if (Store.isActive(ctx) || Store.isLocProtecting(ctx)) return false
        return try {
            dpm(ctx).removeActiveAdmin(component(ctx))
            true
        } catch (e: Exception) {
            Log.e(TAG, "device admin remove failed", e)
            false
        }
    }
}
