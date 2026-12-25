package com.f0x1d.logfox.sensitive

import com.f0x1d.logfox.feature.logging.api.domain.GetLogsAppendedTotalUseCase
import com.f0x1d.logfox.feature.logging.api.domain.GetLogsFlowUseCase
import com.f0x1d.logfox.feature.logging.api.model.LogLine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Process-wide ring buffer of everything [SensitiveDetector] recognised in the log stream.
 *
 * It has no logcat of its own: [GetLogsFlowUseCase] is the very buffer the log screen renders,
 * published at most once per update tick. The store walks the new lines from the tail until it
 * reaches the id it saw last (exactly like `ActivityChainStore`), so a tick that appended three
 * lines costs three detections - never a scan of the ten thousand lines the buffer holds.
 *
 * Where the credential values live: **only here**, in memory, capped at [MAX_EVENTS] entries and
 * at [MAX_TOTAL_CHARS] characters in total, with every value capped at
 * [SensitiveDetector.MAX_VALUE_CHARS] and every original line kept as a
 * [SENSITIVE_MAX_RAW_LINE_CHARS]-character preview. Nothing is written to a file, to the database
 * or to logcat - a JWT pasted into the panel is gone with the process.
 *
 * [start] is idempotent, so the screen calls it on open and the application may call it at
 * start-up; whichever comes first wins.
 */
/** Fallback for manual constructions in tests; Hilt always injects the real use case. */
private val NO_OP_APPENDED_TOTAL = object : GetLogsAppendedTotalUseCase {
    override suspend fun invoke(): Long = 0L
}

