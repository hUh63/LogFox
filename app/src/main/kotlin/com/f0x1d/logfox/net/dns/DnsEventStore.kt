package com.f0x1d.logfox.net.dns

import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

enum class DnsCategory {
    NORMAL,
    AD,
    TRACKER,
    VIDEO,
}

/**
 * One resolved (or failed) DNS query as seen on the tun device.
 *
 * [uid] is -1 and [packageName] is null when the owner of the socket could not be resolved: the
 * value is never guessed from the domain, an unattributed query stays unattributed.
 */
data class DnsEvent(
    val timestamp: Long,
    val qname: String,
    val qtype: Int,
    val rcode: Int,
    val ips: List<String>,
    val cname: String?,
    val ttl: Int,
    val elapsedMs: Long,
    val uid: Int,
    val packageName: String?,
    val vendor: String?,
    val category: DnsCategory,
)

/**
 * Process-wide buffer of captured DNS events.
 *
 * Queries arrive on the tun reader thread, answers on the relay pool: everything here is
 * synchronized, and the flow is published at most once per [PUBLISH_INTERVAL_MS] so a burst of
 * 200 queries does not re-render the list 200 times.
 *
 * The published list is newest first: the UI shows it as it is, without reversing (and copying)
 * 5000 rows on the main thread on every tick.
 */
@Singleton
class DnsEventStore @Inject constructor() {

    /** Counter snapshot for the stats line, maintained on add instead of per frame. */
    data class Stats(val total: Int, val ad: Int, val tracker: Int, val video: Int)

    private val lock = Any()

    /** Ring buffer: the oldest event is dropped when it is full, a capture can run for hours. */
    private val buffer = ArrayDeque<DnsEvent>(MAX_EVENTS)

    private val flow = MutableStateFlow<List<DnsEvent>>(emptyList())

    /** Throttled view of the buffer for the UI, newest first. */
    val events: StateFlow<List<DnsEvent>> = flow.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Somebody added (or cleared) something since the last publish. */
    private val pending = AtomicBoolean(false)

    /** Serialises the publishes: two of them used to be able to overwrite each other. */
    private val publishLock = Any()

    /** Kept under [lock] only. */
    private var total = 0
    private var ad = 0
    private var tracker = 0
    private var video = 0

    @Volatile
    private var lastPublishAtMs = 0L

    /**
     * One resident ticker for the whole life of the store.
     *
     * Every `add` used to `launch { delay(250) }` its own coroutine: a burst of 200 queries
     * created up to 200 of them, and they all published 250 ms later.
     */
    init {
        scope.launch {
            while (isActive) {
                delay(PUBLISH_INTERVAL_MS)

                if (pending.get()) publish()
            }
        }
    }

    fun add(event: DnsEvent) {
        synchronized(lock) {
            if (buffer.size >= MAX_EVENTS) {
                countLocked(buffer.removeFirst(), -1)
            }

            buffer.addLast(event)

            countLocked(event, 1)
        }

        pending.set(true)

        // After a quiet period an event is published right away, so a single query does not
        // look 250 ms behind
        if (SystemClock.elapsedRealtime() - lastPublishAtMs >= PUBLISH_INTERVAL_MS) publish()
    }

    fun clear() {
        synchronized(lock) {
            buffer.clear()
            total = 0
            ad = 0
            tracker = 0
            video = 0
        }

        publish()
    }

    /** Immutable copy in arrival order (oldest first), for the MCP tool. */
    fun eventsSnapshot(): List<DnsEvent> = synchronized(lock) { buffer.toList() }

    /** O(1) counters for the stats line. */
    fun stats(): Stats = synchronized(lock) { Stats(total, ad, tracker, video) }

    /** Adds (`delta = 1`) or removes (`delta = -1`) one event from the counters. */
    private fun countLocked(event: DnsEvent, delta: Int) {
        total += delta

        when (event.category) {
            DnsCategory.AD -> ad += delta
            DnsCategory.TRACKER -> tracker += delta
            DnsCategory.VIDEO -> video += delta
            DnsCategory.NORMAL -> Unit
        }
    }

    /**
     * Takes the snapshot and publishes it.
     *
     * Serialised on [publishLock]: the immediate publish an `add` does after a quiet period runs
     * on the tun reader thread while the ticker publishes on a Default thread, and the two could
     * write their snapshots in the opposite order - the older list then won and the newest
     * events stayed invisible until something else arrived.
     */
    private fun publish() {
        synchronized(publishLock) {
            // Cleared BEFORE the snapshot: an event that arrives while the copy is being taken
            // sets the flag again and is picked up by the next tick. Clearing it afterwards would
            // drop exactly that event.
            pending.set(false)

            val snapshot = synchronized(lock) { buffer.toList() }.asReversed()

            lastPublishAtMs = SystemClock.elapsedRealtime()

            flow.value = snapshot
        }
    }

    companion object {
        const val MAX_EVENTS = 5000

        private const val PUBLISH_INTERVAL_MS = 250L
    }
}
