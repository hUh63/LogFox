package com.f0x1d.logfox.presentation

internal data class MainState(
    val askedNotificationsPermission: Boolean,
    /** The one-time "open system settings" hint was already shown. */
    val notificationSettingsHintShown: Boolean,
    val openCrashesOnStartup: Boolean,
)
