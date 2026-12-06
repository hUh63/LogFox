package com.f0x1d.logfox.feature.logging.presentation.service

import com.f0x1d.logfox.core.tea.ReduceResult
import com.f0x1d.logfox.core.tea.Reducer
import com.f0x1d.logfox.core.tea.noSideEffects
import com.f0x1d.logfox.core.tea.withSideEffects
import javax.inject.Inject

internal class LoggingServiceReducer @Inject constructor() :
    Reducer<LoggingServiceState, LoggingServiceCommand, LoggingServiceSideEffect> {

    override fun reduce(
        state: LoggingServiceState,
        command: LoggingServiceCommand,
    ): ReduceResult<LoggingServiceState, LoggingServiceSideEffect> = when (command) {
        is LoggingServiceCommand.StartLogging -> {
            if (state.isLoggingActive) {
                state.noSideEffects()
            } else {
                state.withSideEffects(LoggingServiceSideEffect.SelectTerminal)
            }
        }

        is LoggingServiceCommand.TerminalSelected -> {
            val terminal = command.terminal
            state.copy(
                currentTerminal = terminal,
                isLoggingActive = true,
            ).withSideEffects(
                LoggingServiceSideEffect.StartLogCollection(terminal),
                LoggingServiceSideEffect.ScheduleLogUpdates,
            )
        }

        is LoggingServiceCommand.StopLogging -> {
            val terminal = state.currentTerminal
            if (terminal != null) {
                state.copy(isLoggingActive = false).withSideEffects(
                    LoggingServiceSideEffect.StopLogCollection,
                    LoggingServiceSideEffect.CancelLogUpdates,
                    LoggingServiceSideEffect.NotifyLoggingStopped,
                    LoggingServiceSideEffect.ExitTerminal(terminal),
                )
            } else {
                state.copy(isLoggingActive = false).noSideEffects()
            }
        }

        is LoggingServiceCommand.RestartLogging -> {
            // One effect, executed in order: collection stop -> terminal exit -> select
            state.copy(isLoggingActive = false).withSideEffects(
                LoggingServiceSideEffect.RestartLogging(state.currentTerminal),
            )
        }

        is LoggingServiceCommand.EnsureLogging -> {
            // Only heals an already-active session. A session the user stopped must stay
            // stopped; "logging restarted by itself when I opened the app" is worse than the
            // bug this fixes.
            if (state.isLoggingActive) {
                // Also re-arm the buffer -> UI push loop. It is the only thing that ever
                // delivers new lines to the list, and it can be gone while the collection
                // job still runs (e.g. the service was recreated while the activity stayed
                // in the foreground). Both effects are idempotent.
                state.withSideEffects(
                    LoggingServiceSideEffect.EnsureLogCollection,
                    LoggingServiceSideEffect.ScheduleLogUpdates,
                )
            } else {
                state.noSideEffects()
            }
        }

        is LoggingServiceCommand.ClearLogs -> {
            state.withSideEffects(LoggingServiceSideEffect.ClearLogs)
        }

        is LoggingServiceCommand.KillService -> {
            val terminal = state.currentTerminal
            val sideEffects = buildList {
                add(LoggingServiceSideEffect.StopLogCollection)
                add(LoggingServiceSideEffect.CancelLogUpdates)
                add(LoggingServiceSideEffect.NotifyLoggingStopped)
                if (terminal != null) {
                    add(LoggingServiceSideEffect.ExitTerminal(terminal))
                }
                add(LoggingServiceSideEffect.PerformKillService)
            }
            state.copy(isLoggingActive = false).withSideEffects(*sideEffects.toTypedArray())
        }

        is LoggingServiceCommand.TerminalFallback -> {
            // Exiting the old terminal and starting the new one is one ordered step now
            state.copy(currentTerminal = command.newTerminal).withSideEffects(
                LoggingServiceSideEffect.SwitchTerminal(
                    previous = state.currentTerminal,
                    new = command.newTerminal,
                ),
            )
        }

        is LoggingServiceCommand.LoggingError -> {
            state.withSideEffects(
                LoggingServiceSideEffect.HandleLoggingError(
                    error = command.error,
                    terminal = command.terminal,
                ),
            )
        }

        is LoggingServiceCommand.LoggingFlowCompleted -> {
            // Logging flow completed normally (e.g., terminal process ended)
            // Restart the logging flow if still active
            val terminal = state.currentTerminal
            if (state.isLoggingActive && terminal != null) {
                state.withSideEffects(
                    LoggingServiceSideEffect.StartLogCollection(terminal),
                )
            } else {
                state.noSideEffects()
            }
        }

        is LoggingServiceCommand.ShowToast -> {
            state.withSideEffects(LoggingServiceSideEffect.ShowToast(command.message))
        }
    }
}
