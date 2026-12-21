package com.f0x1d.logfox.mcp.impl.tools

import com.f0x1d.logfox.feature.logging.api.model.LogLevel
import com.f0x1d.logfox.feature.logging.api.model.LogLine
import com.f0x1d.logfox.mcp.impl.LogQuerySpec
import java.util.ArrayDeque

/**
 * One pass over the buffer, shared by every tool that summarises it.
 *
 * `log_stats` and `log_timeline` each walked the whole window themselves, and `log_timeline`
 * walked it twice (once for the time range, once to fill the buckets) - three line scans with
 * three predicate evaluations each for what a client typically asks back to back.
 *
 * The scan keeps its result as flat arrays (time, level, id) plus the histograms, so the second
 * timeline pass is plain arithmetic over longs instead of a second visit to every [LogLine].
 * Only the most recent scan is kept: the buffer snapshot changes several times a second, so a
 * larger cache would only hold stale windows.
 */
internal class LogSnapshotScan private constructor(
    /** Lines in the buffer. */
    val buffered: Int,
    /** First position that was scanned (after `since_id`). */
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
    /** Timestamp of each matched line, in buffer order. */
    val times: LongArray,
    /** Level ordinal of each matched line. */
    val levels: ByteArray,
    /** Id of each matched line. */
    val ids: LongArray,
) {

    private class Key(
        val epoch: Long,
        val firstId: Long,
        val lastId: Long,
        val size: Int,
        val start: Int,
        val level: LogLevel?,
        val minLevel: LogLevel?,
        val tag: String?,
        val contains: String?,
        val regexSource: String?,
        val floorTime: Long?,
        val fromTime: Long?,
        val toTime: Long?,
    ) {
        // Value comparison: an identity check on the snapshot made the key miss on every
        // single tick while the app was logging (the buffer produces a new list per update),
        // so stats/timeline rescanned the whole window on each call
        override fun equals(other: Any?): Boolean {
            if (other !is Key) return false

            return epoch == other.epoch &&
                firstId == other.firstId &&
                lastId == other.lastId &&
                size == other.size &&
                start == other.start &&
                floorTime == other.floorTime &&
                level == other.level &&
                minLevel == other.minLevel &&
                tag == other.tag &&
                contains == other.contains &&
                regexSource == other.regexSource &&
                fromTime == other.fromTime &&
                toTime == other.toTime
        }

        override fun hashCode(): Int {
            var result = epoch.hashCode()
            result = 31 * result + firstId.hashCode()
            result = 31 * result + lastId.hashCode()
            result = 31 * result + size
            result = 31 * result + start
            result = 31 * result + (floorTime?.hashCode() ?: 0)
            result = 31 * result + (level?.hashCode() ?: 0)
            result = 31 * result + (minLevel?.hashCode() ?: 0)
            result = 31 * result + (tag?.hashCode() ?: 0)
            result = 31 * result + (contains?.hashCode() ?: 0)
            result = 31 * result + (regexSource?.hashCode() ?: 0)
            result = 31 * result + (fromTime?.hashCode() ?: 0)
            result = 31 * result + (toTime?.hashCode() ?: 0)
            return result
        }
    }

    companion object {
        /** Lines between two deadline checks (a mask: 2048). */
        const val SCAN_CHECK_MASK = 2047

        /** A scan that takes longer than this is aborted - it holds a request permit. */
        const val MAX_SCAN_NANOS = 20_000_000_000L

        /** How many of the most recent error/fatal lines a scan keeps (the largest `errors`). */
        private const val MAX_ERROR_LINES = 100

        private val lock = Any()

        /**
         * A handful of recent scans, not one: `log_stats` (no floorTime) and `log_timeline`
         * (floorTime = now - span) alternate in every agent session, so a single slot missed
         * 100% of the time and both rescanned the whole window on every call.
         */
        private const val CACHE_SIZE = 4

        private val cache = object : LinkedHashMap<Key, LogSnapshotScan>(CACHE_SIZE, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, LogSnapshotScan>?): Boolean =
                size > CACHE_SIZE
        }

        // Same-key requests share one build: the second caller waits on the first instead of
        // serialising behind the global lock or starting a duplicate scan
        private val inFlight = HashMap<Key, java.util.concurrent.FutureTask<LogSnapshotScan>>()

        /**
         * Bumped when the buffer looks like it was cleared (ids restarted from a lower value).
         * Without it a cleared-and-refilled buffer whose ids happened to end up the same could
         * hit a scan of the previous buffer.
         */
        private var epoch = 0L
        private var lastFirstId = -1L

        /** Waiter bound: a slow build must not pin a Default thread forever. */
        private const val SCAN_WAIT_MS = 5_000L

        /**
         * Drops the cached scans (and the arrays / regex spec they referenced).
         *
         * Called when the MCP server stops: the cache used to be process-static and kept the
         * last SafeRegex, its LinearRegex ThreadLocal arrays and up to MBs of scan arrays alive.
         */
        fun clearCache() {
            synchronized(lock) {
                cache.clear()
                inFlight.clear()
                lastFirstId = -1L
            }
        }

        fun of(
            lines: List<LogLine>,
            start: Int,
            spec: LogQuerySpec,
            floorTime: Long? = null,
        ): LogSnapshotScan {
            val firstId = if (lines.isEmpty()) -1L else lines.first().id
            var epochSnapshot = 0L

            synchronized(lock) {
                if (firstId >= 0) {
                    if (lastFirstId >= 0 && firstId < lastFirstId) epoch++
                    lastFirstId = firstId
                }

                epochSnapshot = epoch
            }

            // Only plain fields in the key: holding LogQuerySpec pinned its SafeRegex/NFA
            val key = Key(
                epoch = epochSnapshot,
                firstId = firstId,
                lastId = if (lines.isEmpty()) -1L else lines.last().id,
                size = lines.size,
                start = start,
                level = spec.level,
                minLevel = spec.minLevel,
                tag = spec.tag,
                contains = spec.contains,
                regexSource = spec.regex?.source,
                floorTime = floorTime,
                fromTime = spec.fromTime,
                toTime = spec.toTime,
            )

            var task: java.util.concurrent.FutureTask<LogSnapshotScan>? = null
            var owner = false

            // The lock only guards the cache lookup: the scan itself used to run inside it,
            // serialising every stats/timeline call behind one global lock
            synchronized(lock) {
                cache[key]?.let { return it }

                val existing = inFlight[key]

                if (existing != null) {
                    task = existing
                } else {
                    val created = java.util.concurrent.FutureTask<LogSnapshotScan>(
                        java.util.concurrent.Callable { build(lines, start, spec, floorTime) },
                    )
                    inFlight[key] = created
                    task = created
                    owner = true
                }
            }

            val pending = task!!

            if (owner) pending.run()

            val scan = try {
                pending.get(SCAN_WAIT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
            } catch (e: java.util.concurrent.TimeoutException) {
                // The owner is taking too long: do the work here instead of blocking forever
                synchronized(lock) { inFlight.remove(key, pending) }
                return build(lines, start, spec, floorTime)
            } catch (e: java.util.concurrent.ExecutionException) {
                synchronized(lock) { inFlight.remove(key, pending) }
                throw e.cause ?: e
            } catch (e: InterruptedException) {
                synchronized(lock) { inFlight.remove(key, pending) }
                Thread.currentThread().interrupt()
                throw IllegalStateException("snapshot scan interrupted", e)
            }

            synchronized(lock) {
                // The owner also runs this; a waiter that raced the same result just re-puts it
                cache[key] = scan
                inFlight.remove(key, pending)
            }

            return scan
        }

        private fun build(
            lines: List<LogLine>,
            start: Int,
            spec: LogQuerySpec,
            floorTime: Long?,
        ): LogSnapshotScan {
            val levelCounts = IntArray(LogLevel.entries.size)
            val tags = HashMap<String, Int>()
            val packages = HashMap<String, Int>()
            val errors = ArrayDeque<LogLine>(MAX_ERROR_LINES)

            val room = (lines.size - start).coerceAtLeast(0)
            var times = LongArray(minOf(room, INITIAL_CAPACITY))
            var levels = ByteArray(minOf(room, INITIAL_CAPACITY))
            var ids = LongArray(minOf(room, INITIAL_CAPACITY))

            var scanned = 0
            var matched = 0

            val startedAtNs = System.nanoTime()

            for (position in start until lines.size) {
                // Last-resort bound. This scan runs on a plain FutureTask, so it cannot look at
                // the caller's coroutine: without a deadline of its own a pathological regex over
                // a 60 000 line buffer kept a thread busy long after the call was cancelled
                if ((position and SCAN_CHECK_MASK) == 0 &&
                    System.nanoTime() - startedAtNs > MAX_SCAN_NANOS
                ) {
                    throw IllegalStateException(
                        "the log scan took longer than ${MAX_SCAN_NANOS / 1_000_000_000} s",
                    )
                }

                val line = lines[position]

                if (floorTime != null && line.dateAndTime < floorTime) continue

                scanned++

                if (!spec.matches(line)) continue

                if (matched == times.size) {
                    val size = maxOf(times.size * 2, 16)

                    times = times.copyOf(size)
                    levels = levels.copyOf(size)
                    ids = ids.copyOf(size)
                }

                times[matched] = line.dateAndTime
                levels[matched] = line.level.ordinal.toByte()
                ids[matched] = line.id
                matched++

                levelCounts[line.level.ordinal]++

                if (line.tag.isNotEmpty()) tags.merge(line.tag, 1, Int::plus)

                val packageName = line.packageName
                if (!packageName.isNullOrEmpty()) packages.merge(packageName, 1, Int::plus)

                if (line.level.isProblem()) {
                    errors.addLast(line)

                    if (errors.size > MAX_ERROR_LINES) errors.removeFirst()
                }
            }

            return LogSnapshotScan(
                buffered = lines.size,
                start = start,
                scanned = scanned,
                matched = matched,
                newestId = if (matched == 0) null else ids[matched - 1],
                oldestId = if (matched == 0) null else ids[0],
                levelCounts = levelCounts,
                tags = tags,
                packages = packages,
                errorLines = errors.toList(),
                times = if (times.size == matched) times else times.copyOf(matched),
                levels = if (levels.size == matched) levels else levels.copyOf(matched),
                ids = if (ids.size == matched) ids else ids.copyOf(matched),
            )
        }

        private const val INITIAL_CAPACITY = 1024
    }
}

/** Levels that deserve to be surfaced by default: errors and fatals. */
internal fun LogLevel.isProblem(): Boolean = this == LogLevel.ERROR || this == LogLevel.FATAL
