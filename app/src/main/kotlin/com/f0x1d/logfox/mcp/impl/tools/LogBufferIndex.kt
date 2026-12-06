package com.f0x1d.logfox.mcp.impl.tools

import com.f0x1d.logfox.feature.logging.api.model.LogLine

/**
 * Log line ids increase strictly in the buffer, so a lookup is a binary search.
 *
 * `get_log_line` used `indexOfFirst`, which walked the whole buffer (up to 100k rows) for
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
 * `since_id`, shared so `wait_for_logs` does not copy the buffer to filter it.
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
