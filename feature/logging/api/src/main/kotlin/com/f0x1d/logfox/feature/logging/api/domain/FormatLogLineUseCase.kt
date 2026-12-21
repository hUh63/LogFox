package com.f0x1d.logfox.feature.logging.api.domain

import com.f0x1d.logfox.feature.logging.api.model.LogLine

/** Rough length of one formatted line, used to size the buffer of [FormatLogLineUseCase.formatText]. */
private const val AVERAGE_LINE_CHARS = 96

/** Upper bound for that pre-allocation: 4 MiB, so a huge selection cannot over-allocate first. */
private const val MAX_TEXT_PREALLOC = 4 * 1024 * 1024

interface FormatLogLineUseCase {

    /**
     * A line as the list shows it (the "show log date / time / uid / pid / tid / package / tag /
     * content" settings), which is what "copy" and "share" have to produce.
     *
     * It used to format *for export*, i.e. it returned the raw logcat text whenever "export in
     * original format" was on - so a copied line and the same line on screen had nothing to do
     * with each other. Export has its own path ([ExportLogsToUriUseCase]) and that is the only
     * place the setting belongs.
     */
    operator fun invoke(logLine: LogLine): String

    /** Formats many lines with one snapshot of the display settings. */
    operator fun invoke(lines: List<LogLine>): List<String> = lines.map(::invoke)

    /**
     * Lazy variant of [invoke]: only one formatted line exists at a time, which is what streaming
     * a copy or a share into a file or a buffer needs.
     */
    fun formatSequence(lines: Sequence<LogLine>): Sequence<String> = lines.map(::invoke)

    /**
     * The formatted lines as one newline-separated text.
     *
     * `invoke(lines).joinToString("\n")` materialises every line first and then builds the joined
     * string on top of it - twice the memory of the result, which for a 40 000 line selection is
     * two multi-megabyte strings. This streams line by line into one pre-sized buffer instead.
     */
    fun formatText(lines: List<LogLine>): String {
        if (lines.isEmpty()) return ""

        val capacity = minOf(lines.size.toLong() * AVERAGE_LINE_CHARS, MAX_TEXT_PREALLOC.toLong())

        val builder = StringBuilder(capacity.toInt())
        var first = true

        formatSequence(lines.asSequence()).forEach { line ->
            if (!first) builder.append('\n')

            builder.append(line)
            first = false
        }

        return builder.toString()
    }
}
