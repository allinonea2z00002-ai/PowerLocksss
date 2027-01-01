package com.powerlock.app

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager

/**
 * Build 264: hide the launcher icon while a lock is actually
 * protecting, show it again the moment protection ends.
 *
 * Mechanism: the launcher entry is an activity-alias
 * (.LauncherAlias -> .MainActivity) declared enabled in the
 * manifest. MainActivity itself carries no LAUNCHER category,
 * so disabling the alias removes the only home-screen / drawer
 * icon. MainActivity is never disabled: the lock notification,
 * the widget and every internal explicit intent still open the
 * app while the icon is hidden. Settings' app list still shows
 * PowerLock 2 (Android always lists installed apps there); the
 * App-info guard, the final uninstall-confirm guard and Device
 * Admin guard that path exactly as before.
 *
 * When: ONLY while protecting — a running timer lock, an
 * engaged location session, or location protection
 * (Store.isSessionProtecting / Store.isLocProtecting). An armed
 * location session (given, not yet engaged) does NOT hide the
 * icon; it hides when the session engages.
 *
 * Restore safety: [sync] recomputes the icon state from the
 * real lock state and is called at every lock transition
 * (start, engage, stop, expiry, location end), on boot / app
 * update (BootReceiver), from the 15-minute Watchdog, on
 * KeepAlive start + heartbeat, on accessibility service
 * connect / state change, and on app open. So a lock that ends
 * while the process is dead, or an update installed over a
 * hidden icon, still gets the icon back at the next of those
 * points — the icon is never left hidden with no lock. The
 * component state is only written when it actually differs, so
 * repeated syncs are cheap no-ops.
 */
object IconHide {

    private fun alias(ctx: Context): ComponentName =
        ComponentName(ctx.packageName, ctx.packageName + ".LauncherAlias")

    /** True while a lock is actually protecting (not merely armed). */
    fun protecting(ctx: Context): Boolean =
        Store.isSessionProtecting(ctx) || Store.isLocProtecting(ctx)

    /** Recompute from the real lock state and apply. Safe anywhere. */
    fun sync(ctx: Context) {
        try {
            apply(ctx, protecting(ctx))
        } catch (_: Exception) {
        }
    }

    /**
     * Apply a known protecting state without re-reading Store.
     * Used by PowerBlockService.readState, which already holds
     * the cached state and runs on every lock-pref write —
     * calling back into Store there could re-enter finalize.
     */
    fun apply(ctx: Context, protecting: Boolean) {
        try {
            val pm = ctx.packageManager
            val comp = alias(ctx)
            val want = if (protecting) {
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            } else {
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            }
            if (pm.getComponentEnabledSetting(comp) == want) return
            pm.setComponentEnabledSetting(
                comp, want, PackageManager.DONT_KILL_APP
            )
        } catch (_: Exception) {
        }
    }

    /**
     * Build 264: the learned own-icon cell (Build 263) is gone
     * with the whole long-press identity system. Delete its
     * persisted keys once so no stale cell data stays behind.
     */
    fun clearLearnedCell(ctx: Context) {
        try {
            val p = Store.settings(ctx)
            if (!p.contains("own_cell_l") && !p.contains("own_cell_pkg")) return
            p.edit()
                .remove("own_cell_l").remove("own_cell_t")
                .remove("own_cell_r").remove("own_cell_b")
                .remove("own_cell_pkg").remove("own_cell_src")
                .remove("own_cell_sw").remove("own_cell_sh")
                .remove("own_cell_at")
                .apply()
        } catch (_: Exception) {
        }
    }
}
