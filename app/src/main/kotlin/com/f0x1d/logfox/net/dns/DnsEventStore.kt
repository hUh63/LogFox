package com.f0x1d.logfox.net.dns

import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
 */
@Singleton
class DnsEventStore @Inject constructor() {

    private val lock = Any()

    /** Ring buffer: the oldest event is dropped when it is full, a capture can run for hours. */
    private val buffer = ArrayDeque<DnsEvent>(MAX_EVENTS)

    private val flow = MutableStateFlow<List<DnsEvent>>(emptyList())

    /** Throttled view of the buffer for the UI. */
    val events: StateFlow<List<DnsEvent>> = flow.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val publishScheduled = AtomicBoolean(false)

    @Volatile
    private var lastPublishAtMs = 0L

    fun add(event: DnsEvent) {
        synchronized(lock) {
            if (buffer.size >= MAX_EVENTS) buffer.removeFirst()

            buffer.addLast(event)
        }

        val publishNow = SystemClock.elapsedRealtime() - lastPublishAtMs >= PUBLISH_INTERVAL_MS

        schedulePublish(publishNow)
    }

    fun clear() {
        synchronized(lock) { buffer.clear() }

        publish()
    }

    /** Immutable copy, for the MCP tool and anything else that is not a flow collector. */
    fun eventsSnapshot(): List<DnsEvent> = synchronized(lock) { buffer.toList() }

    private fun schedulePublish(immediate: Boolean) {
        if (!publishScheduled.compareAndSet(false, true)) return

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
        // The flag is released before the snapshot is taken: an event added from now on always
        // finds the flag free and schedules another publish, so nothing can stay unpublished
        publishScheduled.set(false)
        lastPublishAtMs = SystemClock.elapsedRealtime()

        val snapshot = synchronized(lock) { buffer.toList() }

        flow.value = snapshot
    }

    companion object {
        const val MAX_EVENTS = 5000

        private const val PUBLISH_INTERVAL_MS = 250L
    }
}
