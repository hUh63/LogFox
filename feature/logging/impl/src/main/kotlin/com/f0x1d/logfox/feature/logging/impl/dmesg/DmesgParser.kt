package com.f0x1d.logfox.feature.logging.impl.dmesg

import com.f0x1d.logfox.feature.logging.api.model.LogLevel
import com.f0x1d.logfox.feature.logging.api.model.LogLine

/**
 * Parses the textual output of `dmesg`.
 *
 * Two shapes are in the wild and both are accepted:
 * ```
 * [   12.345678] <6>init: Starting service
 * [   12.345678] Booting Linux on physical CPU 0x0
 * ```
 * The optional `<N>` is the kernel log level (0 = emergency ... 7 = debug). Lines that do not
 * start with a timestamp are treated as a continuation of the previous record (multi-line
 * stack traces and wrapped messages) and appended to it instead of being dropped.
 */
internal object DmesgParser {

    // The timestamp (including its leading padding) is captured as one group on purpose: dmesg
    // pads it to a fixed width and dropping that padding changed every single line's text
    private val HEADER = Regex("""^\[(\s*[0-9]+\.[0-9]+)\]\s?(?:<([0-7])>)?(.*)$""")

    private class Record(val level: LogLevel, val builder: StringBuilder)

    fun parse(output: String, startingId: Long = 0L): List<LogLine> {
        if (output.isEmpty()) return emptyList()

        val records = ArrayList<Record>(64)
        var current: Record? = null

        for (rawLine in output.lineSequence()) {
            val match = HEADER.find(rawLine)

            if (match == null) {
                val record = current

                if (record != null &&
                    rawLine.isNotBlank() &&
                    record.builder.length < MAX_CONTINUATION_CHARS
                ) {
                    record.builder.append('\n').append(rawLine)
                }

                continue
            }

            val timestamp = match.groupValues[1]
            val kernelLevel = match.groupValues[2]
            val message = match.groupValues[3]

            val content = buildString {
                append('[').append(timestamp).append("] ")

                if (kernelLevel.isNotEmpty()) {
                    append('<').append(kernelLevel).append('>')
                }

                append(message)
            }

            val record = Record(levelOf(kernelLevel), StringBuilder(content))
            records.add(record)
            current = record
        }

        return records.mapIndexed { index, record ->
            val text = record.builder.toString()

            LogLine(
                id = startingId + index,
                // The kernel only reports seconds since boot; a fabricated epoch time would be
                // wrong and the real timestamp is already part of the line itself
                dateAndTime = 0L,
                uid = "",
                pid = "",
                tid = "",
                packageName = null,
                level = record.level,
                tag = "kernel",
                content = text,
                originalContent = text,
            )
        }
    }

    private const val MAX_CONTINUATION_CHARS = 8_192

    private fun levelOf(kernelLevel: String): LogLevel = when (kernelLevel) {
        "0", "1" -> LogLevel.FATAL
        "2", "3" -> LogLevel.ERROR
        "4" -> LogLevel.WARNING
        "5", "6" -> LogLevel.INFO
        "7" -> LogLevel.DEBUG
        else -> LogLevel.INFO
    }
}
