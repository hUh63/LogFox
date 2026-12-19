package com.f0x1d.logfox.feature.logging.api.domain

import com.f0x1d.logfox.feature.logging.api.model.LogLine

interface FormatLogLineUseCase {
    operator fun invoke(logLine: LogLine): String

    /** Formats many lines with one snapshot of the display settings. */
    operator fun invoke(lines: List<LogLine>): List<String> = lines.map(::invoke)
}
