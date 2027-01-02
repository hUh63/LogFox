package com.f0x1d.logfox.mcp.impl.tools

import com.f0x1d.logfox.feature.logging.api.model.LogLevel
import com.f0x1d.logfox.feature.logging.api.model.LogLine
import com.f0x1d.logfox.mcp.impl.LogQuerySpec
import com.f0x1d.logfox.mcp.impl.batchMatchIndices
import com.f0x1d.logfox.mcp.impl.upperBound
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap

/**
 * One pass over the buffer, shared by every tool that summarises it.
 *
 * `log_stats` and `log_timeline` each walked the whole window themselves, and `log_timeline`
 * walked it twice (once for the time range, once to fill the buckets) - three line scans with
 * three predicate evaluations each for what a client typically asks back to back.
 *
 * The scan keeps its result as flat arrays (time, level, id) plus the histograms, so the second
 * timeline pass is plain arithmetic over longs instead of a second visit to every [LogLine].
 *
 * ## Incremental scans
 *
 * The cache key is (epoch, first scanned index, filter) - *not* the buffer's last id or size.
 * While the device keeps logging, the last id changes several times per second, so the old key
 * missed on every single call and re-scanned the whole window (200k lines, several HashMaps and
 * boxing per line) for an answer that was 99.9% identical to the previous one.
 *
 * A cached scan is now a *prefix*: it remembers up to which buffer index it has looked. A new
 * call with the same filter continues from there and merges the new tail into the histograms
 * (levelCounts / tags / packages / errors / times / ids). It is only extended when the buffer
 * still starts with the same line and the line at the prefix boundary is still the one that was
 * scanned - a cleared, restarted or head-trimmed buffer invalidates the prefix and is scanned
 * from scratch. A changed filter is a different key and therefore a different prefix.
 */
