package com.f0x1d.logfox.feature.preferences.presentation.service

import com.f0x1d.logfox.feature.terminals.api.base.TerminalType

internal data class PreferencesServiceViewState(
    /** What the switch should show: the pending choice wins while a switch is in progress. */
    val selectedTerminalType: TerminalType,
    val terminalNames: List<String>,
    /** True while the user-picked backend is waiting for the restart confirmation. */
    val switching: Boolean = false,
)
