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
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import timber.log.Timber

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
 *
 * The owner is allowed to arrive *after* the event was recorded. The kernel lookup that maps a
 * socket to its uid is a binder round trip, so it never runs on the thread that reads the tunnel
 * (see [DnsAttribution] / [DnsVpnService]): the event is stored with -1/null and
 * [DnsEventStore.updateAttribution] patches the row a few dozen milliseconds later. An event
 * therefore is not a frozen fact the instant it shows up: whoever reads the buffer sees either
 * "owner not known yet" or "owner known", and both mean exactly that - never a wrong owner.
 *
 * [id] is assigned by [DnsEventStore.add], not by the producer, and is what identifies the row:
 * [DnsEventStore.updateAttribution] patches by it and the list adapter finds a row again by it
 * (the instance of a row is replaced when its owner is filled in). A producer leaves it at 0.
 *
 * [watched] is set by [DnsEventStore.add] from the user's watch list ([DnsWatchList]) and never
 * by a producer: it is a fact about the list at the moment the event entered the ring, so a row
 * shows the badge even if the pattern is removed a second later.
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
    val watched: Boolean = false,
    val id: Long = 0L,
)

/**
 * Process-wide buffer of captured DNS events.
 *
 * Queries arrive on the tun reader thread, answers on the relay pool, the socket-to-app lookup on
 * the attribution pool: everything here is synchronized, and the flow is published at most once
 * per [PUBLISH_INTERVAL_MS] so a burst of 200 queries does not re-render the list 200 times.
 *
 * The published list is newest first: the UI shows it as it is, without reversing (and copying)
 * 5000 rows on the main thread on every tick. [eventsSnapshot] keeps the arrival order (oldest
 * first) for the MCP tool.
 *
 * Two views of the same buffer, so both have to stay consistent:
 *  - the ring itself, oldest first, with the ids strictly ascending (the store hands them out
 *    under the same lock that appends, and [updateAttribution] binary searches by them),
 *  - the four counters, which are moved by exactly the events that enter or leave the ring.
 */
