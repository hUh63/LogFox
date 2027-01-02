package com.f0x1d.logfox.vdisplay

import android.content.Context
import android.os.SystemClock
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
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
        /** Thread-local: SimpleDateFormat is expensive to build and not thread-safe. */
        val FILE_NAME_FORMAT: ThreadLocal<SimpleDateFormat> = ThreadLocal.withInitial {
            SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US)
        }

        val DATE_TIME_FORMAT: ThreadLocal<SimpleDateFormat> = ThreadLocal.withInitial {
            SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        }

        const val TAG = "VirtualDisplayLogRec"
        const val FILE_SUFFIX = "-vd"
        const val MAX_RECORDING_NAME_ATTEMPTS = 200

        /**
         * Bytes accumulated before a write. Writing one batch per log emission made the
         * recorder do a `write()` system call per line (and a pointless `flush()` on top, a
         * no-op on a FileOutputStream): with a chatty log that is hundreds of calls a second on
         * the IO thread.
         */
        const val BUFFER_FLUSH_BYTES = 64 * 1024

        /**
         * Hard limit of the pending buffer. It is only ever reached when the file cannot be
         * written (the flush ticker retries and gives up after [FLUSH_ATTEMPTS]), but in that
         * window the buffer used to grow without bound. 2 MB is about a minute of a chatty log:
         * enough to ride out a slow flush, small enough to stay harmless in memory.
         */
        const val MAX_PENDING_BYTES = 2 * 1024 * 1024

        /**
         * Longest a byte may sit in the buffer. A single line logged while the buffer is nearly
         * empty would otherwise only reach the file when the next burst arrives or when the
         * session ends.
         */
        const val FLUSH_INTERVAL_MS = 200L

        /**
         * fsync cadence during a session. Without it a crash/power cut could lose everything
         * written since the file was opened (the data only lives in the page cache) even though
         * the file was reported as growing.
         */
        const val SYNC_INTERVAL_MS = 2_000L

        /** Attempts for one flush before the session is aborted as unwritable. */
        const val FLUSH_ATTEMPTS = 3
        const val FLUSH_RETRY_STEP_MS = 50L

        /** Reported through [VirtualDisplayLogRecorder.lastWriteError]. */
        const val WRITE_FAILED_MESSAGE = "could not write the virtual display log recording"

        /** Delay before re-subscribing to the enabled-filters flow after a failure. */
        const val FILTER_RETRY_DELAY_MS = 1_000L

        /** How long the first log batch waits for the initial enabled-filter snapshot. */
        const val FILTER_READY_TIMEOUT_MS = 2_000L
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
     * Guards [pending], [writtenBytes] and [writer] against the three places that touch them:
     * the collector (a full buffer), the flush ticker and [stop]/[finalizeAfterFailureLocked].
     * A plain monitor on purpose: every section it protects is a short local operation on a
     * stream that is already open, so it never waits on another coroutine's lock.
     */
    private val writeLock = Any()

    /** Bytes accepted by [appendChunk] but not yet handed to the file. */
    private val pending = ByteArrayOutputStream(BUFFER_FLUSH_BYTES + 8 * 1024)

    /** When [syncLocked] last ran (elapsedRealtime). */
    private var lastSyncAt = 0L

    /** Why the last session stopped on a write failure; reset by [start]. */
    @Volatile
    override var lastWriteError: String? = null
        private set

    /**
     * Set when the collector died on an unexpected error and the session still has to be
     * finalized. The cleanup runs under [sessionMutex] (from start(), or from the collector
     * itself when it was not cancelled) so a concurrent start() can never hand out a session
     * whose writer has already been closed.
     */
    @Volatile
    private var needsFinalize = false

    /**
     * Filter the running session records, so [start] can tell a repeat of the same request from a
     * change of filter.
     */
    private var recordingFilter: VirtualDisplayFilter = VirtualDisplayFilter.NONE

    /**
     * Bytes dropped because [pending] hit [MAX_PENDING_BYTES]. Reported through
     * [VirtualDisplayLogRecording.droppedBytes]: a recording that lost lines is still saved, but
     * it is not complete and must not be presented as if it were.
     */
    private val droppedBytesValue = AtomicLong(0L)

    override val droppedBytes: Long get() = droppedBytesValue.get()

    override suspend fun start(filter: VirtualDisplayFilter): Boolean = sessionMutex.withLock {
        if (stateValue.value == VirtualDisplayLogRecordingState.RECORDING) {
            if (needsFinalize) {
                // The previous session failed without finishing its cleanup (its coroutine was
                // cancelled before it could take the lock): finalize it now and start fresh
                // instead of returning true for a session that no longer exists.
                needsFinalize = false
                finalizeAfterFailureLocked()
            } else if (filter == recordingFilter) {
                return true
            } else {
                // The session that is running records the *old* filter. Returning true here kept
                // it running with that filter, so the caller was told "recording with this
                // filter" and got lines that filter would have dropped. The running session is
                // finalized and saved (exactly like a stop) and a new one starts with the
                // requested filter.
                Log.i(TAG, "log recording filter changed, finalizing the running session")
                stopLocked()
            }
        }

        try {
            val started = withContext(ioDispatcher) {
                recordingTime = System.currentTimeMillis()
                val baseName = FILE_NAME_FORMAT.get()!!.format(Date(recordingTime))
                val file = uniqueRecordingFile("$baseName$FILE_SUFFIX")
                    ?: error("could not create a virtual display recording file")
                recordingFile = file
                // One stream per session instead of open/append/close per log batch; no
                // user-space buffering here - the buffer is ours ([pending]) so a failed write
                // can be cut back to the last complete flush instead of leaving a half batch
                writer = FileOutputStream(file, true)
                synchronized(writeLock) {
                    pending.reset()
                    lastSyncAt = SystemClock.elapsedRealtime()
                }
                lastWriteError = null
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
                droppedBytesValue.set(0L)
                recordingFilter = filter
                stateValue.value = VirtualDisplayLogRecordingState.RECORDING
                recordingJob = scope.launch {
                    var failure: Throwable? = null

                    try {
                        runRecording(filter, baselineId)
                    } catch (cancellation: CancellationException) {
                        // stop() cancels this coroutine while it holds sessionMutex and finalizes
                        // the session itself. A write failure cancels it too though, and that one
                        // still has to be finished here - rethrowing it left the state at
                        // RECORDING with the stream open.
                        val writeError = lastWriteError

                        if (writeError == null) throw cancellation

                        failure = IllegalStateException(writeError)
                    } catch (throwable: Throwable) {
                        // An uncaught throwable on this supervisor scope would hit the default
                        // uncaught handler and kill the process; keep the session stoppable
                        failure = throwable
                    }

                    if (failure != null) finishFailedSession(failure)
                }
                true
            }
            started
        } catch (cancellation: CancellationException) {
            // Resources (output stream, empty recording file, state) were already acquired
            // before the baseline read's flow collection suspended and got cancelled here:
            // rethrowing without cleanup leaked the fd and left a ghost file that a later
            // stop() turned into an empty database row.
            withContext(NonCancellable) {
                runCatching { writer?.close() }
                synchronized(writeLock) {
                    writer = null
                    pending.reset()
                }
                runCatching { recordingFile?.delete() }
                recordingFile = null
                stateValue.value = VirtualDisplayLogRecordingState.IDLE
            }
            throw cancellation
        } catch (throwable: Throwable) {
            Log.w(TAG, "could not start virtual display log recording", throwable)
            runCatching { writer?.close() }
            synchronized(writeLock) {
                writer = null
                pending.reset()
            }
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
        sessionMutex.withLock { stopLocked() }
    }

    /**
     * Body of [stop] with [sessionMutex] already held (also used by [start] when the session
     * that is running was recorded with a different filter and has to be finalized first).
     */
    private suspend fun stopLocked(): VirtualDisplayLogRecording? {
        val file = recordingFile
        if (file == null && stateValue.value != VirtualDisplayLogRecordingState.RECORDING) {
            // Nothing was running: this call has nothing to say and must not clear
            // [lastStoppedRecording] or [lastWriteError]. It used to, so a stop that came right
            // after the automatic one (the display going away, then the user's own stop) erased
            // the recording the first stop had just saved and reported "no recording" - or
            // cleared a real write failure from the first stop.
            return null
        }

        // A session ends here: whatever comes out of it below is the new last stopped recording
        lastStoppedRecording = null
        lastWriteError = null

        val job = recordingJob
        recordingJob = null
        // Wait for the collector (and any in-flight append) to actually finish before the row is
        // inserted: the row must not point at a file that is still being written
        runCatching { job?.cancelAndJoin() }

        // Buffered bytes reach the file here, and the file descriptor is fsynced before the
        // row below points at it: a crash right after stop() used to leave a recording the
        // database listed but with its tail (or all of it) still in the page cache
        //
        // A failed final flush means the tail never reached the file: do not present a partial
        // file as a successfully saved recording (lastWriteError stays set for every caller).
        val flushed = flushAndClose()
        if (!flushed) lastWriteError = WRITE_FAILED_MESSAGE

        return try {
            withContext(ioDispatcher) {
                val target = recordingFile ?: return@withContext null
                val title = recordingTitle
                val lines = writtenLines
                val time = recordingTime

                // Nothing reached the file (no matching line, or every flush failed): a row
                // pointing at it used to show up in the Recordings list with a 0-byte file
                if (!flushed || lines <= 0 || writtenBytes <= 0L) {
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
                    droppedBytes = droppedBytesValue.get(),
                ).also { lastStoppedRecording = it }
            }
        } finally {
            // flushAndClose() above already flushed, fsynced and closed the stream; this is the
            // safety net for a path that threw before it (writer is null then, so it is a no-op)
            runCatching { withContext(ioDispatcher) { writer?.close() } }
            synchronized(writeLock) {
                writer = null
                pending.reset()
            }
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

    /**
     * Closes the session after the collector died unexpectedly. Without this the state stayed
     * RECORDING forever: the REC indicator kept lying, the stream leaked and start() refused
     * every new session.
     *
     * NonCancellable: this runs from a coroutine that is already cancelled (the collector or the
     * flush ticker failed and cancelled the scope), where a plain `withContext` would throw
     * before the session was closed - leaving the state at RECORDING for good.
     */
    private suspend fun finalizeAfterFailureLocked() = withContext(NonCancellable + ioDispatcher) {
        // A session killed by a write failure may still have bytes in the buffer: one last
        // flush + fsync keeps what is already accepted instead of dropping it with the stream
        val flushed = runCatching { flushPendingWithRetry() }.getOrDefault(false)
        if (!flushed) lastWriteError = WRITE_FAILED_MESSAGE

        synchronized(writeLock) {
            syncLocked()
            runCatching { writer?.close() }
            writer = null
            pending.reset()
        }

        val target = recordingFile
        val lines = writtenLines
        val title = recordingTitle
        val time = recordingTime
        val bytesOnDisk = writtenBytes

        if (target != null) {
            if (flushed && lines > 0 && bytesOnDisk > 0L) {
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

    /**
     * Finishes a session whose collector or flush ticker died on its own.
     *
     * Runs in a [NonCancellable] context because the coroutine it is called from is already
     * cancelled. The session mutex is taken with `tryLock` on purpose: [stop] cancels this
     * coroutine while it holds that mutex and closes the session itself, so waiting for the lock
     * here would deadlock. The old `if (isActive)` guard skipped this cleanup whenever a child
     * failed - and a failed child cancels its parent, so the very case this exists for never ran.
     */
    private suspend fun finishFailedSession(throwable: Throwable) = withContext(NonCancellable) {
        Log.w(TAG, "virtual display log recording stopped unexpectedly", throwable)
        needsFinalize = true

        if (!sessionMutex.tryLock()) return@withContext

        try {
            if (needsFinalize) {
                needsFinalize = false
                finalizeAfterFailureLocked()
            }
        } finally {
            sessionMutex.unlock()
        }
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

        // The first log batch must not bypass enabled user filters just because the filters
        // flow has not emitted yet (or failed once and stopped collecting forever).
        val filtersReady = CompletableDeferred<Unit>()

        val filtersJob = launch {
            while (isActive) {
                try {
                    getAllEnabledFiltersFlowUseCase().collect { filters ->
                        filtersHolder.set(filters to filters.compileMatcher())
                        filtersReady.complete(Unit)
                    }
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (throwable: Throwable) {
                    Log.w(TAG, "virtual display user filters stream failed", throwable)
                    filtersReady.complete(Unit)
                }

                delay(FILTER_RETRY_DELAY_MS)
            }
        }

        withTimeoutOrNull(FILTER_READY_TIMEOUT_MS) { filtersReady.await() }

        var lastId = baselineId

        // Timed flush: a log that emits a line every few seconds never fills the buffer, so
        // without this the file would only grow when the next burst arrives or when the session
        // ends. It also fsyncs every [SYNC_INTERVAL_MS], which bounds what a crash loses.
        val flushJob = launch {
            while (isActive) {
                delay(FLUSH_INTERVAL_MS)

                if (!flushPendingWithRetry()) {
                    // Reported, not swallowed: the session is ended instead of pretending to
                    // record into a file the storage refuses to take
                    val reason = WRITE_FAILED_MESSAGE

                    lastWriteError = reason

                    throw IllegalStateException(reason)
                }

                synchronized(writeLock) {
                    val now = SystemClock.elapsedRealtime()

                    if (now - lastSyncAt >= SYNC_INTERVAL_MS) {
                        lastSyncAt = now
                        syncLocked()
                    }
                }
            }
        }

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
                    // One settings snapshot per batch instead of 8 preference reads per line.
                    // Encode each formatted line straight into the bounded buffer: joining the
                    // batch into one String and then adding "\n" built two extra full-batch copies
                    // on every burst (only to encode them to UTF-8 and discard them).
                    val formatted = logLineFormatterRepository.formatForExport(selected)

                    // Buffering makes the batch accepted before it is on the disk: a batch that
                    // could not be buffered (no stream) is the only case that still has to be
                    // dropped here. A later write failure aborts the whole session visibly
                    // instead of losing lines silently
                    val droppedLines = appendLines(formatted)

                    if (droppedLines >= 0) {
                        writtenLines = writtenLines + count - droppedLines
                        lastId = chunkLastId
                    }
                } else {
                    // Every new line was filtered out: nothing to write, safe to move on
                    lastId = chunkLastId
                }
            }
        } finally {
            filtersJob.cancel()
            flushJob.cancel()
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

    /**
     * Buffers one complete batch and only touches the file when the buffer is full.
     *
     * Every batch used to be a `write()`/`flush()` pair: a system call per log line, plus a
     * `flush()` that does nothing on a FileOutputStream. The bytes now accumulate in [pending]
     * (bounded by [BUFFER_FLUSH_BYTES]) and are written by the size check here and by the ticker
     * of [runRecording], which also fsyncs them.
     */
    /** Returns -1 when there is no writer, otherwise the number of whole lines dropped by the cap. */
    private fun appendLines(lines: List<String>): Int = synchronized(writeLock) {
        if (writer == null) {
            -1
        } else {
            for (line in lines) {
                pending.write(line.toByteArray(Charsets.UTF_8))
                pending.write('\n'.code)
            }

            // A failed flush is not answered here: the bytes are still in the buffer and the
            // retry loop of [flushPendingWithRetry] (ticker, then stop) owns the decision to
            // give up on the session
            if (pending.size() >= BUFFER_FLUSH_BYTES) flushLocked()

            // Hard limit: while the file cannot be written the buffer grew without any bound
            // (a chatty log fills it in a second), and an OOM of the whole app is a worse answer
            // than a recording that is missing the oldest lines. What is dropped is counted and
            // reported with the recording.
            if (pending.size() > MAX_PENDING_BYTES) trimPendingLocked() else 0
        }
    }

    /**
     * Drops the oldest bytes of [pending] down to [MAX_PENDING_BYTES], cutting at a line
     * boundary when there is one so no half line is kept or counted. Caller must hold [writeLock].
     */
    private fun trimPendingLocked(): Int {
        val all = pending.toByteArray()
        val excess = all.size - MAX_PENDING_BYTES

        if (excess <= 0) return 0

        var start = excess

        // Keep whole lines: skip to just past the next newline (never past the end)
        while (start < all.size && all[start] != '\n'.code.toByte()) start++

        if (start < all.size) start++

        var droppedLines = 0
        for (index in 0 until start) {
            if (all[index] == '\n'.code.toByte()) droppedLines++
        }

        pending.reset()

        if (start < all.size) pending.write(all, start, all.size - start)

        droppedBytesValue.addAndGet(start.toLong())

        Log.w(
            TAG,
            "dropped $start bytes ($droppedLines lines) of the virtual display log recording: " +
                "the buffer is full",
        )

        return droppedLines
    }

    /** Writes [pending] to the file. Caller must hold [writeLock]. */
    private fun flushLocked(): Boolean {
        val out = writer as? FileOutputStream ?: return false

        if (pending.size() == 0) return true

        val bytes = pending.toByteArray()

        pending.reset()

        return try {
            out.write(bytes)
            // FileOutputStream has no user-space buffer; flush() documents the intent and is a
            // no-op that costs nothing
            out.flush()

            writtenBytes += bytes.size

            true
        } catch (throwable: Throwable) {
            Log.w(TAG, "could not write ${bytes.size} bytes to ${recordingFile?.absolutePath}", throwable)

            // A write that failed half way (ENOSPC and friends) left a prefix of the batch in the
            // file: retrying on top of it would duplicate that prefix. Cut the file back to the
            // last complete flush and keep the bytes buffered for the next attempt instead of
            // dropping them
            rollbackToWrittenLocked(out)
            pending.write(bytes)

            false
        }
    }

    /**
     * Flushes the buffer, retrying a few times.
     *
     * Deliberately not called from inside [writeLock] while it suspends: the retry delay happens
     * outside the monitor so the collector is never blocked behind a slow storage.
     */
    private suspend fun flushPendingWithRetry(): Boolean {
        var attempt = 0

        while (true) {
            if (synchronized(writeLock) { flushLocked() }) return true

            attempt++

            if (attempt >= FLUSH_ATTEMPTS) {
                Log.w(TAG, "could not flush the virtual display recording after $attempt attempts")

                return false
            }

            delay(FLUSH_RETRY_STEP_MS * attempt)
        }
    }

    /**
     * fsync of the recording file, so the data is on the storage and not only in the page cache.
     *
     * Called on every critical point (stop, a failed session, and every [SYNC_INTERVAL_MS] while
     * recording): a recording that says it captured N lines but is empty after a power cut is
     * worse than no recording at all.
     */
    private fun syncLocked() {
        val out = writer as? FileOutputStream ?: return

        runCatching { out.fd.sync() }.onFailure {
            Log.w(TAG, "could not sync ${recordingFile?.absolutePath}", it)
        }
    }

    /**
     * Flushes, fsyncs and closes the stream. Flushes first (this is the last chance a buffered
     * batch has to reach the file) and reports whether it succeeded.
     */
    private suspend fun flushAndClose(): Boolean = withContext(ioDispatcher) {
        val flushed = flushPendingWithRetry()

        synchronized(writeLock) {
            syncLocked()
            runCatching { writer?.close() }.onFailure {
                Log.w(TAG, "could not close the virtual display recording", it)
            }
            writer = null
            pending.reset()
        }

        flushed
    }

    /**
     * Truncates the recording file back to the last fully written flush after a failed write.
     * Caller must hold [writeLock].
     */
    private fun rollbackToWrittenLocked(out: FileOutputStream) {
        runCatching {
            out.channel.truncate(writtenBytes)
            out.channel.position(writtenBytes)
        }.onFailure {
            Log.w(TAG, "could not truncate the virtual display recording after a failed write", it)
        }
    }

    private fun formatTimestamp(time: Long): String =
        DATE_TIME_FORMAT.get()!!.format(Date(time))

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
