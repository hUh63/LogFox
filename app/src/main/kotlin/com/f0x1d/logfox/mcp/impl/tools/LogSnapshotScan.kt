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
        val firstId: Long,
        val lastId: Long,
        val size: Int,
        val start: Int,
        val level: LogLevel?,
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

            return firstId == other.firstId &&
                lastId == other.lastId &&
                size == other.size &&
                start == other.start &&
                floorTime == other.floorTime &&
                level == other.level &&
                tag == other.tag &&
                contains == other.contains &&
                regexSource == other.regexSource &&
                fromTime == other.fromTime &&
                toTime == other.toTime
        }

        override fun hashCode(): Int {
            var result = firstId.hashCode()
            result = 31 * result + lastId.hashCode()
            result = 31 * result + size
            result = 31 * result + start
            result = 31 * result + (floorTime?.hashCode() ?: 0)
            result = 31 * result + (level?.hashCode() ?: 0)
            result = 31 * result + (tag?.hashCode() ?: 0)
            result = 31 * result + (contains?.hashCode() ?: 0)
            result = 31 * result + (regexSource?.hashCode() ?: 0)
            result = 31 * result + (fromTime?.hashCode() ?: 0)
            result = 31 * result + (toTime?.hashCode() ?: 0)
            return result
        }
    }

    companion object {
        /** How many of the most recent error/fatal lines a scan keeps (the largest `errors`). */
        private const val MAX_ERROR_LINES = 100

        private val lock = Any()

        private var cachedKey: Key? = null
        private var cachedScan: LogSnapshotScan? = null

        // Same-key requests share one build: the second caller waits on the first instead of
        // serialising behind the global lock or starting a duplicate scan
        private val inFlight = HashMap<Key, java.util.concurrent.FutureTask<LogSnapshotScan>>()

        /**
         * Drops the cached scan (and the arrays / regex spec it referenced).
         *
         * Called when the MCP server stops: the cache used to be process-static and kept the
         * last SafeRegex, its LinearRegex ThreadLocal arrays and up to MBs of scan arrays alive.
         */
        fun clearCache() {
            synchronized(lock) {
                cachedKey = null
                cachedScan = null
                inFlight.clear()
            }
        }

        fun of(
            lines: List<LogLine>,
            start: Int,
            spec: LogQuerySpec,
            floorTime: Long? = null,
        ): LogSnapshotScan {
            // Only plain fields in the key: holding LogQuerySpec pinned its SafeRegex/NFA
            val key = Key(
                firstId = if (lines.isEmpty()) -1L else lines.first().id,
                lastId = if (lines.isEmpty()) -1L else lines.last().id,
                size = lines.size,
                start = start,
                level = spec.level,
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
                cachedScan?.let { if (cachedKey == key) return it }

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
                pending.get()
            } catch (e: java.util.concurrent.ExecutionException) {
                synchronized(lock) { inFlight.remove(key, pending) }
                throw e.cause ?: e
            } catch (e: InterruptedException) {
                synchronized(lock) { inFlight.remove(key, pending) }
                Thread.currentThread().interrupt()
                throw IllegalStateException("snapshot scan interrupted", e)
            }

            synchronized(lock) {
                cachedKey = key
                cachedScan = scan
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

            for (position in start until lines.size) {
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
