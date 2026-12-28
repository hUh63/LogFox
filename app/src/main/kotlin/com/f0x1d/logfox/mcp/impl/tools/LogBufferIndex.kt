package com.f0x1d.logfox.mcp.impl.tools

import com.f0x1d.logfox.feature.logging.api.model.LogLine
import com.f0x1d.logfox.feature.logging.api.model.LogsSnapshot

/**
 * Log line ids increase strictly in the buffer, so a lookup is a binary search.
 *
 * Reading a single line by id used `indexOfFirst`, which walked the whole buffer for
 * every call - and models call it right after `search_logs`.
 */
internal fun List<LogLine>.indexOfLogId(id: Long): Int {
    var low = 0
    var high = size

    while (low < high) {
        val middle = (low + high) ushr 1

        if (this[middle].id < id) low = middle + 1 else high = middle
    }

    return if (low < size && this[low].id == id) low else -1
}

/**
 * Index of the first line whose id is `>= [id]` (or `size` when every line is older).
 * Used by `read_logs(before_id=...)` to page backwards through the buffer in O(log n).
 */
internal fun List<LogLine>.firstIndexAtLeastId(id: Long): Int {
    var low = 0
    var high = size

    while (low < high) {
        val middle = (low + high) ushr 1

        if (this[middle].id < id) low = middle + 1 else high = middle
    }

    return low
}

/**
 * Index of the first line with `id > [sinceId]`, assuming strictly increasing ids.
 *
 * Returns `size` when nothing is newer - the same O(log n) lookup `read_logs` uses for
 * `since_id`, shared so a long-poll read does not copy the buffer to filter it.
 */
internal fun List<LogLine>.firstIndexAfter(sinceId: Long): Int {
    var low = 0
    var high = size

    while (low < high) {
        val middle = (low + high) ushr 1

        if (this[middle].id <= sinceId) low = middle + 1 else high = middle
    }

    return low
}

/**
 * Index of the first line whose timestamp is `>= [timeMs]`, assuming non-decreasing timestamps.
 *
 * `from_ms` / `span_ms` used to be a per-line predicate: a whole-buffer scan rejected the older
 * lines one by one even though the buffer is in time order, so the filter cost nothing less than
 * no filter at all. Returns `size` when every line is older.
 */
internal fun List<LogLine>.firstIndexAtOrAfter(timeMs: Long): Int {
    var low = 0
    var high = size

    while (low < high) {
        val middle = (low + high) ushr 1

        if (this[middle].dateAndTime < timeMs) low = middle + 1 else high = middle
    }

    return low
}

/**
 * Index of the first line whose timestamp is `> [timeMs]` (the exclusive twin of
 * [firstIndexAtOrAfter]), assuming non-decreasing timestamps.
 *
 * `to_ms` used to be a per-line predicate only, so a "what happened between T1 and T2" read
 * still walked every newer line in the buffer to reject it one at a time. Returns `size` when
 * every line is at or before [timeMs].
 */
internal fun List<LogLine>.firstIndexAfterTime(timeMs: Long): Int {
    var low = 0
    var high = size

    while (low < high) {
        val middle = (low + high) ushr 1

        if (this[middle].dateAndTime <= timeMs) low = middle + 1 else high = middle
    }

    return low
}

/** The `sessionGeneration` of a buffer snapshot (`LogsSnapshot`), or null for plain lists. */
internal fun List<LogLine>.sessionGenerationOrNull(): Long? = (this as? LogsSnapshot)?.sessionGeneration

/**
 * Identity of one anchor row: ids alone repeat after a clear/restart, `(id, timestamp, content)`
 * does not (and [sessionGeneration] catches a clear even before ids collide).
 */
internal class LogCursorAnchor(
    val id: Long,
    val dateAndTime: Long,
    val contentHash: Int,
    val sessionGeneration: Long?,
)

internal fun LogLine.toCursorAnchor(sessionGeneration: Long? = null): LogCursorAnchor = LogCursorAnchor(
    id = id,
    dateAndTime = dateAndTime,
    contentHash = content.hashCode(),
    sessionGeneration = sessionGeneration,
)

private const val MAX_CURSOR_STAMPS = 512

private val cursorStampLock = Any()

/**
 * Bounded LRU of recently returned / observed cursor rows (`id -> (dateAndTime, contentHash, gen)`).
 *
 * Stateless tools (`read_logs(since_id=...)`, `search_logs(since_id=...)`) only receive the numeric
 * `since_id` back from a client. Remembering which `(dateAndTime, contentHash, sessionGeneration)`
 * that id belonged to when it was handed out lets the next stateless call prove that the row now
 * carrying the same id belongs to a *different* (cleared/refilled) generation instead of silently
 * skipping `0..since_id` of the new buffer. 512 entries is ~tens of KB and covers every active
 * polling client at once.
 */