@Singleton
class DnsEventStore @Inject constructor(
    private val watchList: DnsWatchList,
) {

    /**
     * Counter snapshot for the stats line, maintained on add instead of per frame.
     *
     * [watched] is how many rows currently in the ring matched the watch list and [domains] how
     * many distinct names the ring holds - both moved by exactly the events that enter or leave
     * it, like the four category counters.
     */
    data class Stats(
        val total: Int,
        val ad: Int,
        val tracker: Int,
        val video: Int,
        val watched: Int = 0,
        val domains: Int = 0,
    )

    /**
     * One aggregated name: how often it was asked, when it was last seen and what it is.
     *
     * [count] only counts the rows still in the ring (a name that was only queried an hour ago
     * and has been evicted since is gone from the map, like it is gone from the list).
     */
    data class DomainStat(
        val domain: String,
        val count: Int,
        val lastSeen: Long,
        val watched: Boolean,
        val category: DnsCategory,
        val vendor: String?,
    )

    /** Mutable aggregate of one name; guarded by [lock] and never handed out as is. */
    private class DomainCounter(
        var count: Int,
        var lastSeen: Long,
        var watched: Boolean,
        var category: DnsCategory,
        var vendor: String?,
    )

    private val lock = Any()

    /** Ring buffer: the oldest event is dropped when it is full, a capture can run for hours. */
    private val buffer = ArrayDeque<DnsEvent>(MAX_EVENTS)

    /** name -> aggregate over the rows in [buffer]; guarded by [lock]. */
    private val domains = HashMap<String, DomainCounter>()

    private val flow = MutableStateFlow<List<DnsEvent>>(emptyList())

    /** Throttled view of the buffer for the UI, newest first. */
    val events: StateFlow<List<DnsEvent>> = flow.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Somebody added, cleared or patched something since the last publish. */
    private val pending = AtomicBoolean(false)

    /** Serialises the publishes: two of them used to be able to overwrite each other. */
    private val publishLock = Any()

    /** Kept under [lock] only. Never reused, not even by [clear]: an id identifies one row. */
    private var nextId = 0L

    /** Kept under [lock] only. */
    private var total = 0
    private var ad = 0
    private var tracker = 0
    private var video = 0
    private var watched = 0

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

    /**
     * Stores [event] and returns the id it was given.
     *
     * The id is handed out here, under the deque's lock, instead of by the producer: producers
     * are three different threads (the tun reader and the relay pool) and their ids would arrive
     * out of order, which would break the "ids ascend with the buffer" invariant that
     * [updateAttribution] relies on to find a row without scanning 5000 entries.
     */
    fun add(event: DnsEvent): Long {
        // The watch list is a pure in-memory probe over at most 200 patterns - no lock, no I/O,
        // no binder - so it runs right here on the producer's thread: the flag has to be part
        // of the row that is stored, not a second pass every reader would have to repeat.
        // A broken list must never stop a capture, hence the guard.
        val isWatched = event.watched ||
            runCatching { watchList.matches(event.qname) }.getOrDefault(false)

        val id: Long = synchronized(lock) {
            if (buffer.size >= MAX_EVENTS) {
                countLocked(buffer.removeFirst(), -1)
            }

            val newId = ++nextId
            val stored = event.copy(id = newId, watched = isWatched)

            buffer.addLast(stored)

            countLocked(stored, 1)

            newId
        }

        pending.set(true)

        // After a quiet period an event is published right away, so a single query does not
        // look 250 ms behind
        publishIfDue()

        // Throttled per name inside the watch list and posted from its own thread: the caller
        // is the thread that reads the tunnel and must never wait for system_server
        if (isWatched) {
            runCatching { watchList.notifyHit(event.qname) }
                .onFailure { Timber.w(it, "DNS capture: could not announce a watched name") }
        }

        return id
    }

    /**
     * Fills in the owner of an event that was recorded before its owner was known.
     *
     * Called from the attribution pool, once per resolved socket. Returns true when the row was
     * still in the ring and really changed.
     *
     * A row that is gone - the ring wrapped past it, or [clear] ran while the lookup was in
     * flight - is silently ignored: a late answer about an event nobody can see any more is not
     * an error. Nothing is re-added.
     *
     * This does not publish on its own: a burst of lookups completing is not worth a snapshot
     * each, the resident ticker picks the change up within [PUBLISH_INTERVAL_MS]. That is the
     * only delay between the lookup and the patched row being visible to the list and to
     * `dns_events` - tens of milliseconds, always bounded by one tick.
     */
    fun updateAttribution(eventId: Long, uid: Int, packageName: String?): Boolean {
        synchronized(lock) {
            val index = indexOfIdLocked(eventId)
            if (index < 0) return false

            val current = buffer[index]

            // The same owner again (a second query from a socket we already know, or a lookup
            // that failed and is simply confirming -1/null): nothing to do, and above all no
            // publish
            if (current.uid == uid && current.packageName == packageName) return false

            // The category does not move, so neither do the counters: the row is replaced, not
            // re-counted
            buffer[index] = current.copy(uid = uid, packageName = packageName)
        }

        pending.set(true)

        return true
    }

    fun clear() {
        synchronized(lock) {
            buffer.clear()
            domains.clear()
            total = 0
            ad = 0
            tracker = 0
            video = 0
            watched = 0
        }

        publish()
    }

    /** Immutable copy in arrival order (oldest first), for the MCP tool. */
    fun eventsSnapshot(): List<DnsEvent> = synchronized(lock) { buffer.toList() }

    /** O(1) counters for the stats line. */
    fun stats(): Stats = synchronized(lock) { Stats(total, ad, tracker, video, watched, domains.size) }

    /**
     * The names in the ring, busiest first (ties: most recently seen first).
     *
     * The map is maintained incrementally by [add] and the eviction path, so this only sorts -
     * it never walks the 5000-row ring. A name that was evicted since is simply not there.
     *
     * @param limit how many rows to return, clamped to [1]..[MAX_DOMAIN_STATS]
     * @param contains optional case-insensitive substring filter on the name
     */
    fun domainStats(limit: Int = DEFAULT_DOMAIN_STATS, contains: String? = null): List<DomainStat> {
        val needle = contains?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }

        val snapshot = synchronized(lock) {
            domains.entries.map { (name, counter) ->
                DomainStat(
                    domain = name,
                    count = counter.count,
                    lastSeen = counter.lastSeen,
                    watched = counter.watched,
                    category = counter.category,
                    vendor = counter.vendor,
                )
            }
        }

        return snapshot
            .asSequence()
            .filter { stat -> needle == null || stat.domain.lowercase(Locale.ROOT).contains(needle) }
            .sortedWith(
                compareByDescending<DomainStat> { stat -> stat.count }
                    .thenByDescending { stat -> stat.lastSeen },
            )
            .take(limit.coerceIn(1, MAX_DOMAIN_STATS))
            .toList()
    }

    /** Adds (`delta = 1`) or removes (`delta = -1`) one event from the counters. */
    private fun countLocked(event: DnsEvent, delta: Int) {
        total += delta

        when (event.category) {
            DnsCategory.AD -> ad += delta
            DnsCategory.TRACKER -> tracker += delta
            DnsCategory.VIDEO -> video += delta
            DnsCategory.NORMAL -> Unit
        }

        if (event.watched) watched += delta

        countDomainLocked(event, delta)
    }

    /**
     * Moves the aggregate of one name by [delta]. Must be called while holding [lock].
     *
     * Incremental on purpose: the list is republished four times a second, and a "count per
     * name" rebuilt from 5000 rows on every tick is exactly the kind of work that made the
     * capture screen freeze. An entry that reaches 0 is dropped, so the map never keeps a name
     * that is no longer in the ring - [stats] reports its size as the distinct-name count.
     */
    private fun countDomainLocked(event: DnsEvent, delta: Int) {
        val name = event.qname
        if (name.isEmpty()) return

        if (delta > 0) {
            val existing = domains[name]

            if (existing == null) {
                domains[name] = DomainCounter(
                    count = delta,
                    lastSeen = event.timestamp,
                    watched = event.watched,
                    category = event.category,
                    vendor = event.vendor,
                )

                return
            }

            existing.count += delta

            if (event.timestamp > existing.lastSeen) existing.lastSeen = event.timestamp

            // Sticky: one watched (or classified) row is enough for the name to be described
            // that way - the classification is a property of the name, so the rows agree anyway
            if (event.watched) existing.watched = true

            if (existing.category == DnsCategory.NORMAL && event.category != DnsCategory.NORMAL) {
                existing.category = event.category
            }

            if (existing.vendor == null) existing.vendor = event.vendor

            return
        }

        val existing = domains[name] ?: return

        existing.count += delta

        if (existing.count <= 0) domains.remove(name)
    }

    /**
     * Index of [eventId] in the ring, or -1.
     *
     * The ids in the buffer are strictly ascending (see [add]), so this is a binary search over
     * the deque's O(1) index access instead of a scan of up to [MAX_EVENTS] entries per resolved
     * socket.
     */
    private fun indexOfIdLocked(eventId: Long): Int {
        val size = buffer.size
        if (size == 0) return -1

        // The two ends answer the common misses (too old / not there yet) without a search
        if (eventId <= buffer[0].id || eventId > buffer[size - 1].id) {
            return if (eventId == buffer[0].id) 0 else -1
        }

        var low = 0
        var high = size - 1

        while (low <= high) {
            val middle = (low + high) ushr 1
            val middleId = buffer[middle].id

            when {
                middleId == eventId -> return middle
                middleId < eventId -> low = middle + 1
                else -> high = middle - 1
            }
        }

        return -1
    }

    /** Publishes right away when the last publish is old enough. */
    private fun publishIfDue() {
        if (SystemClock.elapsedRealtime() - lastPublishAtMs >= PUBLISH_INTERVAL_MS) publish()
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

        /** Default page size of [domainStats] (the "top names" summary). */
        const val DEFAULT_DOMAIN_STATS = 30

        /** Upper bound of what [domainStats] will ever return in one call. */
        const val MAX_DOMAIN_STATS = 500

        private const val PUBLISH_INTERVAL_MS = 250L
    }
}
