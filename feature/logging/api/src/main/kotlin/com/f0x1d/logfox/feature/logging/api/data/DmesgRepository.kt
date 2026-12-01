package com.f0x1d.logfox.feature.logging.api.data

import com.f0x1d.logfox.feature.logging.api.model.LogLine

interface DmesgRepository {

    /**
     * Reads the kernel ring buffer once and returns it as [LogLine]s.
     *
     * Uses the currently selected terminal, so it works through root or Shizuku; on a plain
     * shell this throws [com.f0x1d.logfox.feature.logging.api.exception.DmesgUnavailableException].
     */
    suspend fun load(): List<LogLine>
}
