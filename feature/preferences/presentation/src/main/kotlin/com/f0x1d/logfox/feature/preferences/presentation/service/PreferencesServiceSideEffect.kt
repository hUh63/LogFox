package com.f0x1d.logfox.feature.preferences.presentation.service

import com.f0x1d.logfox.feature.terminals.api.base.TerminalType

internal sealed interface PreferencesServiceSideEffect {
    // Business logic side effects - handled by EffectHandler
    data object LoadPreferences : PreferencesServiceSideEffect
    data class CheckTerminalSupport(val type: TerminalType, val requestId: Long = 0L) : PreferencesServiceSideEffect
    data object RestartLogging : PreferencesServiceSideEffect

    /**
     * Persist the new backend and then restart logging, in this order and in one handler.
     *
     * These used to be two independent effects and the Store runs effects concurrently: the
     * restart could reach the service before the preference was written, so the service
     * re-read the *old* backend and the switch silently did nothing.
     */
    data class ApplyTerminalType(val type: TerminalType) : PreferencesServiceSideEffect

    // UI side effects - handled by Fragment
    data object ShowTerminalChangedToast : PreferencesServiceSideEffect
    data object ShowTerminalRestartDialog : PreferencesServiceSideEffect
    data class ShowTerminalUnavailableToast(val type: TerminalType) : PreferencesServiceSideEffect
    data object ShowAndroid13WarningDialog : PreferencesServiceSideEffect
}
