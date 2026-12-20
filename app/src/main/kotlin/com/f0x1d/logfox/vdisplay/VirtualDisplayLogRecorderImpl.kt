package com.f0x1d.logfox.vdisplay

import android.content.Context
import android.util.Log
import com.f0x1d.logfox.core.di.IODispatcher
import com.f0x1d.logfox.feature.database.api.data.LogRecordingDataSource
import com.f0x1d.logfox.feature.database.api.entity.LogRecordingEntity
import com.f0x1d.logfox.feature.filters.api.domain.GetAllEnabledFiltersFlowUseCase
import com.f0x1d.logfox.feature.filters.api.model.LogFilterMatcher
import com.f0x1d.logfox.feature.filters.api.model.UserFilter
import com.f0x1d.logfox.feature.filters.api.model.compileMatcher
import com.f0x1d.logfox.feature.logging.api.data.LogLineFormatterRepository
import com.f0x1d.logfox.feature.logging.api.domain.GetLogsFlowUseCase
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayFilter
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayLogRecording
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayLogRecordingState
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayLogRecorder
import com.f0x1d.logfox.feature.logging.api.model.LogLevel
import com.f0x1d.logfox.feature.logging.api.model.LogLine
import com.f0x1d.logfox.feature.strings.Strings
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Independent log recorder for the virtual display (see [VirtualDisplayLogRecorder]).
 *
 * Instead of borrowing the app's single global recording session, this owns its own session:
 *
 * - own file in the same `recordings/` directory, claimed atomically with `createNewFile`
 *   (name suffixed with `-vd`, never colliding with a global recording started in the same
 *   second),
 * - own state ([VirtualDisplayLogRecordingState]) so the display's REC indicator and buttons
 *   follow this session, not the global one,
 * - own filter: the display's level mask + query (case sensitivity included) plus the user
 *   filters enabled in the app, so the file matches what the window on the display shows,
 * - own database row inserted into the Recordings list when the session ends (opened, shared
 *   and deleted like any other recording),
 * - closed automatically by [com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayUseCase.stop],
 *   so stopping the display (or restarting it) always finalizes what was recorded.
 */
