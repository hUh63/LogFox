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
            // Store runs separate commands' side effects concurrently: an older support check
            // can still be in flight. Bumping the generation invalidates it in either branch.
            val nextCheckId = state.selectionCheckId + 1

            if (state.selectedTerminalType == command.type) {
                // Already active: tapping the selected switch must neither save nor restart
                // the logging service, and any in-flight check for another backend is obsolete.
                state.copy(
                    selectionCheckId = nextCheckId,
                    checkingTerminalType = null,
                ).noSideEffects()
            } else {
                // Different terminal, check if it's supported
                state.copy(
                    selectionCheckId = nextCheckId,
                    checkingTerminalType = command.type,
                ).withSideEffects(
                    PreferencesServiceSideEffect.CheckTerminalSupport(command.type, requestId = nextCheckId),
                )
            }
        }

        is PreferencesServiceCommand.TerminalSupported -> {
            if (!state.isCurrentCheck(command.type, command.requestId)) {
                // Late result from an older selection (or an already-answered check): discard.
                state.noSideEffects()
            } else {
                // Only remembered, not saved: the backend becomes effective (and persisted) when
                // the user accepts the restart. Saving here made "No" a lie.
                state.copy(
                    pendingTerminalType = command.type,
                    checkingTerminalType = null,
                ).withSideEffects(
                    PreferencesServiceSideEffect.ShowTerminalChangedToast,
                    PreferencesServiceSideEffect.ShowTerminalRestartDialog,
                )
            }
        }

        is PreferencesServiceCommand.TerminalNotSupported -> {
            if (!state.isCurrentCheck(command.type, command.requestId)) {
                state.noSideEffects()
            } else {
                state.copy(
                    checkingTerminalType = null,
                ).withSideEffects(
                    PreferencesServiceSideEffect.ShowTerminalUnavailableToast(command.type),
                )
            }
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
                    selectionCheckId = state.selectionCheckId + 1,
                    checkingTerminalType = null,
                ).withSideEffects(
                    PreferencesServiceSideEffect.ApplyTerminalType(pending),
                )
            }
        }

        is PreferencesServiceCommand.CancelRestartLogging -> {
            // Drop the pending choice and invalidate any in-flight support check so a late
            // result cannot pop the dialog open again after the user cancelled.
            state.copy(
                pendingTerminalType = null,
                selectionCheckId = state.selectionCheckId + 1,
                checkingTerminalType = null,
            ).noSideEffects()
        }
    }

    private fun PreferencesServiceState.isCurrentCheck(type: TerminalType, requestId: Long): Boolean =
        requestId == selectionCheckId &&
            checkingTerminalType == type &&
            selectedTerminalType != type
}
