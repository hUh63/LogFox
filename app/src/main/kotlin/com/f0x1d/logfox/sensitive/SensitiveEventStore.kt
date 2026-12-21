package com.f0x1d.logfox.sensitive

import com.f0x1d.logfox.feature.logging.api.domain.GetLogsFlowUseCase
import com.f0x1d.logfox.feature.logging.api.model.LogLine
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
 * Where the credential values live: **only here**, in memory, capped at [MAX_EVENTS] entries
 * with every value capped at [SensitiveDetector.MAX_VALUE_CHARS]. Nothing is written to a file,
 * to the database or to logcat - a JWT pasted into the panel is gone with the process.
 *
 * [start] is idempotent, so the screen calls it on open and the application may call it at
 * start-up; whichever comes first wins.
 */
@Singleton
class SensitiveEventStore @Inject constructor(
    private val getLogsFlowUseCase: GetLogsFlowUseCase,
) {

    private companion object {
        const val MAX_EVENTS = 2000

        /** Publishes at most four times a second, so a burst re-renders the list once. */
        const val PUBLISH_INTERVAL_MS = 250L

        /** Upper bound of the lines one tick may look at (a logcat dump can append thousands). */
        const val MAX_LINES_PER_TICK = 2048
    }

    private val lock = Any()

    /** Ring buffer: the oldest event is dropped when it is full. */
    private val buffer = ArrayDeque<SensitiveEvent>(MAX_EVENTS)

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

    /**
     * Starts following the log stream. Idempotent: the first caller (the screen or the
     * application) wins, the others are no-ops.
     */
    fun start() {
        synchronized(startLock) {
            if (feedJob?.isActive == true) return

            feedJob = scope.launch {
                getLogsFlowUseCase().collect { lines -> consume(lines) }
            }
        }
    }

    /** Immutable copy, for anything that is not a flow collector. */
    fun snapshot(): List<SensitiveEvent> = synchronized(lock) { buffer.toList() }

    fun clear() {
        synchronized(lock) { buffer.clear() }

        publish()
    }

    private fun consume(lines: List<LogLine>) {
        if (lines.isEmpty()) return

        val newest = lines.last().id

        // LogFox restarts the ids with the buffer, so a lower id than the last one we saw means
        // "this is another session" and the whole list has to be read again
        if (newest < lastLineId) lastLineId = Long.MIN_VALUE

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

        val rawLine = line.content.take(SensitiveDetector.MAX_VALUE_CHARS)

        synchronized(lock) {
            for (match in matches) {
                if (buffer.size >= MAX_EVENTS) buffer.removeFirst()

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
                    ),
                )
            }
        }

        publishThrottled()
    }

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
