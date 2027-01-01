package com.f0x1d.logfox.feature.logging.presentation.list

import android.content.Context
import com.f0x1d.logfox.core.context.asUri
import com.f0x1d.logfox.core.di.IODispatcher
import com.f0x1d.logfox.core.tea.EffectHandler
import com.f0x1d.logfox.feature.crashes.api.diagnosis.DeviceSnapshot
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
import com.f0x1d.logfox.feature.logging.api.export.ExportLogsMeta
import com.f0x1d.logfox.feature.logging.api.model.LogLine
import com.f0x1d.logfox.feature.logging.api.model.LogSearchMode
import com.f0x1d.logfox.feature.logging.api.model.LogsSnapshot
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
import com.f0x1d.logfox.feature.strings.Strings
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import timber.log.Timber
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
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
    @ApplicationContext private val context: Context,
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
                        // Carried by the snapshot itself, so clear + fast refill between two
                        // ticks is still detected as a session switch
                        sessionGeneration = (logs as? LogsSnapshot)?.sessionGeneration ?: 0L,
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
                // The write can fail (unusable URI, storage full, size cap). Reporting
                // that is required, otherwise the export looks successful and produces
                // nothing
                runCatching {
                    // The device snapshot reads /proc/version and the memory info: it belongs
                    // on the IO thread like the write itself, and it is only collected when the
                    // user asked for it in the export options
                    val deviceInfo = if (effect.options.includeDeviceInfo) {
                        collectDeviceInfo()
                    } else {
                        emptyList()
                    }

                    val result = exportLogsToUriUseCase(
                        lines = effect.lines,
                        uri = effect.uri,
                        options = effect.options,
                        deviceInfo = deviceInfo,
                    )

                    onCommand(LogsCommand.ExportFinished(uri = effect.uri, result = result))
                }.onFailure { throwable ->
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
                // one settings snapshot beats 8 preference reads per line. The joined text is
                // streamed into a single pre-sized buffer instead of building a list of every
                // formatted line first (that was twice the memory of the clipboard payload).
                val formattedText = withContext(ioDispatcher) {
                    formatLogLineUseCase.formatText(effect.lines)
                }
                onCommand(LogsCommand.CopyFormattedText(formattedText))
            }

            is LogsSideEffect.FormatAndShareLog -> {
                // A single line: the same formatter the copy entry uses, so "copy" and "share"
                // of one row can never produce different text
                val formattedText = formatLogLineUseCase(logLine = effect.logLine)
                onCommand(LogsCommand.ShareFormattedText(formattedText))
            }

            is LogsSideEffect.FormatAndShareLogs -> {
                // Formatting belongs on the IO thread (see the copy path). The line cap is what
                // "share as text" needs and the clipboard does not: the text travels through a
                // binder transaction, and a payload of a few hundred thousand lines simply does
                // not fit into it - the share sheet then throws and nothing is shared at all.
                runCatching {
                    val lines = effect.lines
                    val truncated = lines.size > SHARE_TEXT_MAX_LINES

                    val formattedText = withContext(ioDispatcher) {
                        val text = formatLogLineUseCase.formatText(lines.take(SHARE_TEXT_MAX_LINES))

                        if (truncated) {
                            text + "\n" + context.getString(
                                Strings.share_text_truncated,
                                lines.size - SHARE_TEXT_MAX_LINES,
                            )
                        } else {
                            text
                        }
                    }

                    onCommand(LogsCommand.ShareFormattedText(formattedText))
                }.onFailure { throwable ->
                    if (throwable is CancellationException) throw throwable
                    Timber.w(throwable, "Logs effect failed")
                    onCommand(LogsCommand.ShareFailed)
                }
            }

            is LogsSideEffect.WriteLogsForShare -> {
                runCatching {
                    val uri = withContext(ioDispatcher) {
                        writeShareFile(effect.lines).asUri(context)
                    }
                    onCommand(LogsCommand.ShareFileReady(uri))
                }.onFailure { throwable ->
                    if (throwable is CancellationException) throw throwable
                    Timber.w(throwable, "Logs effect failed")
                    onCommand(LogsCommand.ShareFailed)
                }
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

    /**
     * The permission-free device snapshot as `label to value` rows.
     *
     * Uses the same collector the crash diagnosis report uses
     * ([com.f0x1d.logfox.feature.crashes.api.diagnosis.DeviceSnapshot]): no root, no Shizuku,
     * no permission, only `Build.*`, `ActivityManager.MemoryInfo`, `StatFs`, the display
     * metrics and `/proc/version`. The keys are the ASCII variants so the exported meta block
     * stays grep-able.
     *
     * Runs on the IO dispatcher: `/proc/version` is a file read.
     */
    @Suppress("DEPRECATION")
    private suspend fun collectDeviceInfo(): List<Pair<String, String>> = withContext(ioDispatcher) {
        val appVersion = runCatching {
            val packageInfo = context.packageManager.getPackageInfo(context.packageName, 0)

            "${packageInfo.versionName ?: "?"} (${packageInfo.versionCode})"
        }.getOrNull()

        DeviceSnapshot.collect(
            context = context,
            appVersion = appVersion,
        ).entriesAscii()
    }

    /**
     * Writes [lines] into `cacheDir/share/logfox-<yyyyMMdd-HHmmss>.txt`.
     *
     * Callers run this on the IO dispatcher. The file is what "share as file" hands to the
     * receiving app through the app's FileProvider (`${applicationId}.provider`, see
     * `res/xml/file_paths.xml`), so it has to live in a directory the provider exposes.
     */
    private fun writeShareFile(lines: List<LogLine>): File {
        val directory = File(context.cacheDir, SHARE_DIRECTORY_NAME)
        directory.mkdirs()

        // The cache is a hand-over area, not storage: without pruning, every share of a long
        // list stayed behind (tens of megabytes each) until the system reclaimed the cache
        pruneShareFiles(directory)

        val timestamp = SimpleDateFormat(SHARE_FILE_TIME_PATTERN, Locale.US).format(Date())
        val file = File(directory, "$SHARE_FILE_PREFIX-$timestamp.txt")

        file.bufferedWriter().use { writer ->
            // Same archival layout as "Export logs" (TXT): a `#`-prefixed meta block plus the
            // original logcat lines. The shared file used to be the on-screen display text
            // (tag: message only - every ShowLogValues default is off - and the level was not
            // part of that format at all), so a log handed to someone else carried neither
            // timestamps nor severity. The raw line keeps epoch-ms, uid, pid, tid, level, tag
            // and the message, whatever the display settings say.
            val header = ExportLogsMeta.lines(
                generated = ExportLogsMeta.formatGenerated(System.currentTimeMillis()),
                lineCount = lines.size,
                includeDeviceInfo = false,
                deviceInfo = emptyList(),
            )

            header.forEach { row ->
                writer.write(row)
                writer.write("\n")
            }

            writer.write(ExportLogsMeta.BLOCK_END)
            writer.write("\n")

            var first = true

            for (line in lines) {
                if (!first) writer.write("\n")

                writer.write(line.originalContent)
                first = false
            }
        }

        return file
    }

    /** Keeps only the newest [SHARE_KEEP_FILES] files of the share directory. */
    private fun pruneShareFiles(directory: File) {
        val files = directory.listFiles() ?: return

        if (files.size <= SHARE_KEEP_FILES) return

        files.sortedByDescending { it.lastModified() }
            .drop(SHARE_KEEP_FILES)
            .forEach { file -> runCatching { file.delete() } }
    }

    private companion object {
        /** Delay before re-subscribing a combine whose upstream completed exceptionally. */
        const val LOGS_RELOAD_RETRY_MS = 1_000L

        /** Sub directory of `cacheDir` the "share as file" text is written to. */
        const val SHARE_DIRECTORY_NAME = "share"

        const val SHARE_FILE_PREFIX = "logfox"
        const val SHARE_FILE_TIME_PATTERN = "yyyyMMdd-HHmmss"

        /** Share files kept in the cache directory; older ones are deleted before a new share. */
        const val SHARE_KEEP_FILES = 5

        /**
         * Line cap of "share as text". The text has to fit into the binder transaction of the
         * share sheet (~1 MB); 2000 formatted lines stay well below that.
         */
        const val SHARE_TEXT_MAX_LINES = 2_000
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
