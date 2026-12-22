package com.f0x1d.logfox.feature.preferences.presentation.service.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings

/**
 * Battery optimization ("do not kill my logcat") helpers for the service settings screen.
 *
 * The state lives in the system, not in our preferences: `PowerManager.isIgnoringBatteryOptimizations`
 * is the only source of truth, so it is read on every resume instead of being cached. LogFox has no
 * foreground-independent guarantee otherwise - a device that optimizes the app may stop the logging
 * service in the background and the user sees "the logs just stop".
 */
internal object BatteryOptimization {

    /**
     * True when the system is already told to leave the app alone.
     *
     * Falls back to `false` when the service/API is unavailable on this device: that only means the
     * summary shows the "not ignored" hint, which is the harmless direction to be wrong in.
     */
    fun isIgnoring(context: Context): Boolean {
        val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            ?: return false

        return runCatching { powerManager.isIgnoringBatteryOptimizations(context.packageName) }
            .getOrDefault(false)
    }

    /**
     * Intent for the system battery optimization UI.
     *
     * - already ignored: the full list from the settings (`ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS`),
     *   which is the only place where the entry can be removed again;
     * - not ignored: the direct "allow to run in the background?" dialog
     *   (`ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`, needs REQUEST_IGNORE_BATTERY_OPTIMIZATIONS
     *   in the manifest). Callers must still handle a missing activity and fall back to [settingsIntent].
     */
    @SuppressLint("BatteryLife")
    fun requestIntent(context: Context, ignored: Boolean): Intent = if (ignored) {
        settingsIntent()
    } else {
        Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.parse("package:${context.packageName}"),
        )
    }

    /** The battery optimization list, available without any permission. */
    fun settingsIntent(): Intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
}
