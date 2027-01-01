package com.f0x1d.logfox.feature.recordings.impl.data

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.f0x1d.logfox.core.context.toast
import com.f0x1d.logfox.core.di.IODispatcher
import com.f0x1d.logfox.feature.database.api.data.LogRecordingDataSource
import com.f0x1d.logfox.feature.datetime.api.DateTimeFormatter
import com.f0x1d.logfox.feature.filters.api.domain.GetAllEnabledFiltersFlowUseCase
import com.f0x1d.logfox.feature.filters.api.model.UserFilter
import com.f0x1d.logfox.feature.filters.api.model.LogFilterMatcher
import com.f0x1d.logfox.feature.filters.api.model.compileMatcher
import com.f0x1d.logfox.feature.logging.api.data.LogLineFormatterRepository
import com.f0x1d.logfox.feature.logging.api.model.LogLine
import com.f0x1d.logfox.feature.preferences.api.data.LogsSettingsRepository
import com.f0x1d.logfox.feature.recordings.api.data.RecordingState
import com.f0x1d.logfox.feature.recordings.api.model.LogRecording
import com.f0x1d.logfox.feature.recordings.impl.mapper.toEntity
import com.f0x1d.logfox.feature.strings.Strings
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
internal class RecordingLocalDataSourceImpl @Inject constructor(
    @ApplicationContext private val context: Context,
    private val logRecordingDataSource: LogRecordingDataSource,
    private val dateTimeFormatter: DateTimeFormatter,
    private val logLineFormatterRepository: LogLineFormatterRepository,
    private val logsSettingsRepository: LogsSettingsRepository,
    private val notificationsLocalDataSource: RecordingNotificationsLocalDataSource,
    private val getAllEnabledFiltersFlowUseCase: GetAllEnabledFiltersFlowUseCase,
    @IODispatcher private val ioDispatcher: CoroutineDispatcher,
) : RecordingLocalDataSource {

    private val scope = CoroutineScope(ioDispatcher + SupervisorJob())

    private val enabledFilters = MutableStateFlow<List<UserFilter>>(emptyList())
    private var filtersCollectionJob: Job? = null

    private val recordingsDir = File("${context.filesDir.absolutePath}/recordings").apply {
        if (!exists()) mkdirs()
    }

    private val state = MutableStateFlow(RecordingState.IDLE)
    override val recordingState: StateFlow<RecordingState> = state

    private var recordingTime = 0L
    private var recordingFile: File? = null
    private val fileMutex = Mutex()

    private val recordedLines = mutableListOf<LogLine>()
    private val linesMutex = Mutex()

    // Serializes "snapshot -> write -> trim". Without it two dumps (size trigger + end())
    // took the same snapshot and appended the identical block twice
    private val dumpMutex = Mutex()

    // The notification STOP action and the in-app STOP can fire at the same time. Both used
    // to read the same recordingFile and insert a row for it, so the list ended up with two
    // entries pointing at one file (and deleting either deleted the shared file)
    private val endMutex = Mutex()

    // A chunk that could not be written used to be dropped with nothing but a Log.w, so a
    // recording that was reported as saved could be silently missing its middle. Failures are
    // retried (a full disk is often transient), and whatever still cannot be written is
    // reported to the user when the recording ends.
    private var consecutiveWriteFailures = 0
    private var droppedLinesCount = 0

    // Filters are compiled once per filter-set instance instead of once per log line, and the
    // display limit is cached for a few seconds: both used to allocate/read on every line
    private var cachedMatcherFilters: List<UserFilter>? = null
    private var cachedMatcher: LogFilterMatcher? = null

    @Volatile
    private var cachedLimit: Int = 0

    @Volatile
    private var cachedLimitAt: Long = 0L

    private fun currentMatcher(): LogFilterMatcher {
        val filters = enabledFilters.value

        cachedMatcher?.let { matcher -> if (cachedMatcherFilters === filters) return matcher }

        return filters.compileMatcher().also { matcher ->
            cachedMatcherFilters = filters
            cachedMatcher = matcher
        }
    }

    private fun displayLimit(): Int {
        val now = System.currentTimeMillis()

        if (now - cachedLimitAt < LIMIT_CACHE_MS) return cachedLimit

        val limit = logsSettingsRepository.logsDisplayLimit().value
        // The display limit is a UI setting and may be 0: using it directly as write threshold
        // made every single recorded line open/write/close the file (size >= 0 is always true)
        cachedLimit = limit.coerceAtLeast(MIN_DUMP_BATCH)
        cachedLimitAt = now

        return cachedLimit
    }

    private companion object {
        const val TAG = "RecordingLocalDataSource"
        const val MAX_WRITE_RETRIES = 3
        const val WRITE_RETRY_DELAY_MS = 50L
        const val LIMIT_CACHE_MS = 5_000L
        const val MIN_DUMP_BATCH = 200
        const val MAX_NAME_ATTEMPTS = 1000
    }

    override suspend fun record() = withContext(ioDispatcher) {
        // A session starts only from IDLE and under the same lock as end(): a quick STOP then
        // START used to run while the previous session was still SAVING, and the end's finally
        // cleared recordingFile and pushed the state back to IDLE over the new session
        endMutex.withLock {
            if (state.value != RecordingState.IDLE) return@withLock

            // Hold the dump lock while swapping the buffer/file: an in-flight dump used to read
            // the *new* file after this switch and append the previous recording's lines to it
            dumpMutex.withLock {
                linesMutex.withLock {
                    recordedLines.clear()
                }

                recordingTime = System.currentTimeMillis()

                fileMutex.withLock {
                    // The formatted timestamp is user-configurable (HH:mm is a valid pattern), so
                    // two recordings started within the same formatted tick used to share one file
                    // and the second one appended to the first one's content
                    recordingFile = uniqueRecordingFile(dateTimeFormatter.formatForExport(recordingTime))
                }
            }

            startFiltersCollection()

            state.update { RecordingState.RECORDING }
            notificationsLocalDataSource.sendRecordingNotification()
        }
    }

    private fun startFiltersCollection() {
        filtersCollectionJob?.cancel()
        filtersCollectionJob = scope.launch {
            getAllEnabledFiltersFlowUseCase().collect { filters ->
                enabledFilters.value = filters
            }
        }
    }

    private fun stopFiltersCollection() {
        filtersCollectionJob?.cancel()
        filtersCollectionJob = null
    }

    override suspend fun pause() = withContext(ioDispatcher) {
        // Under the same lock as record()/end(): the state check used to race a concurrent
        // STOP (notification button), which left the state at PAUSED and re-posted a zombie
        // notification after the session had already finished
        endMutex.withLock {
            // Only a running recording can be paused. Without this check a pause tapped while the
            // session was already SAVING/IDLE moved the state to PAUSED and re-posted a
            // "paused" notification that nobody cancelled afterwards - a zombie notification
            // whose buttons acted on a finished session.
            if (state.value != RecordingState.RECORDING) return@withLock

            state.update { RecordingState.PAUSED }
            notificationsLocalDataSource.sendRecordingPausedNotification()
        }
    }

    override suspend fun resume() = withContext(ioDispatcher) {
        endMutex.withLock {
            if (state.value != RecordingState.PAUSED) return@withLock

            state.update { RecordingState.RECORDING }
            notificationsLocalDataSource.sendRecordingNotification()
        }
    }

    override suspend fun end(): LogRecording? = endMutex.withLock {
        endLocked()
    }

    private suspend fun endLocked(): LogRecording? = withContext(ioDispatcher) {
        // Nothing to end: the session was already finished (or never started)
        if (recordingFile == null && state.value != RecordingState.RECORDING &&
            state.value != RecordingState.PAUSED
        ) {
            return@withContext null
        }

        state.update { RecordingState.SAVING }

        try {
            stopFiltersCollection()
            dumpLines()
            // dumpLines() leaves the failed batch in the buffer while there are retries left,
            // so the final flush at end() must drain whatever tail is still pending. Otherwise
            // the last lines of a recording vanished silently when the final disk write failed.
            flushPendingLines()
            notificationsLocalDataSource.cancelRecordingNotification()

            val file = recordingFile ?: return@withContext null

            // Tell the user instead of handing over a silently incomplete recording
            val dropped = droppedLinesCount
            droppedLinesCount = 0

            if (dropped > 0) {
                Handler(Looper.getMainLooper()).post {
                    context.toast(Strings.recording_partially_saved)
                }
            }

            LogRecording(
                title = "${context.getString(Strings.record_file)} ${logRecordingDataSource.count() + 1}",
                dateAndTime = recordingTime,
                file = file,
            ).let {
                it.copy(id = logRecordingDataSource.insert(it.toEntity()))
            }
        } finally {
            // Leaving the state at SAVING on any failure (missing file, disk full, DB error)
            // used to freeze recording for the rest of the process: every new line was
            // dropped and the button only ever tried to "end" an already broken session.
            recordingFile = null
            consecutiveWriteFailures = 0
            state.update { RecordingState.IDLE }

            // A notification posted while the session was being saved must not outlive it
            runCatching { notificationsLocalDataSource.cancelRecordingNotification() }
        }
    }

    override suspend fun loggingStopped(): Unit = withContext(ioDispatcher) {
        when (state.value) {
            RecordingState.RECORDING,
            RecordingState.PAUSED,
            -> end()

            else -> Unit
        }
    }

    override suspend fun processLogLine(logLine: LogLine) {
        if (state.value != RecordingState.RECORDING) return
        if (!currentMatcher().matches(logLine)) return

        val shouldDump = linesMutex.withLock {
            recordedLines.add(logLine)
            recordedLines.size >= displayLimit()
        }

        if (shouldDump) {
            dumpLines()
        }
    }

    private suspend fun dumpLines() = dumpMutex.withLock {
        val batch = linesMutex.withLock {
            if (recordedLines.isEmpty()) return@withLock emptyList()

            recordedLines.toList()
        }

        if (batch.isEmpty()) return@withLock

        // Check the target file BEFORE formatting: if record()/end() switched or cleared the
        // recording while this dump waited on dumpMutex, the whole formatted batch was wasted.
        val targetFile = fileMutex.withLock { recordingFile }

        if (targetFile == null) return@withLock

        // One settings snapshot for the whole batch: per-line formatForExport allocated 9
        // Preference wrappers and hit SharedPreferences for every recorded line. Stream the
        // lines straight into the writer instead of building formatted list + joined String +
        // concatenated trailing newline (three copies of the batch on the heap).
        val formatted = logLineFormatterRepository.formatForExport(batch)

        val written = runCatching {
            java.io.FileOutputStream(targetFile, true).bufferedWriter().use { writer ->
                for (line in formatted) {
                    writer.write(line)
                    writer.newLine()
                }
            }
        }.onFailure { throwable ->
            Log.e(TAG, "Failed to write ${batch.size} recorded lines", throwable)
        }.isSuccess

        // Only touch what belongs to this recording: record() clears the buffer and switches
        // the file itself, and must not be undone here
        val stillSameRecording = fileMutex.withLock { recordingFile === targetFile }

        if (!stillSameRecording) return@withLock

        if (!written) {
            consecutiveWriteFailures++

            // Keep the lines in the buffer for the next dump, but do not retry a lost cause
            // forever (the buffer would never drain and every later line would be lost too)
            if (consecutiveWriteFailures < MAX_WRITE_RETRIES) return@withLock

            Log.e(
                TAG,
                "Giving up on ${batch.size} recorded lines after $MAX_WRITE_RETRIES attempts",
            )

            droppedLinesCount += batch.size
            consecutiveWriteFailures = 0
        } else {
            consecutiveWriteFailures = 0
        }

        linesMutex.withLock {
            if (recordedLines.size >= batch.size) {
                recordedLines.subList(0, batch.size).clear()
            } else {
                recordedLines.clear()
            }
        }
    }

    /**
     * Final bounded retry of the lines still buffered when the recording ends.
     *
     * [dumpLines] keeps a failed batch for the next dump, but nothing calls it again after
     * `end()`. Retrying a few times covers transient disk failures; anything that still cannot
     * be written is counted in [droppedLinesCount] so `endLocked` shows the "partially saved"
     * toast instead of reporting a silently truncated recording.
     */
    private suspend fun flushPendingLines() {
        repeat(MAX_WRITE_RETRIES) { attempt ->
            val pending = linesMutex.withLock { recordedLines.isNotEmpty() }
            if (!pending) return

            if (attempt > 0) delay(WRITE_RETRY_DELAY_MS)

            dumpLines()
        }

        val leftover = linesMutex.withLock {
            val count = recordedLines.size
            recordedLines.clear()
            count
        }

        if (leftover > 0) {
            Log.e(TAG, "Giving up on $leftover trailing recorded lines at end of recording")
            droppedLinesCount += leftover
        }
    }

    /**
     * Claims a file name atomically. A plain `exists()` check let the recorder and "save
     * logs" choose the same name within one formatted tick and overwrite each other - one
     * recording's content ended up in the other's file.
     */
    private fun uniqueRecordingFile(baseName: String): File {
        var index = 0

        while (index < MAX_NAME_ATTEMPTS) {
            val candidate = File(
                recordingsDir,
                if (index == 0) "$baseName.log" else "$baseName-$index.log",
            )

            // createNewFile is the atomic claim: it returns false when the name is taken.
            // A thrown IOException means the directory itself is unusable: retrying forever
            // used to spin here while holding endMutex/dumpMutex, freezing the whole recorder
            val claimed = runCatching { candidate.createNewFile() }.getOrElse { error ->
                throw java.io.IOException("cannot claim recording file in $recordingsDir", error)
            }
            if (claimed) return candidate

            index++
        }

        throw java.io.IOException("cannot claim recording file for $baseName after $MAX_NAME_ATTEMPTS attempts")
    }
}
