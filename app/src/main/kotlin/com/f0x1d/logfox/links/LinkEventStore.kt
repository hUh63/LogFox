package com.f0x1d.logfox.links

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
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import timber.log.Timber
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Process-wide collector of the links that show up in the log stream.
 *
 * It has no logcat of its own: [GetLogsFlowUseCase] is the very buffer the log screen renders,
 * published at most once per update tick. Every tick is walked from its tail back to the id the
 * store saw last (the same walk [com.f0x1d.logfox.sensitive.SensitiveEventStore] and
 * `ActivityChainStore` do), so a tick that appended three lines costs three [LinkDetector.detect]
 * calls - never a scan of the ten thousand lines the buffer holds.
 *
 * Dedup: the ring is keyed by URL. The same URL printed again is *not* a second row - the row
 * moves to the front, its [LinkEvent.count] goes up and its `lastSeen` is updated, which is what
 * turns "the player printed its manifest every second" from 300 identical rows into one row with
 * a counter. The ring itself is capped at [MAX_EVENTS]; the entry that has not been seen for the
 * longest is dropped first, because the map is re-ordered on every touch.
 *
 * Nothing here is written to disk: the list lives in memory and dies with the process, like the
 * sensitive-value panel next to it.
 *
 * [start] is idempotent, so the screen calls it on open and the application may call it at
 * start-up; whichever comes first wins.
 */
/** Fallback for manual constructions in tests; Hilt always injects the real use case. */
private val NO_OP_APPENDED_TOTAL = object : GetLogsAppendedTotalUseCase {
    override suspend fun invoke(): Long = 0L
}

@Singleton
class LinkEventStore @Inject constructor(
    private val getLogsFlowUseCase: GetLogsFlowUseCase,
    private val getLogsAppendedTotalUseCase: GetLogsAppendedTotalUseCase = NO_OP_APPENDED_TOTAL,
) {

    private companion object {
        /** Distinct URLs kept before the least recently seen one is dropped. */
        const val MAX_EVENTS = 1000

        /** Publishes at most four times a second, so a burst re-renders the list once. */
        const val PUBLISH_INTERVAL_MS = 250L

        /** Upper bound of the lines one tick may look at (a logcat dump can append thousands). */
        const val MAX_LINES_PER_TICK = 2048
    }

    private val lock = Any()

    /**
     * url -> event, ordered by when the URL was last seen: a repeat moves its entry to the end,
     * so the oldest entry is always the first one and the published list (reversed) is newest
     * first. Guarded by [lock].
     */
    private val byUrl = LinkedHashMap<String, LinkEvent>()

    private val flow = MutableStateFlow<List<LinkEvent>>(emptyList())

    /** Throttled view of the ring, newest first - what the panel lists. */
    val events: StateFlow<List<LinkEvent>> = flow.asStateFlow()

    /**
     * A plain scope: the store is a Hilt singleton and outlives every collector, and the only
     * thing it runs is one publish tick and the collector that lives as long as the process.
     */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val publishPending = AtomicBoolean(false)

    /** Serialises the publishes: [clear] runs on the caller's thread, the ticker on its own. */
    private val publishLock = Any()

    private val startLock = Any()

    private var feedJob: Job? = null

    /** Newest log line id that was already handed to the detector. */
    @Volatile
    private var lastLineId: Long = Long.MIN_VALUE

    /** Oldest buffered line id of the snapshot consumed last (see `ActivityChainStore`). */
    @Volatile
    private var lastHeadId: Long = Long.MIN_VALUE

    /** Session append counter sampled at the last tick (see `ActivityChainStore`). */
    @Volatile
    private var lastAppendedTotal: Long = 0L

    init {
        // One resident ticker for the whole life of the store, like the DNS capture's: a burst
        // of lines only sets the flag, the ticker publishes once
        scope.launch {
            while (isActive) {
                delay(PUBLISH_INTERVAL_MS)

                if (publishPending.get()) publish()
            }
        }
    }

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

    /** Immutable copy in the order the ring holds it (newest first), for non collecting code. */
    fun snapshot(): List<LinkEvent> = synchronized(lock) { byUrl.values.toList().asReversed() }

    fun clear() {
        synchronized(lock) { byUrl.clear() }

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

        // The list is chronological, the walk above went backwards: the lines have to be
        // recorded in the order they were logged, or the ring order (and the counter) is off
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
            LinkDetector.detect(line.content)
        } catch (throwable: Throwable) {
            Timber.w(throwable, "Links: could not scan a log line")

            return
        }

        if (matches.isEmpty()) return

        val timestamp = line.dateAndTime.takeIf { it > 0L } ?: System.currentTimeMillis()
        val tag = line.tag.takeIf { it.isNotEmpty() }

        var changed = false

        synchronized(lock) {
            for (match in matches) {
                val existing = byUrl.remove(match.url)

                byUrl[match.url] = if (existing == null) {
                    LinkEvent(
                        url = match.url,
                        host = match.host,
                        kind = match.kind,
                        firstSeen = timestamp,
                        lastSeen = timestamp,
                        count = 1,
                        sourceTag = tag,
                    )
                } else {
                    existing.copy(
                        kind = match.kind,
                        lastSeen = maxOf(existing.lastSeen, timestamp),
                        count = existing.count + 1,
                        sourceTag = existing.sourceTag ?: tag,
                    )
                }

                changed = true
            }

            // The ring is ordered by last use, so the first entry is the one to drop
            while (byUrl.size > MAX_EVENTS) {
                val iterator = byUrl.entries.iterator()

                if (!iterator.hasNext()) break

                iterator.next()
                iterator.remove()
            }
        }

        if (changed) publishPending.set(true)
    }

    /** Takes the snapshot and publishes it; the ticker and [clear] both go through here. */
    private fun publish() {
        synchronized(publishLock) {
            // Cleared BEFORE the snapshot: a URL recorded while the copy is being taken sets the
            // flag again and is picked up by the next tick instead of being dropped
            publishPending.set(false)

            val snapshot = synchronized(lock) { byUrl.values.toList().asReversed() }

            flow.value = snapshot
        }
    }
}
