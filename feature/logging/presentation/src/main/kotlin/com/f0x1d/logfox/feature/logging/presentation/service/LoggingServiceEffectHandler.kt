package com.f0x1d.logfox.feature.logging.presentation.service

import android.content.Context
import com.f0x1d.logfox.core.di.DefaultDispatcher
import com.f0x1d.logfox.core.di.IODispatcher
import com.f0x1d.logfox.core.tea.EffectHandler
import com.f0x1d.logfox.feature.crashes.api.domain.BackfillCrashesUseCase
import com.f0x1d.logfox.feature.crashes.api.domain.FlushPendingCrashesUseCase
import com.f0x1d.logfox.feature.crashes.api.domain.ProcessLogLineCrashesUseCase
import com.f0x1d.logfox.feature.logging.api.domain.AddLogLineUseCase
import com.f0x1d.logfox.feature.logging.api.domain.BroadcastLogEventUseCase
import com.f0x1d.logfox.feature.logging.api.domain.ClearLogsUseCase
import com.f0x1d.logfox.feature.logging.api.domain.CrashBufferDump
import com.f0x1d.logfox.feature.logging.api.domain.GetLastLogUseCase
import com.f0x1d.logfox.feature.logging.api.domain.GetLogsPidFilterUseCase
import com.f0x1d.logfox.feature.logging.api.domain.PublishLogsUseCase
import com.f0x1d.logfox.feature.logging.api.domain.StartLoggingUseCase
import com.f0x1d.logfox.feature.logging.api.domain.SurvivalLogSink
import com.f0x1d.logfox.feature.logging.api.model.LogLine
import com.f0x1d.logfox.feature.preferences.api.domain.logs.GetLogsUpdateIntervalUseCase
import com.f0x1d.logfox.feature.preferences.api.domain.terminal.ShouldFallbackToDefaultTerminalUseCase
import com.f0x1d.logfox.feature.recordings.api.domain.NotifyLoggingStoppedUseCase
import com.f0x1d.logfox.feature.recordings.api.domain.ProcessLogLineRecordingUseCase
import com.f0x1d.logfox.feature.strings.Strings
import com.f0x1d.logfox.feature.terminals.api.base.Terminal
import com.f0x1d.logfox.feature.terminals.api.domain.ExitTerminalUseCase
import com.f0x1d.logfox.feature.terminals.api.domain.GetDefaultTerminalUseCase
import com.f0x1d.logfox.feature.terminals.api.domain.GetSelectedTerminalUseCase
import com.f0x1d.logfox.feature.terminals.api.exception.TerminalNotSupportedException
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject

