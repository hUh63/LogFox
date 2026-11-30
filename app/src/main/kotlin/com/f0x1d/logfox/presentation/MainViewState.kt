package com.f0x1d.logfox.presentation

internal data class MainViewState(
    val askedNotificationsPermission: Boolean,
    val notificationSettingsHintShown: Boolean,
    val openCrashesOnStartup: Boolean,
)
