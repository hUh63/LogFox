package com.f0x1d.logfox.feature.logging.presentation.list

import com.f0x1d.logfox.core.di.IODispatcher
import com.f0x1d.logfox.core.tea.EffectHandler
import com.f0x1d.logfox.feature.datetime.api.DateTimeFormatter
import com.f0x1d.logfox.feature.filters.api.domain.GetAllEnabledFiltersFlowUseCase
import com.f0x1d.logfox.feature.logging.api.domain.ExportLogsToUriUseCase
import com.f0x1d.logfox.feature.logging.api.domain.FormatLogLineUseCase
import com.f0x1d.logfox.feature.logging.api.domain.GetCaseSensitiveFlowUseCase
import com.f0x1d.logfox.feature.logging.api.domain.GetLogcatSilentTagUseCase
import com.f0x1d.logfox.feature.logging.api.domain.GetLogsAppendedTotalUseCase
import com.f0x1d.logfox.feature.logging.api.domain.GetLogsFlowUseCase
import com.f0x1d.logfox.feature.logging.api.domain.GetQueryFlowUseCase
import com.f0x1d.logfox.feature.logging.api.domain.GetSearchModeFlowUseCase
import com.f0x1d.logfox.feature.logging.api.domain.GetShowLogValuesFlowUseCase
import com.f0x1d.logfox.feature.logging.api.domain.UpdateSelectedLogLinesUseCase
import com.f0x1d.logfox.feature.logging.api.model.LogSearchMode
import com.f0x1d.logfox.feature.logging.api.model.ShowLogValues
import com.f0x1d.logfox.feature.logging.api.presentation.LoggingServiceDelegate
import com.f0x1d.logfox.feature.preferences.api.domain.logs.GetKeepScreenOnFlowUseCase
import com.f0x1d.logfox.feature.preferences.api.domain.logs.GetLogsExpandedFlowUseCase
import com.f0x1d.logfox.feature.preferences.api.domain.logs.GetLogsTextSizeFlowUseCase
import com.f0x1d.logfox.feature.preferences.api.domain.logs.GetResumeLoggingWithBottomTouchFlowUseCase
import com.f0x1d.logfox.feature.preferences.api.domain.logs.GetSecretsOnlyFlowUseCase
import com.f0x1d.logfox.feature.preferences.api.domain.logs.SetLogsLevelFiltersUseCase
import com.f0x1d.logfox.feature.preferences.api.domain.service.GetLogFileExtensionUseCase
import com.f0x1d.logfox.feature.recordings.api.domain.CreateRecordingFromLinesUseCase
import kotlinx.coroutines.CancellationException
import timber.log.Timber
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import javax.inject.Inject

