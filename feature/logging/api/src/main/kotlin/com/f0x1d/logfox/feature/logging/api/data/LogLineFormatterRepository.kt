package com.f0x1d.logfox.feature.logging.api.data

import com.f0x1d.logfox.feature.logging.api.model.LogLine

interface LogLineFormatterRepository {
    fun formatForExport(logLine: LogLine): String

    fun formatOriginal(logLine: LogLine): String

    /**
     * Formats many lines against a single snapshot of the display settings.
     *
     * The per-line API reads the 8 "show log ..." preferences on every call (a new flow
     * wrapper plus a SharedPreferences lookup each), so copying or exporting 60 000 lines did
     * half a million preference reads. The default keeps other implementations working.
     */
    fun formatForExport(lines: List<LogLine>): List<String> = lines.map(::formatForExport)

    /** Lazy variant of [formatForExport] for streaming exports (one settings snapshot). */
    fun formatForExportSequence(lines: Sequence<LogLine>): Sequence<String> = lines.map(::formatForExport)

    fun formatOriginal(lines: List<LogLine>): List<String> = lines.map(::formatOriginal)

    /**
     * Lazy variant of [formatOriginal] for streaming a copy/share into one buffer (one settings
     * snapshot): the list variant keeps every formatted line alive next to the joined text.
     */
    fun formatOriginalSequence(lines: Sequence<LogLine>): Sequence<String> =
        lines.map(::formatOriginal)
}
