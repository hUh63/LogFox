package com.f0x1d.logfox.feature.preferences.presentation.service

import com.f0x1d.logfox.feature.terminals.api.base.TerminalType

internal data class PreferencesServiceState(
    /** Backend currently saved and in use. */
    val selectedTerminalType: TerminalType,
    /**
     * Backend the user just picked, waiting for the "restart now?" confirmation.
     *
     * The old flow saved the new value before the dialog was even answered, so choosing "No"
     * left the screen claiming a backend that the logging service was not using - "the switch
     * does not work" until the next restart.
     */
    val pendingTerminalType: TerminalType? = null,
    val terminalNames: List<String>,
    /** Monotonic generation of the latest terminal-selection support check. */
    val selectionCheckId: Long = 0L,
    /** Backend whose support check is currently in flight, if any. */
    val checkingTerminalType: TerminalType? = null,
)
