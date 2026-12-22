package com.f0x1d.logfox.net.dns

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.f0x1d.logfox.core.context.makeActivityPendingIntent
import com.f0x1d.logfox.core.ui.icons.Icons
import com.f0x1d.logfox.feature.strings.Strings
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import timber.log.Timber
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The user's "watched domains" list for the DNS-only capture.
 *
 * A list of up to [MAX_ENTRIES] patterns, persisted in [SharedPreferences] (the list is the only
 * thing stored - nothing about what was captured is written to disk). Three match modes, all
 * case insensitive on label boundaries:
 *
 *  - [MatchMode.EXACT] - the queried name is exactly the pattern (`=host.example`),
 *  - [MatchMode.SUFFIX] - the name is the pattern or a subdomain of it (`example.com`, written
 *    `*.example.com` as well), which is what a plain `example.com` in the box means,
 *  - [MatchMode.CONTAINS] - the name contains the text anywhere (`~tracker`).
 *
 * The suffix rule is a label boundary match, the same rule [DomainVendorDb] uses: `notexample.com`
 * is not a hit for `example.com`, `ads.example.com` is.
 *
 * Reading side: [matches] is a pure in-memory probe over a volatile snapshot - no lock, no I/O,
 * no binder - because it runs on the thread that reads the tun device for every single query.
 * The write side ([add]/[remove]/[clear]) rebuilds that snapshot under a lock and republishes
 * [entries], which is what the manage dialog renders.
 *
 * A hit is announced by [notifyHit], throttled per name by [HIT_THROTTLE_MS] and posted on a
 * thread of its own: the caller is the event producer (the tun reader), which must never wait
 * for system_server.
 */