internal class LogSnapshotScan private constructor(
    /** Lines in the buffer. */
    val buffered: Int,
    /** First position that was scanned (after `since_id` / the time filter). */
    val start: Int,
    /** Positions visited (before the line predicate). */
    val scanned: Int,
    /** Positions that matched the predicate. */
    val matched: Int,
    val newestId: Long?,
    val oldestId: Long?,
    val levelCounts: IntArray,
    val tags: Map<String, Int>,
    val packages: Map<String, Int>,
    val errorLines: List<LogLine>,
    /** Timestamp of each matched line, in buffer order (valid up to [matched]). */
    val times: LongArray,
    /** Level ordinal of each matched line (valid up to [matched]). */
    val levels: ByteArray,
    /** Id of each matched line (valid up to [matched]). */
    val ids: LongArray,
    /**
     * How many leading entries of [ids] `search_and_stats` may show (`of`'s `sampleLimit`).
     * Carrying the limit instead of a copied LongArray saved one allocation + copy per call.
     */
    val sampleLimit: Int,
    /**
     * True when the scan stopped early (its deadline, the maximum number of lines or the
     * maximum number of matched rows). The numbers above then describe only what was scanned.
     */
    val truncated: Boolean,
) {

    private class Key(
        val epoch: Long,
        val start: Int,
        val level: LogLevel?,
        val minLevel: LogLevel?,
        val tag: String?,
        val contains: String?,
        val regexSource: String?,
        val floorTime: Long?,
        val fromTime: Long?,
        val toTime: Long?,
        // Source filters: without them in the key a cached prefix scanned for
        // `package=a.b` would answer a call that asked for `package=c.d`
        val packageName: String?,
        val pid: String?,
        val tid: String?,
        val uid: String?,
    ) {
        // Value comparison: an identity check on the snapshot made the key miss on every single
        // tick while the app was logging (the buffer produces a new list per update)
        override fun equals(other: Any?): Boolean {
            if (other !is Key) return false

            return epoch == other.epoch &&
                start == other.start &&
                floorTime == other.floorTime &&
                level == other.level &&
                minLevel == other.minLevel &&
                tag == other.tag &&
                contains == other.contains &&
                regexSource == other.regexSource &&
                fromTime == other.fromTime &&
                toTime == other.toTime &&
                packageName == other.packageName &&
                pid == other.pid &&
                tid == other.tid &&
                uid == other.uid
        }

        override fun hashCode(): Int {
            var result = epoch.hashCode()
            result = 31 * result + start
            result = 31 * result + (floorTime?.hashCode() ?: 0)
            result = 31 * result + (level?.hashCode() ?: 0)
            result = 31 * result + (minLevel?.hashCode() ?: 0)
            result = 31 * result + (tag?.hashCode() ?: 0)
            result = 31 * result + (contains?.hashCode() ?: 0)
            result = 31 * result + (regexSource?.hashCode() ?: 0)
            result = 31 * result + (fromTime?.hashCode() ?: 0)
            result = 31 * result + (toTime?.hashCode() ?: 0)
            result = 31 * result + (packageName?.hashCode() ?: 0)
            result = 31 * result + (pid?.hashCode() ?: 0)
            result = 31 * result + (tid?.hashCode() ?: 0)
            result = 31 * result + (uid?.hashCode() ?: 0)
            return result
        }
    }

    /**
     * The running aggregates of one (filter, start) pair, together with how far it got.
     *
     * The maps are concurrent because readers (`log_stats`, `log_timeline`) iterate them while a
     * later call may extend the same prefix.
     */
    private class Prefix(
        /** One past the last buffer index that was visited. */
        @Volatile var upTo: Int,
        /** Id of the line at `upTo - 1`, or -1 while nothing was scanned. */
        @Volatile var lastScannedId: Long,
        /** Timestamp of the line at `upTo - 1` (a cleared buffer keeps its ids, not its times). */
        @Volatile var lastScannedTime: Long,
        /** Id of the first buffered line when this prefix was created. */
        val firstId: Long,
        /** Timestamp of the first buffered line when this prefix was created. */
        val firstTime: Long,
        /** Aggregates to maintain while scanning (see [ScanDetail]). */
        val detail: ScanDetail,
    ) {
        @Volatile var scanned: Int = 0
        @Volatile var matched: Int = 0
        @Volatile var truncated: Boolean = false

        val levelCounts = IntArray(LogLevel.entries.size)
        val tags = ConcurrentHashMap<String, Int>()
        val packages = ConcurrentHashMap<String, Int>()
        val errors = ArrayDeque<LogLine>(MAX_ERROR_LINES)

        @Volatile var times = LongArray(INITIAL_CAPACITY)
        @Volatile var levels = ByteArray(INITIAL_CAPACITY)
        @Volatile var ids = LongArray(INITIAL_CAPACITY)

        /** Last frozen copies of the aggregates (see [Frozen]); only touched under the mutex. */
        var frozen: Frozen? = null
    }

    private class Entry(val key: Key) {
        /** Serialises the scans of this key only: another filter never waits for this one. */
        val mutex = Mutex()

        var prefix: Prefix? = null
    }

    /**
     * Copies of a prefix's aggregates for one (scanned, matched, truncated) state.
     *
     * The copies used to be rebuilt on every call - a HashMap of every distinct tag and package
     * of a 60k line window, plus the error list - even when the scan had not changed since the
     * previous call (log_stats then log_timeline then log_stats again on an idle buffer).
     */
    private class Frozen(
        val scanned: Int,
        val matched: Int,
        val truncated: Boolean,
        val levelCounts: IntArray,
        val tags: Map<String, Int>,
        val packages: Map<String, Int>,
        val errorLines: List<LogLine>,
        val times: LongArray,
        val levels: ByteArray,
        val ids: LongArray,
    ) {
        fun matches(prefix: Prefix): Boolean =
            scanned == prefix.scanned && matched == prefix.matched && truncated == prefix.truncated
    }

    companion object {
        /** Lines between two deadline/cancellation checks (a mask: 2048). */
        const val SCAN_CHECK_MASK = 2047

        /** A scan that takes longer than this stops and returns a truncated result. */
        const val MAX_SCAN_NANOS = 20_000_000_000L

        /**
         * Hard cap on lines visited by one scan.
         *
         * Well above the rolling buffer (~60k lines), so a normal call is never truncated; it is
         * the last resort for a buffer that somehow grows much larger. `read_logs` caps its
         * per-wait slice at `MAX_SCAN_PER_WAIT` (20k) because it only needs a page.
         */
        const val MAX_SCAN_LINES = 100_000

        /**
         * Lines per native batch regex scan in `extend`.
         *
         * Matches the check interval: a single JNI call never processes more lines than the
         * budget between two deadline/cancellation checks, so one huge batch cannot delay a
         * cancelled call by more than [SCAN_CHECK_MASK] lines.
         */
        private const val BATCH_SCAN_CHUNK_LINES = 2048

        /** Hard cap on the flat arrays (time/level/id): 131 072 rows, ~1.2 MB of longs. */
        private const val MAX_MATCHED_ARRAY = 131_072

        /** How many of the most recent error/fatal lines a scan keeps (the largest `errors`). */
        private const val MAX_ERROR_LINES = 100

        private const val INITIAL_CAPACITY = 1024


        private val lock = Any()

        /**
         * A handful of recent scans, not one: `log_stats` (no floorTime) and `log_timeline`
         * (floorTime = now - span) alternate in every agent session, so a single slot missed
         * 100% of the time and both rescanned the whole window on every call.
         */
        private const val CACHE_SIZE = 4

        private val entries = object : LinkedHashMap<Key, Entry>(CACHE_SIZE, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, Entry>?): Boolean =
                size > CACHE_SIZE
        }

        /**
         * Bumped when the buffer looks like it was cleared (ids restarted from a lower value).
         * Without it a cleared-and-refilled buffer whose ids happened to end up the same could
         * hit a scan of the previous buffer.
         */
        private var epoch = 0L
        private var lastFirstId = -1L

        /**
         * Drops the cached scans (and the arrays / regex spec they referenced).
         *
         * Called when the MCP server stops: the cache used to be process-static and kept the
         * last SafeRegex, its LinearRegex ThreadLocal arrays and up to MBs of scan arrays alive.
         */
        fun clearCache() {
            synchronized(lock) {
                entries.clear()
                lastFirstId = -1L
            }
        }

        /**
         * Returns the summary of [lines] from [start] on, reusing the previous scan of the same
         * filter and only visiting the lines that were added since.
         *
         * Suspending on purpose: it checks the caller's cancellation (a converted regex over
         * 60 000 lines used to burn a Default thread long after the call was cancelled) and it is
         * serialised per key with a [Mutex]. The old implementation ran the scan on a
         * `FutureTask` and blocked a thread in `get(5s)`, then *repeated the whole build* when the
         * wait expired.
         *
         * @param sampleLimit how many matching line ids to collect (0 = none). Not part of the
         * cache key: the ids are already in [ids], so a prefix scanned for `log_stats` (which
         * wants none) answers a later `search_and_stats` that wants some, instead of the two
         * tools keeping two prefixes over the same window and scanning it twice.
         */
        suspend fun of(
            lines: List<LogLine>,
            start: Int,
            spec: LogQuerySpec,
            floorTime: Long? = null,
            sampleLimit: Int = 0,
            detail: ScanDetail = ScanDetail.FULL,
        ): LogSnapshotScan {
            val firstId = if (lines.isEmpty()) -1L else lines.first().id
            val epochSnapshot = synchronized(lock) {
                if (firstId >= 0) {
                    if (lastFirstId >= 0 && firstId < lastFirstId) epoch++
                    lastFirstId = firstId
                }

                epoch
            }

            // `floorTime` is the spec's own from_time when the caller passes it (log_timeline
            // does): keeping both made the cache key differ from log_stats' key for the same
            // window, and binary-searched the same bound twice
            val floor = floorTime?.takeIf { it != spec.fromTime }

            // `dateAndTime` is ordered in the buffer, so a time filter is a lower bound: binary
            // search it instead of rejecting older lines one by one
            var from = start.coerceIn(0, lines.size)
            floor?.let { from = maxOf(from, lines.firstIndexAtOrAfter(it)) }
            spec.fromTime?.let { from = maxOf(from, lines.firstIndexAtOrAfter(it)) }

            // Only plain fields in the key: holding LogQuerySpec pinned its SafeRegex/NFA
            val key = Key(
                epoch = epochSnapshot,
                start = from,
                level = spec.level,
                minLevel = spec.minLevel,
                tag = spec.tag,
                contains = spec.contains,
                regexSource = spec.regex?.source,
                floorTime = floor,
                fromTime = spec.fromTime,
                toTime = spec.toTime,
                packageName = spec.packageName,
                pid = spec.pid,
                tid = spec.tid,
                uid = spec.uid,
            )

            val entry = synchronized(lock) { entries.getOrPut(key) { Entry(key) } }

            return entry.mutex.withLock {
                val cached = entry.prefix

                // `detail` is a property of the prefix, not part of the key: a FULL prefix
                // answers a TIME_ONLY request too (it has the same times, plus histograms that
                // are simply unused). Only a TIME_ONLY prefix cannot answer a FULL request -
                // that is the one case that has to start over.
                if (cached != null &&
                    (cached.detail == detail || cached.detail == ScanDetail.FULL) &&
                    canExtend(cached, lines)
                ) {
                    if (extend(cached, lines, spec, floor)) {
                        return@withLock cached.snapshot(lines.size, from, sampleLimit)
                    }

                    // The prefix stopped early: what it holds is *not* the whole window, so it
                    // must not be extended again (the next call would silently skip the rest)
                    entry.prefix = null

                    return@withLock cached.snapshot(lines.size, from, sampleLimit)
                }

                val fresh = Prefix(
                    upTo = from,
                    lastScannedId = if (from in 1..lines.size) lines[from - 1].id else -1L,
                    lastScannedTime = if (from in 1..lines.size) lines[from - 1].dateAndTime else -1L,
                    firstId = firstId,
                    firstTime = if (lines.isEmpty()) -1L else lines.first().dateAndTime,
                    detail = detail,
                )

                val complete = extend(fresh, lines, spec, floor)

                entry.prefix = if (complete) fresh else null

                fresh.snapshot(lines.size, from, sampleLimit)
            }
        }

        /**
         * Whether [prefix] still describes a prefix of [lines].
         *
         * The buffer is append-only while its head does not move: same first id, no truncation
         * below the prefix, and the line at the prefix boundary is still the one that was
         * scanned. Anything else (cleared, restarted, head trimmed) means a full scan.
         */
        private fun canExtend(prefix: Prefix, lines: List<LogLine>): Boolean {
            if (lines.size < prefix.upTo) return false
            if (lines.isEmpty()) return prefix.upTo == 0

            // The timestamps matter: a cleared-and-refilled buffer restarts its ids at 0, so a
            // prefix from before the clear would otherwise look like a prefix of the new buffer
            // and its histograms would be merged into the new window's numbers
            val first = lines.first()

            if (first.id != prefix.firstId || first.dateAndTime != prefix.firstTime) return false
            if (prefix.upTo == 0) return true

            val boundary = lines[prefix.upTo - 1]

            return boundary.id == prefix.lastScannedId && boundary.dateAndTime == prefix.lastScannedTime
        }

        /**
         * Visits `lines[prefix.upTo until upperExclusive]` (where `upperExclusive` is the binary-searched
         * `to_ms` bound) and merges the matches into [prefix]. Lines after `to_ms` are never visited.
         *
         * @return false when the scan stopped early (the prefix is then incomplete)
         */
        private suspend fun extend(
            prefix: Prefix,
            lines: List<LogLine>,
            spec: LogQuerySpec,
            floorTime: Long?,
        ): Boolean {
            val startedAtNs = System.nanoTime()

            var position = prefix.upTo.coerceAtLeast(0)
            val upperExclusive = minOf(lines.size, spec.upperBound(lines))

            // Native batch scan for a linear regex, one bounded chunk at a time so the
            // cancellation/deadline checks below still bound the work: the candidates of a
            // chunk are selected in one JNI call and only those get the remaining predicates.
            // Null (fast JDK pattern, missing library, a line with '\n') keeps spec.matches.
            var chunkEnd = position
            var chunkCandidates: IntArray? = null
            var chunkRest: LogQuerySpec? = null
            var chunkCursor = 0
            var visited = 0

            while (position < upperExclusive) {
                // Cancellation and deadline, counted in lines THIS scan visited: the old check
                // keyed on the absolute buffer index (`(position and 2047) == 0`), so a scan
                // resumed from a non-aligned prefix - or one shorter than the gap to the next
                // multiple - processed its whole range (including a full native batch) without
                // a single check.
                if ((visited and SCAN_CHECK_MASK) == 0) {
                    currentCoroutineContext().ensureActive()

                    // MAX_SCAN_LINES bounds lines visited by THIS scan, not the prefix's
                    // lifetime total. Counting the cumulative total marked an already-complete
                    // cached window truncated after ~100k appended lines, forcing a full rescan.
                    if (System.nanoTime() - startedAtNs > MAX_SCAN_NANOS || visited >= MAX_SCAN_LINES) {
                        prefix.truncated = true

                        return false
                    }
                }

                visited++

                if ((spec.regex != null || spec.contains != null) && position >= chunkEnd) {
                    val end = minOf(upperExclusive, position + BATCH_SCAN_CHUNK_LINES)
                    val found = spec.batchMatchIndices(lines, position, end)

                    if (found != null) {
                        chunkEnd = end
                        chunkCandidates = found
                        chunkRest = spec.withoutBatched()
                        chunkCursor = 0
                    } else {
                        // Only this chunk falls back to the per-line path: disabling batching
                        // for the rest of the scan made one embedded-newline stacktrace or one
                        // oversized chunk turn the whole window into per-line JNI calls
                        chunkEnd = end
                        chunkCandidates = null
                        chunkRest = null
                    }
                }

                val line = lines[position]

                position++
                prefix.upTo = position
                prefix.lastScannedId = line.id
                prefix.lastScannedTime = line.dateAndTime

                if (floorTime != null && line.dateAndTime < floorTime) continue

                prefix.scanned++

                val matchedLine = if (chunkCandidates != null) {
                    val candidates = chunkCandidates
                    val scannedAt = position - 1

                    while (chunkCursor < candidates.size && candidates[chunkCursor] < scannedAt) {
                        chunkCursor++
                    }

                    if (chunkCursor < candidates.size && candidates[chunkCursor] == scannedAt) {
                        chunkRest!!.matches(line)
                    } else {
                        false
                    }
                } else {
                    spec.matches(line)
                }

                if (!matchedLine) continue

                val index = prefix.matched

                if (index >= MAX_MATCHED_ARRAY) {
                    prefix.truncated = true

                    return false
                }

                if (index == prefix.times.size) grow(prefix)

                prefix.times[index] = line.dateAndTime
                prefix.levels[index] = line.level.ordinal.toByte()
                prefix.ids[index] = line.id
                prefix.matched = index + 1

                prefix.levelCounts[line.level.ordinal]++

                // The timeline never reads the histograms or the error sample: skip the two
                // map merges (plus Integer boxing) per matched line it would throw away
                if (prefix.detail == ScanDetail.FULL) {
                    if (line.tag.isNotEmpty()) prefix.tags.merge(line.tag, 1) { a, b -> a + b }

                    val packageName = line.packageName
                    if (!packageName.isNullOrEmpty()) prefix.packages.merge(packageName, 1) { a, b -> a + b }

                    if (line.level.isProblem()) {
                        prefix.errors.addLast(line)

                        if (prefix.errors.size > MAX_ERROR_LINES) prefix.errors.removeFirst()
                    }
                }
            }

            return true
        }

        private fun grow(prefix: Prefix) {
            val size = minOf(maxOf(prefix.times.size * 2, 16), MAX_MATCHED_ARRAY)

            prefix.times = prefix.times.copyOf(size)
            prefix.levels = prefix.levels.copyOf(size)
            prefix.ids = prefix.ids.copyOf(size)
        }

        private fun Prefix.snapshot(buffered: Int, start: Int, sampleLimit: Int): LogSnapshotScan {
            // Copied once per (scanned, matched, truncated) state: the prefix keeps being
            // extended (it is shared between calls) while the caller builds its response, so a
            // live histogram let top_tags count lines the frozen `total` never saw - but
            // rebuilding the copies on every call copied a map of tens of thousands of tags for
            // an answer that had not changed. Reused while the prefix is unchanged; never
            // mutated by the callers (all of them only read).
            val frozen = frozen?.takeIf { it.matches(this) } ?: Frozen(
                scanned = scanned,
                matched = matched,
                truncated = truncated,
                levelCounts = levelCounts.copyOf(),
                tags = HashMap(tags),
                packages = HashMap(packages),
                errorLines = errors.toList(),
                times = times,
                levels = levels,
                ids = ids,
            ).also { this.frozen = it }

            return LogSnapshotScan(
                buffered = buffered,
                start = start,
                scanned = frozen.scanned,
                matched = frozen.matched,
                newestId = if (frozen.matched == 0) null else frozen.ids[frozen.matched - 1],
                oldestId = if (frozen.matched == 0) null else frozen.ids[0],
                levelCounts = frozen.levelCounts,
                tags = frozen.tags,
                packages = frozen.packages,
                errorLines = frozen.errorLines,
                times = frozen.times,
                levels = frozen.levels,
                ids = frozen.ids,
                // The sample is a prefix of `ids`: the caller reads ids[0 until min(sampleLimit,
                // matched)] instead of a second array being allocated and filled per call
                sampleLimit = sampleLimit.coerceAtLeast(0),
                truncated = frozen.truncated,
            )
        }
    }
}