@Singleton
class SensitiveEventStore @Inject constructor(
    private val getLogsFlowUseCase: GetLogsFlowUseCase,
    private val getLogsAppendedTotalUseCase: GetLogsAppendedTotalUseCase = NO_OP_APPENDED_TOTAL,
) {

    private companion object {
        /**
         * Events kept in memory.
         *
         * Every event carries its value (up to 4 KB) and its raw line, i.e. plain-text credentials
         * that live for the whole session: 2000 of them were ~30 MB of secrets in a process that
         * is otherwise sized for a log buffer. A few hundred is more than the panel ever shows at
         * once and the char budget below is what really bounds the memory.
         */
        const val MAX_EVENTS = 600

        /**
         * Characters kept for everything the ring buffer holds (value + raw line + description).
         *
         * The count is the thing that actually decides the footprint: 600 events of a 4 KB value
         * would still be 2.4 M characters, so the oldest events are dropped once the budget is
         * reached, whatever their number.
         */
        const val MAX_TOTAL_CHARS = 1_000_000

        /** Publishes at most four times a second, so a burst re-renders the list once. */
        const val PUBLISH_INTERVAL_MS = 250L

        /** Upper bound of the lines one tick may look at (a logcat dump can append thousands). */
        const val MAX_LINES_PER_TICK = 2048
    }

    private val lock = Any()

    /** Ring buffer: the oldest event is dropped when it is full. */
    private val buffer = ArrayDeque<SensitiveEvent>(MAX_EVENTS)

    /** Characters held by the events in [buffer]; guarded by [lock]. */
    private var totalChars = 0

    private val ids = AtomicLong(0)

    private val flow = MutableStateFlow<List<SensitiveEvent>>(emptyList())

    /** Throttled view of the buffer, newest event last. */
    val events: StateFlow<List<SensitiveEvent>> = flow.asStateFlow()

    /**
     * A plain scope: the store is a Hilt singleton and outlives every collector, and the only
     * thing it runs is one publish ping and the collector that lives as long as the process.
     */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val startLock = Any()

    private var feedJob: Job? = null

    private val publishPending = AtomicBoolean(false)

    @Volatile
    private var lastPublishAtMs = 0L

    /** Newest log line id that was already handed to the detector. */
    @Volatile
    private var lastLineId: Long = Long.MIN_VALUE

    /** Oldest buffered line id of the snapshot consumed last (see `ActivityChainStore`). */
    @Volatile
    private var lastHeadId: Long = Long.MIN_VALUE

    /** Session append counter sampled at the last tick (see `ActivityChainStore`). */
    @Volatile
    private var lastAppendedTotal: Long = 0L

    /**
     * Starts following the log stream. Idempotent: the first caller (the screen or the
     * application) wins, the others are no-ops.
     */
    fun start() {
        synchronized(startLock) {
            if (feedJob?.isActive == true) return

            feedJob = scope.launch {
                getLogsFlowUseCase().collect { lines ->
                    if (lines.isEmpty()) return@collect

                    consume(lines, appendedTotal())
                }
            }
        }
    }

    /** Immutable copy, for anything that is not a flow collector. */
    fun snapshot(): List<SensitiveEvent> = synchronized(lock) { buffer.toList() }

    fun clear() {
        synchronized(lock) {
            buffer.clear()
            totalChars = 0
        }

        publish()
    }

    private fun consume(lines: List<LogLine>, sessionAppendedTotal: Long = lastAppendedTotal) {
        if (lines.isEmpty()) return

        val newest = lines.last().id
        val oldest = lines.first().id

        // The tail alone misses a new session that grew past the old tail between two ticks.
        // All three signals match the log screen (see ActivityChainStore.consume).
        val restarted = newest < lastLineId ||
            oldest < lastHeadId ||
            (lastAppendedTotal > 0L && sessionAppendedTotal < lastAppendedTotal)

        if (restarted) {
            lastLineId = Long.MIN_VALUE
            lastHeadId = Long.MIN_VALUE
        }

        val pending = ArrayList<LogLine>(8)
        var index = lines.size - 1
        while (index >= 0 && pending.size < MAX_LINES_PER_TICK) {
            val line = lines[index]

            if (line.id <= lastLineId) break

            pending.add(line)
            index--
        }

        // The list is chronological, the walk above went backwards: events have to be recorded
        // in the order they were logged or the panel reads newest first
        for (position in pending.indices.reversed()) {
            record(pending[position])
        }

        if (newest > lastLineId) lastLineId = newest
        if (oldest > lastHeadId) lastHeadId = oldest
        lastAppendedTotal = sessionAppendedTotal
    }

    private suspend fun appendedTotal(): Long = try {
        getLogsAppendedTotalUseCase()
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (_: Throwable) {
        lastAppendedTotal
    }

    private fun record(line: LogLine) {
        // Never log from here: a line written by this collector would be collected again and the
        // log screen would end up in a self-feeding loop
        val matches = try {
            SensitiveDetector.detect(line.content)
        } catch (_: Throwable) {
            return
        }

        if (matches.isEmpty()) return

        // A preview of the line, not the line: the value of the match is kept in full (up to
        // MAX_VALUE_CHARS), the surrounding text only up to the preview length
        val rawLineTruncated = line.content.length > SENSITIVE_MAX_RAW_LINE_CHARS
        val rawLine = if (rawLineTruncated) {
            line.content.take(SENSITIVE_MAX_RAW_LINE_CHARS)
        } else {
            line.content
        }

        synchronized(lock) {
            for (match in matches) {
                if (buffer.size >= MAX_EVENTS) totalChars -= dropOldest()

                buffer.addLast(
                    SensitiveEvent(
                        id = ids.incrementAndGet(),
                        timestamp = line.dateAndTime,
                        kind = match.kind,
                        value = match.value,
                        description = match.description,
                        sourceTag = line.tag,
                        packageName = line.packageName,
                        rawLine = rawLine,
                        truncated = match.truncated,
                        rawLineTruncated = rawLineTruncated,
                    ).also { event -> totalChars += event.chars() },
                )

                // The budget wins over the count: a few thousand 4 KB values are the thing that
                // would be held in memory, not the number of rows
                while (totalChars > MAX_TOTAL_CHARS && buffer.size > 1) totalChars -= dropOldest()
            }
        }

        publishThrottled()
    }

    /** Drops the oldest event and returns how many characters it held. Runs with [lock] held. */
    private fun dropOldest(): Int {
        if (buffer.isEmpty()) return 0

        val removed = buffer.removeFirst()

        return removed.chars()
    }

    /** What one event costs the buffer: its strings are what the process holds. */
    private fun SensitiveEvent.chars(): Int =
        value.length + rawLine.length + description.length + sourceTag.length + (packageName?.length ?: 0)

    private fun publishThrottled() {
        val now = System.nanoTime() / 1_000_000

        if (now - lastPublishAtMs < PUBLISH_INTERVAL_MS) {
            // One ping is enough for a whole burst: the snapshot is taken when it fires
            if (!publishPending.compareAndSet(false, true)) return

            scope.launch {
                delay(PUBLISH_INTERVAL_MS)

                publish()
            }

            return
        }

        publish()
    }

    private fun publish() {
        // Released before the snapshot is taken: an event added from now on always finds the
        // flag free and schedules another publish, so nothing can stay unpublished
        publishPending.set(false)
        lastPublishAtMs = System.nanoTime() / 1_000_000

        val snapshot = synchronized(lock) { buffer.toList() }

        flow.value = snapshot
    }
}
