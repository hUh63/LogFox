package com.f0x1d.logfox.activitychain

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
            } catch (_: Throwable) {
                null
            }

            if (hop != null) publishThrottled()
        }

        if (newest > lastLineId) lastLineId = newest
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