internal class LoggingServiceEffectHandler @Inject constructor(
    @ApplicationContext private val context: Context,
    private val startLoggingUseCase: StartLoggingUseCase,
    private val addLogLineUseCase: AddLogLineUseCase,
    private val clearLogsUseCase: ClearLogsUseCase,
    private val publishLogsUseCase: PublishLogsUseCase,
    private val getLastLogUseCase: GetLastLogUseCase,
    private val processLogLineCrashesUseCase: ProcessLogLineCrashesUseCase,
    private val flushPendingCrashesUseCase: FlushPendingCrashesUseCase,
    private val backfillCrashesUseCase: BackfillCrashesUseCase,
    private val crashBufferDump: CrashBufferDump,
    private val processLogLineRecordingUseCase: ProcessLogLineRecordingUseCase,
    private val notifyLoggingStoppedUseCase: NotifyLoggingStoppedUseCase,
    private val getSelectedTerminalUseCase: GetSelectedTerminalUseCase,
    private val getDefaultTerminalUseCase: GetDefaultTerminalUseCase,
    private val exitTerminalUseCase: ExitTerminalUseCase,
    private val getLogsUpdateIntervalUseCase: GetLogsUpdateIntervalUseCase,
    private val getLogsPidFilterUseCase: GetLogsPidFilterUseCase,
    private val shouldFallbackToDefaultTerminalUseCase: ShouldFallbackToDefaultTerminalUseCase,
    private val broadcastLogEventUseCase: BroadcastLogEventUseCase,
    private val survivalLogSink: SurvivalLogSink,
    @DefaultDispatcher private val defaultDispatcher: CoroutineDispatcher,
    @IODispatcher private val ioDispatcher: CoroutineDispatcher,
) : EffectHandler<LoggingServiceSideEffect, LoggingServiceCommand> {

    private val effectScope = CoroutineScope(defaultDispatcher + SupervisorJob())

    private var logCollectionJob: Job? = null
    private var logUpdatesJob: Job? = null

    /** Consecutive sessions that ended without delivering a single line, used for back-off. */
    private var emptySessions = 0

    /** Consecutive "backend is not available" retries, used for back-off. */
    private var unsupportedRetries = 0

    /** Guard so a slow crash dump write never overlaps itself across ticks. */
    private val crashFlushRunning = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * Last snapshot handed to the UI. The buffer returns the very same instance while nothing
     * arrived, so an identity check skips the whole update path on an idle tick.
     */

    override suspend fun handle(
        effect: LoggingServiceSideEffect,
        onCommand: suspend (LoggingServiceCommand) -> Unit,
    ) {
        when (effect) {
            is LoggingServiceSideEffect.SelectTerminal -> {
                val terminal = safeSelectedTerminal()

                if (terminal == null) {
                    // Nothing selectable: reporting it beats leaving the service "logging"
                    // with no collector at all
                    Timber.e("No terminal backend available, cannot start logging")
                    onCommand(
                        LoggingServiceCommand.ShowToast(
                            context.getString(Strings.terminal_unavailable_falling_back),
                        )
                    )
                    return
                }

                Timber.d("Selected terminal: $terminal")
                onCommand(LoggingServiceCommand.TerminalSelected(terminal))
            }

            is LoggingServiceSideEffect.StartLogCollection -> {
                Timber.d("Starting log collection with terminal: ${effect.terminal}")

                val lastLog = try {
                    getLastLogUseCase()
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (throwable: Throwable) {
                    Timber.w(throwable, "Reading the last buffered log line failed")
                    null
                }
                val startingId = lastLog?.id?.plus(1) ?: 0L

                // The push loop is independent of the collector: a collector restart must
                // never stop the only thing that delivers the buffer to the UI
                ensureLogUpdates()

                logCollectionJob?.cancel()
                // Collection parses logcat, writes recordings and queries the database:
                // it belongs on the IO pool, and pinning it here is free (no per-line hop)
                logCollectionJob = effectScope.launch(ioDispatcher) {
                    var failed = false
                    var cancelled = false
                    var receivedAny = false

                    // One failing step (full disk, broken recording file, dead receiver)
                    // used to abort the whole collection flow, which stopped logging for good.
                    //
                    // [crashes] is false for lines that come from a recovered gap (the survival
                    // log sink): their crashes are history and go through the backfill entry
                    // point once the gap has been read, not through live per-line detection
                    suspend fun processLine(logLine: LogLine, crashes: Boolean) {
                        receivedAny = true

                        step("store") { addLogLineUseCase(logLine) }
                        if (crashes) step("crashes") { processLogLineCrashesUseCase(logLine) }
                        step("recording") { processLogLineRecordingUseCase(logLine) }
                        step("broadcast") { broadcastLogEventUseCase(logLine) }
                    }

                    var collectionId = startingId
                    var resumeTime = lastLog?.dateAndTime
                    // Compound (timestamp + content) resume cursor: many lines share one
                    // millisecond, so the last line's content is needed to tell a duplicate
                    // replay from a genuinely new line written in that same millisecond
                    var resumeLine = lastLog

                    // Survival sink: a shell/root-hosted logcat ring that keeps writing when
                    // the system kills LogFox under memory pressure. Start/reuse it and feed
                    // what arrived while nobody was reading through the same pipeline before
                    // the live collector starts, so ids stay contiguous and crashes from the
                    // gap are detected and stored.
                    val sinkUp = try {
                        survivalLogSink.ensureStarted(effect.terminal)
                    } catch (cancellation: CancellationException) {
                        throw cancellation
                    } catch (throwable: Throwable) {
                        Timber.w(throwable, "Starting the survival log sink failed")
                        false
                    }

                    if (sinkUp) {
                        // Lines recovered from the sink are a gap, not a live stream: they are
                        // collected here and their crashes are detected once, as a batch, through
                        // the backfill entry point (no log dump, no notification)
                        val recoveredLines = mutableListOf<LogLine>()

                        try {
                            survivalLogSink.recentLines(
                                terminal = effect.terminal,
                                startingId = collectionId,
                                afterTime = lastLog?.dateAndTime,
                                afterLine = lastLog,
                            ).collect { line ->
                                val current = resumeLine
                                if (current == null ||
                                    line.dateAndTime > current.dateAndTime ||
                                    (line.dateAndTime == current.dateAndTime &&
                                        !line.sameRecordAs(current))
                                ) {
                                    resumeLine = line
                                    resumeTime = line.dateAndTime
                                }

                                collectionId = line.id + 1
                                processLine(line, crashes = false)
                                recoveredLines.add(line)
                            }
                        } catch (cancellation: CancellationException) {
                            throw cancellation
                        } catch (throwable: Throwable) {
                            Timber.w(throwable, "Recovering lines from the survival log sink failed")
                        }

                        if (recoveredLines.isNotEmpty()) {
                            runCatching { backfillCrashesUseCase(recoveredLines) }
                                .onFailure {
                                    if (it is CancellationException) throw it

                                    Timber.w(it, "Backfilling crashes from the survival log sink failed")
                                }
                        }
                    }

                    // History from logcat's dedicated `crash` ring: a crash that happened while
                    // nothing was collecting (LogFox killed, service stopped, logging off) is
                    // still there. This used to run *before* the live collector started, so the
                    // dump (spawn + read + its silent-window wait + backfill) sat in front of
                    // the first live line - the "waiting for logs" screen after a launch or a
                    // return from the background. It only feeds the crash list and never touches
                    // the log buffer, so it runs concurrently with the live collection now.
                    // Nothing here is critical: a failing command, an unsupported terminal or an
                    // empty buffer must never delay logging, so every failure is only logged
                    launch {
                        val crashBufferLines = runCatching {
                            crashBufferDump.lines(effect.terminal).toList()
                        }.onFailure {
                            if (it is CancellationException) throw it

                            Timber.w(it, "Reading the logcat crash buffer failed")
                        }.getOrNull()

                        if (crashBufferLines != null && crashBufferLines.isNotEmpty()) {
                            runCatching { backfillCrashesUseCase(crashBufferLines) }
                                .onFailure {
                                    if (it is CancellationException) throw it

                                    Timber.w(it, "Backfilling crashes from the logcat crash buffer failed")
                                }
                        }
                    }

                    try {
                        startLoggingUseCase(
                            terminal = effect.terminal,
                            startingId = collectionId,
                            lastLogTime = resumeTime,
                            // Read once when collection starts: a changed pid filter is applied
                            // by the next start (the settings screen restarts logging)
                            pid = getLogsPidFilterUseCase(),
                        ).catch { throwable ->
                            // Cancellation must stay cancellation, otherwise a normal stop
                            // was reported as an error and triggered an extra restart
                            if (throwable is CancellationException) throw throwable

                            failed = true
                            Timber.e(throwable, "Logging flow error")
                            onCommand(
                                LoggingServiceCommand.LoggingError(
                                    error = throwable,
                                    terminal = effect.terminal,
                                )
                            )
                        }.collect { logLine ->
                            // The flow already runs on the IO dispatcher (flowOn in the
                            // repository) and every use case below either touches memory, a
                            // file or the database. The old `withContext(defaultDispatcher)`
                            // here moved every single log line across threads for nothing.
                            processLine(logLine, crashes = true)
                        }
                    } catch (cancellationException: CancellationException) {
                        cancelled = true
                        throw cancellationException
                    } catch (throwable: Throwable) {
                        // Failure inside collect (not covered by Flow.catch, which only
                        // protects the upstream) used to kill logging silently and forever
                        failed = true
                        Timber.e(throwable, "Logging collection failed")
                        onCommand(
                            LoggingServiceCommand.LoggingError(
                                error = throwable,
                                terminal = effect.terminal,
                            )
                        )
                    } finally {
                        if (receivedAny) emptySessions = 0

                        // Only a clean finish restarts collection; an error path already
                        // schedules its own retry and a cancellation must not restart at all
                        if (!failed && !cancelled) {
                            // A logcat that dies immediately (no READ_LOGS, dead `su` session,
                            // a device whose logcat rejects -T) ends the flow with zero lines
                            // and used to be restarted with no delay: a spawn -> EOF -> spawn
                            // hot loop that burned CPU and collected nothing. Back off,
                            // exponentially, when session after session produces nothing.
                            val delayMs = if (receivedAny) {
                                emptySessions = 0
                                FLOW_RESTART_DELAY_MS
                            } else {
                                emptySessions = (emptySessions + 1).coerceAtMost(MAX_EMPTY_BACKOFF_EXPONENT)
                                (FLOW_RESTART_DELAY_EMPTY_MS shl (emptySessions - 1))
                                    .coerceAtMost(MAX_EMPTY_BACKOFF_MS)
                            }

                            delay(delayMs)

                            onCommand(LoggingServiceCommand.LoggingFlowCompleted)
                        }
                    }
                }
            }

            is LoggingServiceSideEffect.RestartLogging -> {
                Timber.d("Restarting logging, previous terminal: ${effect.previous}")

                logCollectionJob?.cancel()
                logCollectionJob = null

                // Deliberately NOT cancelling logUpdatesJob: switching the backend used to
                // kill the only loop that pushes the buffer to the UI, and the restart then
                // depended on a later command arriving. When that command failed (unknown
                // terminal key, dead root session) the list froze for good - exactly the
                // "switching the backend does nothing" report.
                ensureLogUpdates()

                effect.previous?.let { previous ->
                    try {
                        exitTerminalUseCase(previous)
                    } catch (cancellation: CancellationException) {
                        throw cancellation
                    } catch (throwable: Throwable) {
                        Timber.w(throwable, "Failed to exit the previous terminal")
                    }
                }

                val terminal = safeSelectedTerminal()

                if (terminal == null) {
                    Timber.e("Restart requested but no terminal is available")
                    onCommand(
                        LoggingServiceCommand.ShowToast(
                            context.getString(Strings.terminal_unavailable_falling_back),
                        )
                    )
                } else {
                    onCommand(LoggingServiceCommand.TerminalSelected(terminal))
                }
            }

            is LoggingServiceSideEffect.SwitchTerminal -> {
                Timber.d("Switching terminal: ${effect.previous} -> ${effect.new}")

                logCollectionJob?.cancel()
                logCollectionJob = null

                ensureLogUpdates()

                effect.previous?.let { previous ->
                    try {
                        exitTerminalUseCase(previous)
                    } catch (cancellation: CancellationException) {
                        throw cancellation
                    } catch (throwable: Throwable) {
                        Timber.w(throwable, "Failed to exit the previous terminal")
                    }
                }

                onCommand(LoggingServiceCommand.TerminalSelected(effect.new))
            }

            is LoggingServiceSideEffect.StopLogCollection -> {
                Timber.d("Stopping log collection")
                logCollectionJob?.cancel()
                logCollectionJob = null

                // Explicit stop (stop logging / exit): the detached writer must not keep
                // running behind the user's back. A system kill never comes through here,
                // which is exactly why the writer survives it.
                try {
                    survivalLogSink.stopActive()
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (throwable: Throwable) {
                    Timber.w(throwable, "Failed to stop the survival log sink")
                }
            }

            is LoggingServiceSideEffect.EnsureLogCollection -> {
                ensureLogUpdates()

                // isActive already covers the normal case; a job that ended on its own has
                // already scheduled its own restart, so only a *missing* collector is rebuilt
                if (logCollectionJob?.isActive == true) {
                    Timber.d("Log collection is healthy, nothing to heal")
                    return
                }

                val terminal = safeSelectedTerminal()

                if (terminal == null) {
                    Timber.e("Ensure requested but no terminal is available")
                    return
                }

                Timber.d("Healing a dead log collection with terminal: $terminal")
                onCommand(LoggingServiceCommand.TerminalSelected(terminal))
            }

            is LoggingServiceSideEffect.ClearLogs -> {
                Timber.d("Clearing logs")
                clearLogsUseCase()
            }

            is LoggingServiceSideEffect.ScheduleLogUpdates -> {
                Timber.d("Scheduling log updates")
                ensureLogUpdates()
            }

            is LoggingServiceSideEffect.CancelLogUpdates -> {
                Timber.d("Cancelling log updates")
                // The periodic flusher is going away: settle any crash still inside its
                // collection window so it is stored and notified before logging stops
                step("final-crash-flush") { flushPendingCrashesUseCase(force = true) }
                logUpdatesJob?.cancel()
                logUpdatesJob = null
            }

            is LoggingServiceSideEffect.NotifyLoggingStopped -> {
                Timber.d("Notifying logging stopped")
                notifyLoggingStoppedUseCase()
            }

            is LoggingServiceSideEffect.ExitTerminal -> {
                Timber.d("Exiting terminal: ${effect.terminal}")
                exitTerminalUseCase(effect.terminal)
            }

            is LoggingServiceSideEffect.HandleLoggingError -> {
                val error = effect.error
                val terminal = effect.terminal

                when {
                    error is TerminalNotSupportedException -> {
                        // Both lookups can throw (unknown preference key, terminal map without
                        // the default); an uncaught one used to end the whole handler command
                        val shouldFallback = try {
                            shouldFallbackToDefaultTerminalUseCase()
                        } catch (cancellation: CancellationException) {
                            throw cancellation
                        } catch (throwable: Throwable) {
                            Timber.w(throwable, "Reading the terminal fallback preference failed")
                            false
                        }
                        val fallback = if (shouldFallback) {
                            try {
                                getDefaultTerminalUseCase()
                            } catch (cancellation: CancellationException) {
                                throw cancellation
                            } catch (throwable: Throwable) {
                                Timber.w(throwable, "Resolving the default terminal failed")
                                null
                            }
                        } else {
                            null
                        }

                        if (fallback != null) {
                            unsupportedRetries = 0

                            val message = context.getString(Strings.terminal_unavailable_falling_back)
                            onCommand(LoggingServiceCommand.ShowToast(message))
                            onCommand(
                                LoggingServiceCommand.TerminalFallback(
                                    newTerminal = fallback,
                                )
                            )
                        } else {
                            // Nothing to fall back to (the user pinned this backend). Retry,
                            // but not every 10 s forever: an unavailable backend used to be
                            // re-probed for the whole session, and on Shizuku that probe waited
                            // for the permission dialog each time. Back off instead.
                            unsupportedRetries = (unsupportedRetries + 1)
                                .coerceAtMost(MAX_UNSUPPORTED_BACKOFF_EXPONENT)

                            delay(
                                (RETRY_DELAY_MS shl (unsupportedRetries - 1))
                                    .coerceAtMost(MAX_UNSUPPORTED_BACKOFF_MS),
                            )

                            onCommand(
                                LoggingServiceCommand.TerminalSelected(terminal)
                            )
                        }
                    }
                    error is CancellationException -> {
                        // Ignore cancellation
                    }
                    else -> {
                        val message = context.getString(
                            Strings.error,
                            error.localizedMessage ?: error.message ?: "Unknown error",
                        )
                        onCommand(LoggingServiceCommand.ShowToast(message))
                        error.printStackTrace()
                        // Wait and retry
                        delay(RETRY_DELAY_MS)
                        onCommand(
                            LoggingServiceCommand.TerminalSelected(terminal)
                        )
                    }
                }
            }

            // UI side effects - handled by Service, ignored here
            is LoggingServiceSideEffect.ShowToast -> Unit
            is LoggingServiceSideEffect.PerformKillService -> Unit
        }
    }

    override fun close() {
        logCollectionJob?.cancel()
        logCollectionJob = null
        logUpdatesJob?.cancel()
        logUpdatesJob = null
        // One-shot launches (e.g. crash flush) run in effectScope; without this they kept
        // running after the handler was closed and could still write/notify post-stop
        effectScope.coroutineContext.cancelChildren()
    }

    /**
     * Starts the buffer -> UI push loop unless it is already running.
     *
     * Idempotent on purpose: this loop is the only path that ever delivers log lines to the
     * UI, MCP server and floating window, so it must not be tied to any one collector or
     * terminal switch. Previously every restart cancelled it and relied on the *next* command
     * to bring it back; when that command failed the list stayed frozen until the app was
     * killed, which is exactly the "logs stop updating after switching backend / returning
     * from background" report.
     */
    private fun ensureLogUpdates() {
        if (logUpdatesJob?.isActive == true) return

        logUpdatesJob = effectScope.launch {
            while (true) {
                // Publish first, then sleep: the previous loop slept a full interval before its
                // first snapshot, so the very first lines after a start / resume (and the first
                // tick after "clear logs") waited up to the whole update interval before they
                // could appear. An idle tick is a single identity check in the coordinator.
                step("snapshot") {
                    // Never log here: this loop runs every ~300 ms and logcat has no
                    // pid exclusion, so a line written here is collected right back,
                    // updates the list, and produces another line - a self-feeding
                    // loop that floods the log list and starves the UI.
                    //
                    // Snapshot + publish run under the coordinator's lock together with
                    // "clear logs" (a pre-clear snapshot could otherwise be written back
                    // right after the clear) and skip idle ticks by snapshot identity.
                    publishLogsUseCase()
                }

                // A crash whose process died and nothing else logged stayed
                // "collecting" forever: it was neither stored nor notified until some
                // unrelated line arrived. This tick completes stale collections.
                // Running it on this loop made a multi-MB dump write pause log pushes for
                // hundreds of ms; fire it on the effect scope instead (one at a time).
                if (crashFlushRunning.compareAndSet(false, true)) {
                    effectScope.launch {
                        try {
                            flushPendingCrashesUseCase()
                        } catch (cancellation: CancellationException) {
                            throw cancellation
                        } catch (throwable: Throwable) {
                            Timber.w(throwable, "Log pipeline step 'crash-flush' failed")
                        } finally {
                            crashFlushRunning.set(false)
                        }
                    }
                }

                // Reading the interval used to sit outside any protection: one bad
                // preference value killed the only loop that ever pushes logs to the
                // UI, so the list froze until the app was restarted
                val interval = try {
                    getLogsUpdateIntervalUseCase().coerceAtLeast(MIN_UPDATE_INTERVAL_MS)
                } catch (cancellationException: CancellationException) {
                    throw cancellationException
                } catch (throwable: Throwable) {
                    Timber.w(throwable, "Failed to read logs update interval")
                    MIN_UPDATE_INTERVAL_MS
                }

                delay(interval)
            }
        }
    }

    /**
     * Resolves the backend to collect from without ever throwing.
     *
     * `getSelectedTerminalUseCase()` is `Map.getValue(preference)`: a stale/unknown key (an
     * older build, a hand-edited preferences file) or a terminal missing from the map threw
     * NoSuchElementException inside the effect handler, which is caught by the Store and ends
     * that command - so the whole switch silently did nothing.
     */
    private fun safeSelectedTerminal(): Terminal? {
        val selected = try {
            getSelectedTerminalUseCase()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (throwable: Throwable) {
            Timber.e(throwable, "Selected terminal is unavailable")
            null
        }

        if (selected != null) return selected

        return try {
            getDefaultTerminalUseCase()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (throwable: Throwable) {
            Timber.e(throwable, "Default terminal is unavailable")
            null
        }
    }

    companion object {
        private const val RETRY_DELAY_MS = 10_000L
        private const val MIN_UPDATE_INTERVAL_MS = 50L

        /** Back-off before restarting a session that ended normally. */
        private const val FLOW_RESTART_DELAY_MS = 1_000L

        /** Back-off for a session that never delivered a single line. */
        private const val FLOW_RESTART_DELAY_EMPTY_MS = 5_000L

        /** Cap for the exponential empty-session back-off. */
        private const val MAX_EMPTY_BACKOFF_MS = 30_000L

        /** 5s, 10s, 20s, then the cap. */
        private const val MAX_EMPTY_BACKOFF_EXPONENT = 4

        /** Back-off for a backend that stays unavailable: 10 s, 20 s, 40 s, 80 s, then the cap. */
        private const val MAX_UNSUPPORTED_BACKOFF_MS = 120_000L
        private const val MAX_UNSUPPORTED_BACKOFF_EXPONENT = 4
    }

    // Keeps the log pipeline alive when a single step fails: rethrows cancellation only
    private suspend fun step(name: String, block: suspend () -> Unit) {
        try {
            block()
        } catch (cancellationException: CancellationException) {
            throw cancellationException
        } catch (throwable: Throwable) {
            Timber.w(throwable, "Log pipeline step '%s' failed", name)
        }
    }
}