internal class LogsEffectHandler @Inject constructor(
    private val getLogsFlowUseCase: GetLogsFlowUseCase,
    private val getLogcatSilentTagUseCase: GetLogcatSilentTagUseCase,
    private val getQueryFlowUseCase: GetQueryFlowUseCase,
    private val getCaseSensitiveFlowUseCase: GetCaseSensitiveFlowUseCase,
    private val getSearchModeFlowUseCase: GetSearchModeFlowUseCase,
    private val getAllEnabledFiltersFlowUseCase: GetAllEnabledFiltersFlowUseCase,
    private val updateSelectedLogLinesUseCase: UpdateSelectedLogLinesUseCase,
    private val createRecordingFromLinesUseCase: CreateRecordingFromLinesUseCase,
    private val getShowLogValuesFlowUseCase: GetShowLogValuesFlowUseCase,
    private val getResumeLoggingWithBottomTouchFlowUseCase: GetResumeLoggingWithBottomTouchFlowUseCase,
    private val getLogsTextSizeFlowUseCase: GetLogsTextSizeFlowUseCase,
    private val getLogsExpandedFlowUseCase: GetLogsExpandedFlowUseCase,
    private val getKeepScreenOnFlowUseCase: GetKeepScreenOnFlowUseCase,
    private val getSecretsOnlyFlowUseCase: GetSecretsOnlyFlowUseCase,
    private val getLogsAppendedTotalUseCase: GetLogsAppendedTotalUseCase,
    private val formatLogLineUseCase: FormatLogLineUseCase,
    private val exportLogsToUriUseCase: ExportLogsToUriUseCase,
    private val loggingServiceDelegate: LoggingServiceDelegate,
    private val getLogFileExtensionUseCase: GetLogFileExtensionUseCase,
    private val dateTimeFormatter: DateTimeFormatter,
    private val setLogsLevelFiltersUseCase: SetLogsLevelFiltersUseCase,
    @IODispatcher private val ioDispatcher: CoroutineDispatcher,
) : EffectHandler<LogsSideEffect, LogsCommand> {

    override suspend fun handle(effect: LogsSideEffect, onCommand: suspend (LogsCommand) -> Unit) {
        when (effect) {
            is LogsSideEffect.PersistLevelFilters -> {
                // Preferences writes touch SharedPreferences: never on the main thread
                withContext(ioDispatcher) {
                    setLogsLevelFiltersUseCase(effect.levels.map { it.name }.toSet())
                }
            }

            is LogsSideEffect.CheckLogcatSilent -> {
                onCommand(LogsCommand.LogcatSilentFound(getLogcatSilentTagUseCase()))
            }

            is LogsSideEffect.LoadLogs -> {
                // `combine` holds at most five flows and the query alone now has five inputs
                // (query, case sensitivity, shown values and the persisted search mode): they
                // are combined into one object first, and that flow is combined with the logs
                // and the enabled filters
                val queryParams = combine(
                    getQueryFlowUseCase(),
                    getCaseSensitiveFlowUseCase(),
                    getShowLogValuesFlowUseCase(),
                    getSearchModeFlowUseCase(),
                ) { query, caseSensitive, showLogValues, searchMode ->
                    QueryParams(
                        query = query,
                        caseSensitive = caseSensitive,
                        showLogValues = showLogValues,
                        searchMode = searchMode,
                    )
                }

                combine(
                    getLogsFlowUseCase(),
                    getAllEnabledFiltersFlowUseCase(),
                    queryParams,
                ) { logs, filters, params ->
                    LogsCommand.LogsLoaded(
                        logs = logs,
                        query = params.query,
                        caseSensitive = params.caseSensitive,
                        filters = filters,
                        showLogValues = params.showLogValues,
                        searchMode = params.searchMode,
                        // O(1) read of the buffer's session counter, taken together with the
                        // snapshot it belongs to: the "N new lines" chip is a difference of two
                        // of these samples, so it stays exact while old lines are evicted
                        appendedTotal = getLogsAppendedTotalUseCase(),
                    )
                }
                    // A single failing upstream (a preferences listener that could not be
                    // re-registered after the app came back from the background, a Room query
                    // that hit a closed cursor) used to terminate this combine for good: the
                    // log list then froze even though the service kept collecting, and every
                    // filter/level button appeared to do nothing. Re-subscribe instead - and
                    // also re-subscribe when an upstream *completes* (retryWhen only saw
                    // exceptions, so a preferences flow that ended quietly froze the screen).
                    .restartable(LOGS_RELOAD_RETRY_MS)
                    .collect { command ->
                        // One bad emission (dirty row, formatter failure, ...) must not kill
                        // the only collector of the screen: without this the log list froze
                        // forever.
                        runCatching { onCommand(command) }
                            .onFailure { throwable ->
                                if (throwable is CancellationException) throw throwable
                                Timber.w(throwable, "Logs effect failed")
                            }
                    }
            }

            is LogsSideEffect.ObservePreferences -> {
                // "Keep screen on" and "only credentials & hashes" used to be menu check marks
                // living in this screen's state only; both are settings switches now
                // (Settings -> UI), so they are observed like every other option and the screen
                // follows them live
                combine(
                    getResumeLoggingWithBottomTouchFlowUseCase(),
                    getLogsTextSizeFlowUseCase(),
                    getLogsExpandedFlowUseCase(),
                    getKeepScreenOnFlowUseCase(),
                    getSecretsOnlyFlowUseCase(),
                ) {
                        resumeLoggingWithBottomTouch,
                        textSize,
                        logsExpanded,
                        keepScreenOn,
                        secretsOnly,
                    ->
                    LogsCommand.PreferencesUpdated(
                        resumeLoggingWithBottomTouch = resumeLoggingWithBottomTouch,
                        textSize = textSize,
                        logsExpanded = logsExpanded,
                        keepScreenOn = keepScreenOn,
                        secretsOnly = secretsOnly,
                    )
                }.restartable(LOGS_RELOAD_RETRY_MS).collect { command ->
                    runCatching { onCommand(command) }
                        .onFailure { throwable ->
                            if (throwable is CancellationException) throw throwable
                            Timber.w(throwable, "Logs effect failed")
                        }
                }
            }

            is LogsSideEffect.SyncSelectedLines -> {
                updateSelectedLogLinesUseCase(selectedLines = effect.lines)
            }

            is LogsSideEffect.CreateRecordingFromLines -> {
                createRecordingFromLinesUseCase(lines = effect.lines)
            }

            is LogsSideEffect.ExportLogsTo -> {
                // The write can now fail (unusable URI, storage full, size cap). Reporting
                // that is required, otherwise the export looks successful and produces
                // nothing
                runCatching { exportLogsToUriUseCase(effect.lines, effect.uri) }
                    .onFailure { throwable ->
                        if (throwable is CancellationException) throw throwable
                        Timber.w(throwable, "Logs effect failed")
                        onCommand(LogsCommand.ExportFailed)
                    }
            }

            is LogsSideEffect.PrepareExport -> {
                val filename = "${dateTimeFormatter.formatForExport(System.currentTimeMillis())}.${getLogFileExtensionUseCase()}"
                onCommand(LogsCommand.ExportPickerReady(filename))
            }

            is LogsSideEffect.PrepareSaveCurrentLogs -> {
                val filename = "${dateTimeFormatter.formatForExport(System.currentTimeMillis())}.${getLogFileExtensionUseCase()}"
                onCommand(LogsCommand.SaveCurrentPickerReady(filename))
            }

            is LogsSideEffect.FormatAndCopyLog -> {
                val formattedText = formatLogLineUseCase(
                    logLine = effect.logLine,
                )
                onCommand(LogsCommand.CopyFormattedText(formattedText))
            }

            is LogsSideEffect.FormatAndCopyLogs -> {
                // Same as export: formatting thousands of lines belongs on the IO thread, and
                // one settings snapshot beats 8 preference reads per line
                val formattedText = withContext(ioDispatcher) {
                    formatLogLineUseCase(effect.lines).joinToString("\n")
                }
                onCommand(LogsCommand.CopyFormattedText(formattedText))
            }

            is LogsSideEffect.ClearLogs -> {
                loggingServiceDelegate.clearLogs()
            }

            is LogsSideEffect.RestartLogging -> {
                loggingServiceDelegate.restartLogging()
            }

            is LogsSideEffect.KillService -> {
                loggingServiceDelegate.killService()
            }

            // UI side effects - handled by Fragment
            else -> Unit
        }
    }

    private companion object {
        /** Delay before re-subscribing a combine whose upstream completed exceptionally. */
        const val LOGS_RELOAD_RETRY_MS = 1_000L
    }

    /** The query inputs, bundled so `combine` stays within its five-flow limit. */
    private data class QueryParams(
        val query: String?,
        val caseSensitive: Boolean,
        val showLogValues: ShowLogValues,
        val searchMode: LogSearchMode,
    )
}

/**
 * Re-subscribes to [this] whenever it fails **or completes**.
 *
 * `retryWhen` only saw exceptions: an upstream preferences flow that completed quietly (its
 * SharedPreferences listener can be dropped while the app sits in another screen) ended the
 * combine for good - the list then stopped updating with no error logged anywhere, and the
 * level chips looked dead because the screen was never re-rendered.
 */
private fun <T> Flow<T>.restartable(delayMs: Long): Flow<T> = flow {
    while (true) {
        try {
            this@restartable.collect { emit(it) }
        } catch (cancellationException: CancellationException) {
            throw cancellationException
        } catch (throwable: Throwable) {
            Timber.w(throwable, "Logs effect failed")
        }

        delay(delayMs)
    }
}
