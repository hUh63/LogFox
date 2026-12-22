package com.f0x1d.logfox.feature.logging.api.export

import com.f0x1d.logfox.feature.logging.api.model.LogLine

/**
 * CSV writer (RFC 4180) for the structured export.
 *
 * Header: `dateAndTime,uid,pid,tid,level,tag,packageName,content`
 *
 * - separator `,`, line terminator LF (RFC 4180 allows CRLF; LF keeps the file readable for
 *   every `cat`/`grep` tool and matches what the TXT export writes),
 * - a field containing `,`, `"`, CR or LF is wrapped in double quotes and every `"` inside is
 *   doubled - the only escaping RFC 4180 defines,
 * - a missing package name is an empty field (not the string "null"),
 * - the content keeps its newlines (quoted), so a multi-line log message stays one record.
 */
object ExportLogsCsv {

    const val HEADER = "dateAndTime,uid,pid,tid,level,tag,packageName,content"

    fun line(logLine: LogLine, formatDate: (Long) -> String): String = buildString(160) {
        append(escape(formatDate(logLine.dateAndTime))).append(',')
        append(escape(logLine.uid)).append(',')
        append(escape(logLine.pid)).append(',')
        append(escape(logLine.tid)).append(',')
        append(logLine.level.name).append(',')
        append(escape(logLine.tag)).append(',')
        append(escape(logLine.packageName.orEmpty())).append(',')
        append(escape(logLine.content))
    }

    /**
     * Quotes [value] only when it has to be quoted.
     *
     * Scanning first keeps the common case (a plain log line, no comma, no quote) allocation
     * free: on a 200 000 line export that is 200 000 strings that never get built.
     */
    fun escape(value: String): String {
        var needsQuotes = false

        for (index in value.indices) {
            when (value[index]) {
                ',', '"', '\n', '\r' -> {
                    needsQuotes = true
                    break
                }
            }
        }

        if (!needsQuotes) return value

        val quoted = StringBuilder(value.length + 8)
        quoted.append('"')

        for (index in value.indices) {
            val char = value[index]

            if (char == '"') quoted.append('"')

            quoted.append(char)
        }

        quoted.append('"')

        return quoted.toString()
    }
}
