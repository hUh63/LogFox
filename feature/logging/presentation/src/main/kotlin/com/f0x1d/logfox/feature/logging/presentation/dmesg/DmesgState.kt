package com.f0x1d.logfox.feature.logging.presentation.dmesg

internal data class DmesgState(
    val text: String? = null,
    val loading: Boolean = true,
    val error: String? = null,
)
