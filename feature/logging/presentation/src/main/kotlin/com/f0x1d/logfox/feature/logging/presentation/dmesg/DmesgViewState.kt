package com.f0x1d.logfox.feature.logging.presentation.dmesg

import com.f0x1d.logfox.feature.logging.api.model.LogLevel

internal data class DmesgViewState(
    val text: String?,
    val loading: Boolean,
    val error: String?,
    val levels: Set<LogLevel>,
    val autoRefresh: Boolean,
    val totalLines: Int,
)
