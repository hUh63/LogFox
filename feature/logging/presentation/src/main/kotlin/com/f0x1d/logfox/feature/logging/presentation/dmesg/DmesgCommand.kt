package com.f0x1d.logfox.feature.logging.presentation.dmesg

import com.f0x1d.logfox.feature.logging.api.model.LogLevel
import com.f0x1d.logfox.feature.logging.api.model.LogLine

internal sealed interface DmesgCommand {
    data object Refresh : DmesgCommand

    data class Loaded(val lines: List<LogLine>) : DmesgCommand

    data class Failed(val message: String) : DmesgCommand

    data class ToggleLevel(val level: LogLevel) : DmesgCommand

    data object ToggleAutoRefresh : DmesgCommand
}
