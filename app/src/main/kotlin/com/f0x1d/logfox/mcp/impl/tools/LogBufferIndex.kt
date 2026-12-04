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
