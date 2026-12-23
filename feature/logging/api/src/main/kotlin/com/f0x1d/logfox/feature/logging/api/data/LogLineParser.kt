package com.f0x1d.logfox.feature.logging.api.data

import com.f0x1d.logfox.feature.logging.api.model.LogLine

interface LogLineParser {

    fun parse(id: Long, line: String): LogLine?

    /**
     * Parses a whole block of lines, in order, assigning ids starting at [startId].
     * Implementations may use a native batch parser when the library is present; the result
     * must be identical to calling [parse] for every line (including nulls for unparseable
     * lines). The default implementation is the straightforward per-line loop.
     */
    fun parseAll(startId: Long, lines: List<String>): List<LogLine?> =
        lines.mapIndexed { index, line -> parse(startId + index, line) }
}
