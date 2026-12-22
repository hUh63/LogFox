package com.f0x1d.logfox.activitychain

import com.f0x1d.logfox.feature.logging.api.domain.GetLogsAppendedTotalUseCase
import com.f0x1d.logfox.feature.logging.api.domain.GetLogsFlowUseCase
import com.f0x1d.logfox.feature.logging.api.model.LogLevel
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
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Feeds [ActivityChainTracker] from the log stream the app is already collecting.
 *
 * There is no logcat of its own behind this: [GetLogsFlowUseCase] is the same buffer the log
 * screen renders, published at most once per update tick (a few hundred ms) with the lines that
 * were appended since the last one. The store walks that list from its tail until it reaches the
 * id it saw last, so a tick that appended three lines costs three `contains` checks - never a
 * scan of the 10 000 lines the buffer holds.
 *
 * The list of packages is published as a throttled [StateFlow] (same shape as the DNS and HTTP
 * capture stores) so a burst of launches re-renders the screen once, not once per line.
 */
@Singleton
class ActivityChainStore @Inject constructor(
    private val getLogsFlowUseCase: GetLogsFlowUseCase,
    private val getLogsAppendedTotalUseCase: GetLogsAppendedTotalUseCase,
) {

    private val tracker = ActivityChainTracker()

    /**
     * A plain scope: the store is a Hilt singleton and outlives every collector, and the only
     * thing it runs is one publish ping and the log collector that lives as long as the process.
     */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val startLock = Any()

    private var feedJob: Job? = null

    private val publishPending = AtomicBoolean(false)

    @Volatile
    private var lastPublishAtMs = 0L

    private val flow = MutableStateFlow<List<ActivityChainPackageSummary>>(emptyList())

    /** One row per package with at least one recognised launch, most recent first. */
    val packages: StateFlow<List<ActivityChainPackageSummary>> = flow.asStateFlow()

    /** Newest log line id that was already handed to the tracker. */
    @Volatile
    private var lastLineId: Long = Long.MIN_VALUE

    /**
     * Oldest buffered line id of the snapshot that was consumed last.
     *
     * Ids increase inside a session and the buffer only evicts from its head, so the head id can
     * only move forward - a head *behind* the one seen last means the buffer was cleared and a new
     * session started. Comparing the tail alone was not enough: a new session that appended more
     * lines between two ticks than the old session had reached with its tail produced a tail that
     * was already above [lastLineId], and every line of it was then treated as "already seen" -
     * events were dropped and the previous session's state was continued.
     */
    @Volatile
    private var lastHeadId: Long = Long.MIN_VALUE

    /**
     * Buffer session counter as sampled at the last tick.
     *
     * The same signal the log screen uses (`LogsReducer`): the counter restarts when the buffer is
     * cleared, which is exactly what a new session is - also when the ids of the new one have
     * already passed the id range of the old one.
     */
    @Volatile
    private var lastAppendedTotal: Long = 0L

    /**
     * Starts following the log stream. Idempotent: the first caller (the application, the
     * screen or the MCP tool) wins, the others are no-ops.
     */
    fun start() {
        synchronized(startLock) {
            if (feedJob?.isActive == true) return

            feedJob = scope.launch {
                getLogsFlowUseCase().collect { lines -> consume(lines) }
            }
        }
    }


    fun chain(packageName: String): List<ActivityHop> {
        start()

        return tracker.chain(packageName)
    }

    /** Immutable view of the package rows, for the MCP tool. */
    fun summaries(): List<ActivityChainPackageSummary> {
        start()

        return tracker.summaries()
    }

    fun hopCount(): Int = tracker.hopCount()

    fun clear() {
        tracker.clear()

        publish()
    }

    fun clear(packageName: String) {
        tracker.clear(packageName)

        publish()
    }

    private suspend fun consume(lines: List<LogLine>) {
        if (lines.isEmpty()) return

        val newest = lines.last().id
        val oldest = lines.first().id
        val sessionAppendedTotal = appendedTotal()

        // LogFox restarts the ids with the buffer, so a snapshot whose ids (or whose session
        // counter) went backwards is a new session and the whole list has to be read again. All
        // three signals together are what the log screen compares as well: the tail alone misses a
        // new session that grew past the old tail between two ticks.
        val restarted = newest < lastLineId ||
            oldest < lastHeadId ||
            (lastAppendedTotal > 0L && sessionAppendedTotal < lastAppendedTotal)

        if (restarted) {
            // The new session's ids start over, so both id marks belong to the session that is
            // over: leaving the head mark behind would make every following tick look like a
            // restart again and re-read the whole buffer over and over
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

        // The list is chronological, the walk above went backwards: the hops have to be recorded
        // in the order they happened or the chain would read newest first
        for (position in pending.indices.reversed()) {
            val line = pending[position]

            // Never log from here: a line written by this collector is collected again and the
            // log screen ends up in a self-feeding loop (the update loop in the logging service
            // carries the same warning)
            val hop = try {
                tracker.feed(
                    tag = line.tag,
                    content = line.content,
                    timestampMs = line.dateAndTime,
                    processPackage = line.packageName,
                )
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Throwable) {
                null
            }

            if (hop != null) {
                publishThrottled()

                continue
            }

            // Anything that is not a launch is attached to the hop it followed: an error or a
            // crash the app printed between two launches belongs to the screen that was open.
            // Only a line that *can* be one is looked at (the level compare is the cheap filter,
            // the string checks behind it only run for warnings and worse).
            if (line.level.carriesError() &&
                tracker.observeError(
                    packageName = line.packageName,
                    tag = line.tag,
                    content = line.content,
                    timestampMs = line.dateAndTime,
                )
            ) {
                publishThrottled()
            }
        }

        if (newest > lastLineId) lastLineId = newest
        if (oldest > lastHeadId) lastHeadId = oldest

        lastAppendedTotal = sessionAppendedTotal
    }

    /**
     * Lines appended to the buffer in this session, read from the same buffer the flow is
     * published from: O(1) and never a snapshot.
     *
     * A failure is not fatal here: the counter is only used to notice a cleared buffer, and the
     * id based signals keep working without it.
     */
    private suspend fun appendedTotal(): Long = try {
        getLogsAppendedTotalUseCase()
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (_: Throwable) {
        lastAppendedTotal
    }

    private fun publishThrottled() {
        val now = System.nanoTime() / 1_000_000

        schedulePublish(immediate = now - lastPublishAtMs >= PUBLISH_INTERVAL_MS)
    }

    private fun schedulePublish(immediate: Boolean) {
        if (!publishPending.compareAndSet(false, true)) return

        if (immediate) {
            publish()

            return
        }

        scope.launch {
            delay(PUBLISH_INTERVAL_MS)

            publish()
        }
    }

    private fun publish() {
        // Released before the snapshot is taken: a hop recorded from now on always finds the
        // flag free and schedules another publish, so nothing can stay unpublished
        publishPending.set(false)
        lastPublishAtMs = System.nanoTime() / 1_000_000

        flow.value = tracker.summaries()
    }

    private companion object {
        const val PUBLISH_INTERVAL_MS = 250L

        /** Upper bound of the work one tick may schedule (a logcat dump can append thousands). */
        const val MAX_LINES_PER_TICK = 4096
    }
}

/**
 * True for a level that can carry an error worth marking on a hop.
 *
 * A single enum comparison is the whole filter for the hot path: the string checks of the crash
 * detection behind it only run for warnings and worse, which is a small fraction of a logcat.
 */
private fun LogLevel.carriesError(): Boolean = when (this) {
    LogLevel.WARNING, LogLevel.ERROR, LogLevel.FATAL -> true
    else -> false
}
