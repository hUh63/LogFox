package com.f0x1d.logfox.feature.logging.presentation.dmesg

import com.f0x1d.logfox.feature.logging.api.model.LogLevel

internal data class DmesgViewState(
    val text: String?,
    val loading: Boolean,
    val error: String?,
    val levels: Set<LogLevel>,
    val autoRefresh: Boolean,
    /** Per-level counts of the whole dump, so the filter row can show what is available */
    val levelCounts: Map<LogLevel, Int>,
    val totalLines: Int,
)
