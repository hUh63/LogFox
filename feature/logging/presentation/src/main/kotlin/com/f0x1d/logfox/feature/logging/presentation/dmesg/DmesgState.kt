package com.f0x1d.logfox.feature.logging.presentation.dmesg

import com.f0x1d.logfox.feature.logging.api.model.LogLevel
import com.f0x1d.logfox.feature.logging.api.model.LogLine

internal data class DmesgState(
    /** Kept raw (not pre-joined) so the level filter can be applied without re-reading dmesg */
    val lines: List<LogLine> = emptyList(),
    val loading: Boolean = true,
    val error: String? = null,
    val levels: Set<LogLevel> = emptySet(),
    val autoRefresh: Boolean = false,
)