@Singleton
class DnsWatchList @Inject constructor(
    @ApplicationContext private val context: Context,
) {

    /** How a pattern is compared against a queried name. */
    enum class MatchMode { EXACT, SUFFIX, CONTAINS }

    /**
     * One watched pattern. [pattern] is always trimmed, lower-cased and without a trailing dot,
     * so matching never has to normalise anything per query.
     */
    data class Entry(val pattern: String, val mode: MatchMode) {

        /**
         * What the manage dialog lists. The leading marker is the same one [parse] understands,
         * so a row can be copied out and typed back in.
         */
        val label: String
            get() = when (mode) {
                MatchMode.EXACT -> "=$pattern"
                MatchMode.SUFFIX -> "*.$pattern"
                MatchMode.CONTAINS -> "~$pattern"
            }
    }

    /** Immutable, pre-split view of the list that [matches] reads without any locking. */
    private class Snapshot(
        val entries: List<Entry>,
        private val exact: Set<String>,
        private val suffixes: List<String>,
        private val contains: List<String>,
    ) {

        fun matches(name: String): Boolean {
            if (name.isEmpty()) return false

            if (exact.contains(name)) return true

            // Label boundary: equal, or a subdomain - never a plain `endsWith` of the whole
            // string, which reported `notexample.com` as a hit for `example.com`
            for (suffix in suffixes) {
                if (name == suffix || name.endsWith(".$suffix")) return true
            }

            for (needle in contains) {
                if (name.contains(needle)) return true
            }

            return false
        }
    }

    private val lock = Any()

    /** Guarded by [lock] on write, read without it on the capture path. */
    @Volatile
    private var state = Snapshot(emptyList(), emptySet(), emptyList(), emptyList())

    private val _entries = MutableStateFlow<List<Entry>>(emptyList())

    /** The watched list as the dialog shows it; re-emits on every add/remove/clear. */
    val entries: StateFlow<List<Entry>> = _entries.asStateFlow()

    /** Per-name timestamp of the last notification, so one noisy domain cannot spam the shade. */
    private val hitTimes = ConcurrentHashMap<String, Long>()

    /**
     * One thread for the whole process: posting a notification is a binder round trip, and the
     * caller is the tun reader.
     */
    private val notifier: ExecutorService by lazy {
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "dns-watch-notifier").apply { isDaemon = true }
        }
    }

    // The stored list is a handful of lines: loading it here keeps [matches] free of any I/O,
    // which is what lets it run on the tun thread
    init {
        reload()
    }

    /**
     * Adds [input] to the list.
     *
     * `=` prefix is an exact match, `~` a substring, anything else - including
     * `*.example.com` - a suffix match.
     *
     * @return false when the text is not a usable pattern, or when the list is already at
     *   [MAX_ENTRIES]. Adding a pattern that is already watched is a no-op that answers true.
     */
    fun add(input: String): Boolean {
        val entry = parse(input, MatchMode.SUFFIX) ?: return false

        return add(entry)
    }

    /** Adds [entry] as is (its mode is kept). */
    fun add(entry: Entry): Boolean = synchronized(lock) {
        val current = state.entries

        val normalised = parse(entry.pattern, entry.mode) ?: return@synchronized false

        val duplicate = current.any { watched ->
            watched.mode == normalised.mode && watched.pattern == normalised.pattern
        }

        if (duplicate) return@synchronized true

        if (current.size >= MAX_ENTRIES) return@synchronized false

        val list = current + normalised

        install(list)
        persist(list)

        true
    }

    /** Removes [entry]; false when it was not in the list any more. */
    fun remove(entry: Entry): Boolean = synchronized(lock) {
        val current = state.entries

        val list = current.filterNot { watched ->
            watched.mode == entry.mode && watched.pattern == entry.pattern
        }

        if (list.size == current.size) return@synchronized false

        install(list)
        persist(list)

        true
    }

    fun clear() {
        synchronized(lock) {
            install(emptyList())
            persist(emptyList())
        }
    }

    /**
     * True when [qname] matches the watch list.
     *
     * A broken watch list must never stop a DNS capture, so the caller guards this call (see
     * [DnsEventStore.add]): an exception here would otherwise take the tun reader down.
     */
    fun matches(qname: String): Boolean {
        val snapshot = state

        if (snapshot.entries.isEmpty()) return false

        return snapshot.matches(normaliseName(qname))
    }

    /**
     * Posts the "a watched name was queried" notification for [qname].
     *
     * At most one notification per name per [HIT_THROTTLE_MS] (a video app resolving the same
     * host every second would otherwise keep the shade ringing). A single notification id is
     * reused: the newest hit replaces the previous one instead of stacking up dozens of them.
     */
    fun notifyHit(qname: String) {
        val name = normaliseName(qname)
        val now = SystemClock.elapsedRealtime()

        val previous = hitTimes[name]
        if (previous != null && now - previous < HIT_THROTTLE_MS) return

        hitTimes[name] = now
        pruneHitTimes(now)

        runCatching { notifier.execute { postHit(name) } }
            .onFailure { Timber.w(it, "DNS watch: could not queue the hit notification") }
    }

    /** Drops the timestamps of names that are silent again; the map must not grow forever. */
    private fun pruneHitTimes(now: Long) {
        if (hitTimes.size <= MAX_TRACKED_NAMES) return

        val iterator = hitTimes.entries.iterator()

        while (iterator.hasNext()) {
            if (now - iterator.next().value >= HIT_THROTTLE_MS) iterator.remove()
        }

        if (hitTimes.size > MAX_TRACKED_NAMES) hitTimes.clear()
    }

    private fun postHit(qname: String) {
        runCatching {
            ensureChannel()

            val text = context.getString(Strings.dns_watch_notification_text, qname)

            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setContentTitle(context.getString(Strings.dns_watch_notification_title))
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setSmallIcon(Icons.ic_logfox)
                .setAutoCancel(true)
                .setOnlyAlertOnce(false)
                .setContentIntent(
                    context.makeActivityPendingIntent<DnsCaptureActivity>(HIT_INTENT_ID) { },
                )
                .build()

            NotificationManagerCompat.from(context).notify(HIT_NOTIFICATION_ID, notification)
        }.onFailure { Timber.w(it, "DNS watch: could not post the hit notification") }
    }

    private fun ensureChannel() {
        runCatching {
            NotificationManagerCompat.from(context).createNotificationChannel(
                NotificationChannelCompat.Builder(CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_DEFAULT)
                    .setName(context.getString(Strings.dns_watch_channel))
                    .setShowBadge(true)
                    .build(),
            )
        }.onFailure { Timber.w(it, "DNS watch: could not create the notification channel") }
    }

    // ------------------------------------------------------------------ storage

    private fun prefs(): SharedPreferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** Reads the persisted list back. Called once, before the object is handed out. */
    private fun reload() {
        val raw = runCatching { prefs().getString(KEY_ENTRIES, null) }.getOrNull()

        val list = raw.orEmpty()
            .split('\n')
            .mapNotNull { line -> parse(line, MatchMode.SUFFIX) }
            .take(MAX_ENTRIES)

        synchronized(lock) { install(list) }
    }

    private fun persist(list: List<Entry>) {
        runCatching {
            prefs().edit()
                .putString(KEY_ENTRIES, list.joinToString("\n") { entry -> serialize(entry) })
                .apply()
        }.onFailure { Timber.w(it, "DNS watch list: could not be saved") }
    }

    /** One line of the persisted list. The leading marker is what [parse] reads back. */
    private fun serialize(entry: Entry): String = when (entry.mode) {
        MatchMode.EXACT -> "=${entry.pattern}"
        MatchMode.SUFFIX -> entry.pattern
        MatchMode.CONTAINS -> "~${entry.pattern}"
    }

    /** Publishes a new snapshot. Must be called while holding [lock]. */
    private fun install(list: List<Entry>) {
        val snapshot = Snapshot(
            entries = list,
            exact = list.filter { entry -> entry.mode == MatchMode.EXACT }.map { entry -> entry.pattern }.toSet(),
            suffixes = list.filter { entry -> entry.mode == MatchMode.SUFFIX }.map { entry -> entry.pattern },
            contains = list.filter { entry -> entry.mode == MatchMode.CONTAINS }.map { entry -> entry.pattern },
        )

        state = snapshot

        _entries.value = list
    }

    /**
     * Parses user input (or one persisted line) into an [Entry], or null when it is not usable.
     *
     * `=` prefix is an exact match, `~` a substring, everything else - including `*.example.com`
     * and `.example.com` - a suffix match. [defaultMode] is what a plain text would be.
     */
    private fun parse(input: String, defaultMode: MatchMode): Entry? {
        val text = input.trim()
        if (text.isEmpty()) return null

        var mode = defaultMode
        var body = text

        when (text[0]) {
            '=' -> {
                mode = MatchMode.EXACT
                body = text.substring(1)
            }

            '~' -> {
                mode = MatchMode.CONTAINS
                body = text.substring(1)
            }

            else -> if (mode != MatchMode.CONTAINS) {
                // "*.example.com" and ".example.com" both mean the suffix rule
                body = body.removePrefix("*.").removePrefix(".")
            }
        }

        val pattern = normaliseName(body)

        if (pattern.isEmpty() || pattern.length > MAX_PATTERN_LENGTH) return null

        // A name never carries whitespace, and a domain pattern never carries a path
        if (pattern.any { char -> char.isWhitespace() }) return null
        if (mode != MatchMode.CONTAINS && pattern.contains('/')) return null

        return Entry(pattern, mode)
    }

    private fun normaliseName(name: String): String = name.trim().trimEnd('.').lowercase(Locale.ROOT)

    companion object {
        /** How many names the list may hold. */
        const val MAX_ENTRIES = 200

        /** Longest pattern accepted - a DNS name never is. */
        private const val MAX_PATTERN_LENGTH = 253

        /** At most one notification per name in this window. */
        private const val HIT_THROTTLE_MS = 30_000L

        private const val MAX_TRACKED_NAMES = 256

        private const val PREFS_NAME = "dns_watch_list"
        private const val KEY_ENTRIES = "entries"

        private const val CHANNEL_ID = "dns_watch_hits"

        /** Different from the capture notification (8766) so both can be visible at once. */
        private const val HIT_NOTIFICATION_ID = 8790
        private const val HIT_INTENT_ID = 8791
    }
}