private val cursorStamps = object : LinkedHashMap<Long, LogCursorAnchor>(64, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, LogCursorAnchor>?): Boolean =
        size > MAX_CURSOR_STAMPS
}

/** Records the row a tool handed out as a cursor (`last_id`), so its next `since_id` can be verified. */
internal fun rememberCursorLine(line: LogLine, sessionGeneration: Long?) {
    val stamp = line.toCursorAnchor(sessionGeneration)

    synchronized(cursorStampLock) {
        cursorStamps[stamp.id] = stamp
    }
}

/**
 * Resolves a `since_id` cursor against this buffer.
 *
 * Returns the index of the first line newer than [sinceId] and whether the cursor is stale
 * (`reset` - caller must restart from the oldest buffered line and report `reset: true`).
 *
 * Detection, in order of strength:
 * 1. `last().id < sinceId`: nothing buffered is newer than the cursor - it belongs to an older
 *    numbering, so everything buffered is new for the caller (`start = 0`, `reset = true`).
 * 2. Explicit [anchor] (long-poll / live / SSE loops that remember the last row they saw):
 *    binary-search the anchor row. If [sessionGeneration] changed since the anchor, or a row with
 *    `id == anchor.id` exists but carries a different timestamp/content, the buffer was cleared
 *    and renumbered -> `start = 0`, `reset = true`. An anchor simply missing below the head of
 *    the *same* generation is ordinary ring-buffer head eviction: `firstIndexAfter(sinceId)`
 *    still returns every surviving unseen line with no duplicate replay.
 * 3. Stateless calls (`anchor == null`): consult the bounded [cursorStamps] LRU of recently
 *    handed-out cursor ids. A generation mismatch or timestamp/content change at `sinceId` proves
 *    a cross-generation cursor even when `last().id >= sinceId` after a fast refill.
 *
 * Existing `since_id`-only callers keep the exact same call shape and return type; [anchor] and
 * [sessionGeneration] are defaulted parameters (generation auto-detected from `LogsSnapshot`).
 */
internal fun List<LogLine>.resolveSince(
    sinceId: Long,
    anchor: LogCursorAnchor? = null,
    sessionGeneration: Long? = sessionGenerationOrNull(),
): Pair<Int, Boolean> {
    if (isEmpty()) return 0 to false

    val currentGen = sessionGeneration ?: sessionGenerationOrNull()

    if (last().id < sinceId) {
        rememberCursorLine(last(), currentGen)
        return 0 to true
    }

    val reset = if (anchor != null) {
        val genChanged = anchor.sessionGeneration != null && currentGen != null &&
            anchor.sessionGeneration != currentGen
        val anchorIndex = indexOfLogId(anchor.id)
        val anchorReplaced = anchorIndex >= 0 &&
            (this[anchorIndex].dateAndTime != anchor.dateAndTime ||
                this[anchorIndex].content.hashCode() != anchor.contentHash)

        genChanged || anchorReplaced
    } else {
        val known = synchronized(cursorStampLock) { cursorStamps[sinceId] }

        if (known == null) {
            false
        } else if (known.sessionGeneration != null && currentGen != null &&
            known.sessionGeneration == currentGen
        ) {
            // Stamp was recorded in this very generation: cursor is provably not cross-generation.
            false
        } else {
            // Stamp came from another generation (or an unlabelled list): only conclude a reset
            // if the row that NOW carries `sinceId` has different (timestamp, content) from the
            // row that produced this stamp - never on generation mismatch alone, because the
            // stamp cache is shared across clients and a fresh client may simply share an id.
            val rowIndex = indexOfLogId(sinceId)
            rowIndex >= 0 &&
                (this[rowIndex].dateAndTime != known.dateAndTime ||
                    this[rowIndex].content.hashCode() != known.contentHash)
        }
    }

    val start = if (reset) 0 else firstIndexAfter(sinceId)

    // Refresh stamps for the newest row and the row just before the returned window so the
    // caller's next `since_id` (typically the new `last_id`) resolves cleanly in this generation.
    // Keep a cross-generation stamp on `sinceId` itself intact so a retry of the stale cursor
    // also answers reset=true instead of silently skipping 0..sinceId on a fast refill.
    val lastLine = last()
    val previousLine = if (start in 1..size) this[start - 1] else null

    // Only stateless callers (anchor == null) depend on this bounded LRU. Anchored streams and
    // long-polls call resolveSince on every buffer tick; writing their fresh tail ids evicted
    // every real client cursor within seconds on a busy device, so a stateless client's
    // cross-generation reset detection silently stopped working.
    if (anchor == null) {
        synchronized(cursorStampLock) {
            if (!reset || lastLine.id != sinceId) {
                cursorStamps[lastLine.id] = lastLine.toCursorAnchor(currentGen)
            }
            if (previousLine != null && (!reset || previousLine.id != sinceId)) {
                cursorStamps[previousLine.id] = previousLine.toCursorAnchor(currentGen)
            }
        }
    }

    return start to reset
}
