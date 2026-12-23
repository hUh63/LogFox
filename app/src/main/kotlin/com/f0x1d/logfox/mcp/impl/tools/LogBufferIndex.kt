package com.f0x1d.logfox.mcp.impl.tools

import com.f0x1d.logfox.feature.logging.api.model.LogLine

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

/**
 * Resolves a `since_id` cursor against this buffer.
 *
 * Returns the index of the first line newer than [sinceId] and whether the cursor is stale.
 *
 * Ids are assigned by the collection pipeline and restart at 0 whenever the buffer is cleared or
 * collection restarts. A client that keeps polling with an id from the previous buffer therefore
 * matched nothing forever: `read_logs` long-polled the full `wait_ms` on every call and
 * `search_logs` answered "no logs found" - a silent lie, because the buffer was actually full of
 * lines the caller had never seen.
 *
 * A cursor above the newest buffered id cannot be answered normally - nothing newer exists - and
 * the only way to get there is a buffer that was renumbered after a clear/restart (or a caller
 * that invented the id). Either way every buffered line is new for the caller: the answer starts
 * at index 0 and the caller is told about it (`reset: true`).
 */
internal fun List<LogLine>.resolveSince(sinceId: Long): Pair<Int, Boolean> {
    if (isEmpty()) return 0 to false

    if (last().id < sinceId) return 0 to true

    return firstIndexAfter(sinceId) to false
}
