package com.f0x1d.logfox.feature.preferences.presentation.service

import com.f0x1d.logfox.core.compat.isAtLeastAndroid13
import com.f0x1d.logfox.core.tea.ReduceResult
import com.f0x1d.logfox.core.tea.Reducer
import com.f0x1d.logfox.core.tea.noSideEffects
import com.f0x1d.logfox.core.tea.withSideEffects
import com.f0x1d.logfox.feature.terminals.api.base.TerminalType
import javax.inject.Inject

internal class PreferencesServiceReducer @Inject constructor() : Reducer<PreferencesServiceState, PreferencesServiceCommand, PreferencesServiceSideEffect> {

    override fun reduce(
        state: PreferencesServiceState,
        command: PreferencesServiceCommand,
    ): ReduceResult<PreferencesServiceState, PreferencesServiceSideEffect> = when (command) {
        is PreferencesServiceCommand.Load -> {
            state.withSideEffects(PreferencesServiceSideEffect.LoadPreferences)
        }

        is PreferencesServiceCommand.PreferencesLoaded -> {
            state.copy(
                selectedTerminalType = command.selectedTerminalType,
                terminalNames = command.terminalNames,
            ).noSideEffects()
        }

        is PreferencesServiceCommand.TerminalSelected -> {
            if (state.selectedTerminalType == command.type) {
                // Already active: tapping the selected switch must neither save nor restart
                // the logging service (it did, and a stray tap silently restarted capture)
                state.noSideEffects()
            } else {
                // Different terminal, check if it's supported
                state.withSideEffects(
                    PreferencesServiceSideEffect.CheckTerminalSupport(command.type),
                )
            }
        }

        is PreferencesServiceCommand.TerminalSupported -> {
            // Only remembered, not saved: the backend becomes effective (and persisted) when
            // the user accepts the restart. Saving here made "No" a lie.
            state.copy(
                pendingTerminalType = command.type,
            ).withSideEffects(
                PreferencesServiceSideEffect.ShowTerminalChangedToast,
                PreferencesServiceSideEffect.ShowTerminalRestartDialog,
            )
        }

        is PreferencesServiceCommand.TerminalNotSupported -> {
            state.withSideEffects(
                PreferencesServiceSideEffect.ShowTerminalUnavailableToast(command.type),
            )
        }

        is PreferencesServiceCommand.StartOnBootChanged -> {
            val isDefaultTerminal = state.selectedTerminalType == TerminalType.Default
            if (isAtLeastAndroid13 && command.enabled && isDefaultTerminal) {
                state.withSideEffects(PreferencesServiceSideEffect.ShowAndroid13WarningDialog)
            } else {
                state.noSideEffects()
            }
        }

        is PreferencesServiceCommand.ShowLogsFromAppLaunchChanged -> {
            if (!command.enabled) {
                state.withSideEffects(PreferencesServiceSideEffect.RestartLogging)
            } else {
                state.noSideEffects()
            }
        }

        is PreferencesServiceCommand.ConfirmRestartLogging -> {
            val pending = state.pendingTerminalType

            if (pending == null) {
                // Dialog answered after the state moved on (e.g. another selection): nothing
                // to apply
                state.noSideEffects()
            } else {
                state.copy(
                    selectedTerminalType = pending,
                    pendingTerminalType = null,
                ).withSideEffects(
                    PreferencesServiceSideEffect.ApplyTerminalType(pending),
                )
            }
        }

        is PreferencesServiceCommand.CancelRestartLogging -> {
            // Drop the pending choice so the switch falls back to the backend that is really
            // in use
            state.copy(pendingTerminalType = null).noSideEffects()
        }
    }
}