/**
 * Which aggregates a scan computes.
 *
 * `log_timeline` only reads `times` / `levels` / `ids`; it used to pay two
 * `ConcurrentHashMap.merge` calls plus Integer boxing per matched line (up to 131k matches)
 * for the tag/package histograms and error sample it never looks at.
 */
internal enum class ScanDetail {
    FULL,
    TIME_ONLY,
}

/** Levels that deserve to be surfaced by default: errors and fatals. */
internal fun LogLevel.isProblem(): Boolean = this == LogLevel.ERROR || this == LogLevel.FATAL

/**
 * O(K log N) top-N selection over a histogram, shared by `log_stats` and `search_and_stats`.
 *
 * `search_and_stats` sorted every distinct tag it had seen (`sortedByDescending` over the whole
 * map, twice per call); on a busy device that is tens of thousands of entries ordered to keep
 * five.
 */
internal fun topEntries(map: Map<String, Int>, n: Int): List<Map.Entry<String, Int>> {
    if (n <= 0 || map.isEmpty()) return emptyList()
    if (map.size <= n) return map.entries.sortedByDescending { it.value }

    val heap = java.util.PriorityQueue<Map.Entry<String, Int>>(n + 1, compareBy { it.value })

    for (entry in map.entries) {
        if (heap.size < n) {
            heap.add(entry)
        } else if (entry.value > heap.peek()!!.value) {
            heap.poll()
            heap.add(entry)
        }
    }

    return heap.toList().sortedByDescending { it.value }
}

/** The per-level histogram as `letter -> count`, only for the levels that were seen. */
internal fun buildLevelCounts(counts: IntArray): Map<String, Int> {
    val levels = LinkedHashMap<String, Int>(LogLevel.entries.size)

    for (level in LogLevel.entries) {
        val count = counts[level.ordinal]
        if (count > 0) levels[level.letter] = count
    }

    return levels
}
