package com.f0x1d.logfox.feature.logging.presentation.dmesg

internal data class DmesgViewState(
    val text: String?,
    val loading: Boolean,
    val error: String?,
)
