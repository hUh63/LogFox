package com.f0x1d.logfox.feature.logging.impl.data

import com.f0x1d.logfox.feature.logging.api.model.LogLine

internal interface LogsBufferDataSource {
    /**
     * Appends [logLine], keeping at most [limit] lines.
     *
     * [limit] `<= 0` means "no limit": nothing is ever evicted (see
     * `LogsSettingsRepository.LOGS_DISPLAY_LIMIT_UNLIMITED`).
     */
    suspend fun add(logLine: LogLine, limit: Int)

    suspend fun getAll(): List<LogLine>
    suspend fun size(): Int
    suspend fun clear()
    suspend fun lastLog(): LogLine?

    /**
     * How many lines were appended to the buffer in this logcat session (0 after [clear]).
     *
     * Monotonic on purpose: the screen counts "N new lines" as a difference of two of these
     * samples, which stays exact while the buffer evicts old lines (counting the rows of the
     * current list capped the chip at the buffer size, so a full buffer showed "40000 new
     * lines" forever). O(1).
     */
    suspend fun appendedTotal(): Long

    /**
     * Current collecting session generation, bumped on every [clear]. Defaults to 0 for fakes.
     */
    suspend fun sessionGeneration(): Long = 0L
}