@Singleton
class VirtualDisplayLogRecorderImpl @Inject constructor(
    @ApplicationContext private val context: Context,
    private val getLogsFlowUseCase: GetLogsFlowUseCase,
    private val getAllEnabledFiltersFlowUseCase: GetAllEnabledFiltersFlowUseCase,
    private val logLineFormatterRepository: LogLineFormatterRepository,
    private val logRecordingDataSource: LogRecordingDataSource,
    @IODispatcher private val ioDispatcher: CoroutineDispatcher,
) : VirtualDisplayLogRecorder {

    private companion object {
        const val TAG = "VirtualDisplayLogRec"
        const val FILE_SUFFIX = "-vd"
        const val MAX_RECORDING_NAME_ATTEMPTS = 200
    }

    private val stateValue = MutableStateFlow(VirtualDisplayLogRecordingState.IDLE)
    override val state: StateFlow<VirtualDisplayLogRecordingState> = stateValue

    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val sessionMutex = Mutex()

    /**
     * Recording directory. Created lazily in [uniqueRecordingFile] instead of here: this is a
     * singleton built by Hilt, and the constructor used to touch the file system (mkdirs) for
     * every process that never records anything on the virtual display.
     */
    private val recordingsDir = File("${context.filesDir.absolutePath}/recordings")

    private var recordingFile: File? = null
    private var writer: OutputStream? = null
    private var recordingTime = 0L
    private var recordingTitle = ""
    private var writtenLines = 0
    private var writtenBytes = 0L
    private var recordingJob: Job? = null

    /**
     * Set when the collector died on an unexpected error and the session still has to be
     * finalized. The cleanup runs under [sessionMutex] (from start(), or from the collector
     * itself when it was not cancelled) so a concurrent start() can never hand out a session
     * whose writer has already been closed.
     */
    @Volatile
    private var needsFinalize = false

    override suspend fun start(filter: VirtualDisplayFilter): Boolean = sessionMutex.withLock {
        if (stateValue.value == VirtualDisplayLogRecordingState.RECORDING) {
            if (!needsFinalize) return true

            // The previous session failed without finishing its cleanup (its coroutine was
            // cancelled before it could take the lock): finalize it now and start fresh instead
            // of returning true for a session that no longer exists.
            needsFinalize = false
            finalizeAfterFailureLocked()
        }

        try {
            val started = withContext(ioDispatcher) {
                recordingTime = System.currentTimeMillis()
                val baseName = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US)
                    .format(Date(recordingTime))
                val file = uniqueRecordingFile("$baseName$FILE_SUFFIX")
                    ?: error("could not create a virtual display recording file")
                recordingFile = file
                // One stream per session instead of open/append/close per log batch; no
                // user-space buffering, so a failed write cannot leave half a batch behind
                writer = FileOutputStream(file, true)
                recordingTitle = "${context.getString(Strings.virtual_display_log_record_title)} " +
                    "${formatTimestamp(recordingTime)}"

                // Lines already in the buffer belong to "before this recording": only lines with
                // an id greater than the newest one at start are written.
                val baselineId = getLogsFlowUseCase()
                    .firstOrNull()
                    ?.lastOrNull()
                    ?.id ?: 0L

                writtenLines = 0
                writtenBytes = 0L
                stateValue.value = VirtualDisplayLogRecordingState.RECORDING
                recordingJob = scope.launch {
                    try {
                        runRecording(filter, baselineId)
                    } catch (cancellation: CancellationException) {
                        throw cancellation
                    } catch (throwable: Throwable) {
                        // An uncaught throwable on this supervisor scope would hit the default
                        // uncaught handler and kill the process; keep the session stoppable
                        Log.w(TAG, "virtual display log recording stopped unexpectedly", throwable)
                        needsFinalize = true

                        // Only finalize here when this coroutine was not cancelled. A cancel
                        // comes from stop(), which holds sessionMutex while joining this job -
                        // waiting for that lock here would deadlock; stop() does the cleanup.
                        if (isActive) {
                            try {
                                sessionMutex.withLock {
                                    if (needsFinalize) {
                                        needsFinalize = false
                                        finalizeAfterFailureLocked()
                                    }
                                }
                            } catch (cancellation: CancellationException) {
                                // stop() took the lock first; it will clean up
                                throw cancellation
                            }
                        }
                    }
                }
                true
            }
            started
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (throwable: Throwable) {
            Log.w(TAG, "could not start virtual display log recording", throwable)
            runCatching { writer?.close() }
            writer = null
            // uniqueRecordingFile() created the file before the baseline read: drop it so an
            // empty .log is not left behind in recordings/
            runCatching { recordingFile?.delete() }
            recordingFile = null
            stateValue.value = VirtualDisplayLogRecordingState.IDLE
            false
        }
    }

    // NonCancellable: a caller that is cancelled while stopping (preview page destroyed, MCP
    // request disconnected) used to throw out of cancelAndJoin() before the finally block, which
    // left the state at RECORDING, the stream open and every later start() refused
    @Volatile
    override var lastStoppedRecording: VirtualDisplayLogRecording? = null
        private set

    override suspend fun stop(): VirtualDisplayLogRecording? = withContext(NonCancellable) {
        lastStoppedRecording = null
        sessionMutex.withLock {
            val file = recordingFile
            if (file == null && stateValue.value != VirtualDisplayLogRecordingState.RECORDING) {
                return@withLock null
            }

            val job = recordingJob
            recordingJob = null
            // Wait for the collector (and any in-flight append) to actually finish before the row is
            // inserted: the row must not point at a file that is still being written
            runCatching { job?.cancelAndJoin() }

            runCatching { withContext(ioDispatcher) { writer?.close() } }
            writer = null

        try {
            withContext(ioDispatcher) {
                val target = recordingFile ?: return@withContext null
                val title = recordingTitle
                val lines = writtenLines
                val time = recordingTime

                // A session that captured nothing (strict filter, logging paused) is not a
                // recording: step recordings already refuse to save empty ones, and an empty
                // row used to show up in the Recordings list with a 0-byte file
                if (lines <= 0) {
                    runCatching { target.delete() }

                    return@withContext null
                }

                val entity = LogRecordingEntity(
                    title = title,
                    dateAndTime = time,
                    file = target,
                    isCacheRecording = false,
                )
                runCatching { logRecordingDataSource.insert(entity) }
                    .onFailure { Log.w(TAG, "could not save virtual display log recording row", it) }

                VirtualDisplayLogRecording(
                    title = title,
                    path = target.absolutePath,
                    lines = lines,
                ).also { lastStoppedRecording = it }
            }
        } finally {
            runCatching { withContext(ioDispatcher) { writer?.close() } }
            writer = null
            recordingFile = null
            recordingTitle = ""
            recordingTime = 0L
            writtenLines = 0
            writtenBytes = 0L
            // stop() finalizes the session itself: without this the flag set by a collector
            // that died earlier stayed true, so the *next* start() thought the previous session
            // still needed cleanup (finalizeAfterFailureLocked() ran again and inserted a row
            // for a file this stop() had already handled, or deleted nothing and reported a
            // second failure)
            needsFinalize = false
            stateValue.value = VirtualDisplayLogRecordingState.IDLE
        }
        }
    }

    /**
     * Closes the session after the collector died unexpectedly. Without this the state stayed
     * RECORDING forever: the REC indicator kept lying, the stream leaked and start() refused
     * every new session.
     */
    private suspend fun finalizeAfterFailureLocked() = withContext(ioDispatcher) {
        runCatching { writer?.close() }
        writer = null

        val target = recordingFile
        val lines = writtenLines
        val title = recordingTitle
        val time = recordingTime

        if (target != null) {
            if (lines > 0) {
                val entity = LogRecordingEntity(
                    title = title,
                    dateAndTime = time,
                    file = target,
                    isCacheRecording = false,
                )
                runCatching { logRecordingDataSource.insert(entity) }
                    .onFailure { Log.w(TAG, "could not save virtual display log recording row", it) }
            } else {
                runCatching { target.delete() }
            }
        }

        recordingFile = null
        recordingTitle = ""
        recordingTime = 0L
        writtenLines = 0
        writtenBytes = 0L
        recordingJob = null
        needsFinalize = false
        stateValue.value = VirtualDisplayLogRecordingState.IDLE
    }

    private suspend fun runRecording(filter: VirtualDisplayFilter, baselineId: Long) = coroutineScope {
        val levelFilter = filter.levels
            .mapNotNull { name -> LogLevel.entries.firstOrNull { it.name == name } }
            .toSet()
        val query = filter.query?.takeIf { it.isNotEmpty() }
        val ignoreCase = !filter.caseSensitive

        // Enabled user filters are a stream themselves; read through an immutable holder because
        // the collector and the filter collector can run on different IO threads
        val filtersHolder = AtomicReference<Pair<List<UserFilter>, LogFilterMatcher?>>(
            emptyList<UserFilter>() to null,
        )

        val filtersJob = launch {
            try {
                getAllEnabledFiltersFlowUseCase().collect { filters ->
                    filtersHolder.set(filters to filters.compileMatcher())
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (throwable: Throwable) {
                Log.w(TAG, "virtual display user filters stream failed", throwable)
            }
        }

        var lastId = baselineId

        try {
            getLogsFlowUseCase().collect { lines ->
                val (filters, matcher) = filtersHolder.get()

                // Log ids restart from 0 after "clear logs" + "restart logging". Keeping the
                // old lastId skipped every new line forever (recording kept saying REC while
                // the file stopped growing)
                if (lines.isNotEmpty() && lines.last().id < lastId) lastId = -1L

                val selected = ArrayList<LogLine>()
                var chunkLastId = lastId

                for (index in findStartIndex(lines, lastId) until lines.size) {
                    val line = lines[index]
                    if (line.id <= lastId) continue
                    chunkLastId = line.id

                    if (!matches(line, levelFilter, query, ignoreCase, filters, matcher)) continue

                    selected.add(line)
                }

                val count = selected.size

                if (count > 0) {
                    // One settings snapshot per batch instead of 8 preference reads per line
                    val chunk = logLineFormatterRepository.formatForExport(selected).joinToString("\n")

                    // Only advance lastId when the batch really hit the file: advancing before
                    // the write dropped the whole batch silently when all retries failed
                    if (appendChunk(chunk + "\n")) {
                        writtenLines += count
                        lastId = chunkLastId
                    }
                } else {
                    // Every new line was filtered out: nothing to write, safe to move on
                    lastId = chunkLastId
                }
            }
        } finally {
            filtersJob.cancel()
        }
    }

    /**
     * Index of the first line with `id > lastId`. The buffer only grows at the tail and shrinks
     * at the head, so ids ascend: walking from the tail costs O(new lines), not O(buffer).
     */
    private fun findStartIndex(lines: List<LogLine>, lastId: Long): Int {
        var index = lines.size
        while (index > 0 && lines[index - 1].id > lastId) index--
        return index
    }

    private fun matches(
        line: LogLine,
        levelFilter: Set<LogLevel>,
        query: String?,
        ignoreCase: Boolean,
        filters: List<UserFilter>,
        matcher: LogFilterMatcher?,
    ): Boolean {
        if (levelFilter.isNotEmpty() && line.level !in levelFilter) return false

        if (filters.isNotEmpty() && matcher?.matches(line) != true) return false

        if (query == null) return true

        return line.tag.contains(query, ignoreCase = ignoreCase) ||
            line.content.contains(query, ignoreCase = ignoreCase)
    }

    private suspend fun appendChunk(text: String): Boolean {
        val out = writer ?: return false
        val bytes = text.toByteArray(Charsets.UTF_8)

        var attempt = 0
        while (attempt < 3) {
            val written = runCatching {
                out.write(bytes)
                out.flush()
            }.isSuccess

            if (written) {
                writtenBytes += bytes.size
                return true
            }

            // A write that failed half way (ENOSPC and friends) left a prefix of this batch in
            // the file; retrying on top of it duplicated the prefix. Cut the file back to the
            // last complete batch first.
            rollbackToWritten()

            attempt++
            if (attempt < 3) {
                kotlinx.coroutines.delay(50L * attempt)
            }
        }

        Log.w(TAG, "could not append ${text.length} chars to ${recordingFile?.absolutePath}")

        return false
    }

    /** Truncates the recording file back to the last fully written batch after a failed write. */
    private fun rollbackToWritten() {
        val out = writer as? FileOutputStream ?: return

        runCatching {
            out.channel.truncate(writtenBytes)
            out.channel.position(writtenBytes)
        }.onFailure {
            Log.w(TAG, "could not truncate the virtual display recording after a failed write", it)
        }
    }

    private fun formatTimestamp(time: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(time))

    private fun uniqueRecordingFile(baseName: String): File? {
        if (!recordingsDir.isDirectory && !recordingsDir.mkdirs()) {
            Log.w(TAG, "recordings directory is not writable: ${recordingsDir.absolutePath}")

            return null
        }

        var index = 0

        // Bounded: an unwritable directory used to spin here forever while holding the
        // session mutex, hanging every later start()/stop() of the process
        while (index < MAX_RECORDING_NAME_ATTEMPTS) {
            val candidate = File(
                recordingsDir,
                if (index == 0) "$baseName.log" else "$baseName-$index.log",
            )

            // createNewFile is the atomic claim: it returns false when the name is taken
            if (runCatching { candidate.createNewFile() }.getOrDefault(false)) return candidate

            index++
        }

        return null
    }
}
