package com.f0x1d.logfox.feature.logging.presentation.dmesg

internal sealed interface DmesgCommand {
    data object Refresh : DmesgCommand

    data class Loaded(val text: String) : DmesgCommand

    data class Failed(val message: String) : DmesgCommand
}
