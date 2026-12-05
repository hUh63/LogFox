package com.f0x1d.logfox.feature.logging.presentation.service

import com.f0x1d.logfox.feature.terminals.api.base.Terminal

internal sealed interface LoggingServiceSideEffect {
    // Business logic (handled by EffectHandler)
    data object SelectTerminal : LoggingServiceSideEffect
    data class StartLogCollection(val terminal: Terminal) : LoggingServiceSideEffect
    data object StopLogCollection : LoggingServiceSideEffect

    /**
     * Make sure a collector is alive without restarting a healthy one.
     *
     * Sent when the app comes back to the foreground: a foreground service can be destroyed
     * by an aggressive ROM while the process survives, and nothing else would ever notice -
     * the UI kept showing the last snapshot forever.
     */
    data object EnsureLogCollection : LoggingServiceSideEffect

    data object ClearLogs : LoggingServiceSideEffect
    data object ScheduleLogUpdates : LoggingServiceSideEffect
    data object CancelLogUpdates : LoggingServiceSideEffect
    data object NotifyLoggingStopped : LoggingServiceSideEffect
    data class ExitTerminal(val terminal: Terminal) : LoggingServiceSideEffect

    /**
     * Restart on whatever terminal is selected now.
     *
     * Stop/exit/select used to be three separate side effects, and the Store runs handlers
     * concurrently - so the new collection could be started *before* the old terminal was
     * exited. With one terminal instance (root/Shizuku are singletons) that exit then killed
     * the collection that had just been started, and logging never resumed after a restart.
     */
    data class RestartLogging(val previous: Terminal?) : LoggingServiceSideEffect

    /**
     * Fallback to another terminal. Same reasoning as [RestartLogging]: exiting the previous
     * terminal and starting the new one must happen in this order, inside one handler.
     */
    data class SwitchTerminal(val previous: Terminal?, val new: Terminal) : LoggingServiceSideEffect
    data class HandleLoggingError(val error: Throwable, val terminal: Terminal) : LoggingServiceSideEffect

    // UI side effects (handled by Service)
    data class ShowToast(val message: String) : LoggingServiceSideEffect
    data object PerformKillService : LoggingServiceSideEffect
}
