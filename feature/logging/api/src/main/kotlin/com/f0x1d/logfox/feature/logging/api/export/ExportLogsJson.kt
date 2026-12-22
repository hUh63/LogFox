package com.f0x1d.logfox.feature.logging.api.export

import com.f0x1d.logfox.feature.logging.api.model.LogLine

/**
 * JSON writer for the structured export.
 *
 * Shape:
 *
 * ```json
 * {
 *   "meta": {"generator": "LogFox Export", "generated": "...", "lineCount": 2, "device": {"brand_model": "..."}},
 *   "logs": [
 *     {"timestamp": 1700000000000, "date": "2023-11-14T22:13:20.000+00:00", "level": "INFO", "tag": "ActivityManager", "content": "...", "packageName": "com.example", "uid": "u0_a123", "pid": "1234", "tid": "1240"}
 *   ]
 * }
 * ```
 *
 * One record per line, so the file stays streamable and every line is independently readable
 * (`grep`, `jq`, a text editor). Everything is produced as a [Sequence] by the use case: no
 * JSON tree is built and no `List<String>` of the whole document is ever allocated.
 *
 * `packageName` is `null` when the line has no package; `uid`/`pid`/`tid` are strings because
 * that is what a logcat line carries (`u0_a123` is not a number).
 */
object ExportLogsJson {

    const val OPEN = "{"

    const val CLOSE = "}"

    const val LOGS_OPEN = "  \"logs\": ["

    const val LOGS_CLOSE = "  ]"

    /** `{`, the `meta` object and the opening bracket of the log array. */
    fun header(
        generated: String,
        lineCount: Int,
        includeDeviceInfo: Boolean,
        deviceInfo: List<Pair<String, String>>,
    ): List<String> = listOf(
        OPEN,
        "  \"meta\": " + meta(generated, lineCount, includeDeviceInfo, deviceInfo) + ",",
        LOGS_OPEN,
    )

    private fun meta(
        generated: String,
        lineCount: Int,
        includeDeviceInfo: Boolean,
        deviceInfo: List<Pair<String, String>>,
    ): String = buildString(256) {
        append('{')
        append("\"generator\":\"LogFox Export\",")
        append("\"generated\":").append(quote(generated)).append(',')
        append("\"lineCount\":").append(lineCount)

        if (includeDeviceInfo) {
            // Always an object, even when the snapshot came back empty: a consumer can rely on
            // the field existing when it asked for it
            append(",\"device\":{")

            deviceInfo.forEachIndexed { index, (key, value) ->
                if (index > 0) append(',')

                append(quote(key)).append(':').append(quote(value))
            }

            append('}')
        }

        append('}')
    }

    /** One `  { ... }` record (indented one level inside the array). */
    fun line(logLine: LogLine, formatDate: (Long) -> String): String = buildString(192) {
        append("    {")
        append("\"timestamp\":").append(logLine.dateAndTime).append(',')
        append("\"date\":").append(quote(formatDate(logLine.dateAndTime))).append(',')
        append("\"level\":").append(quote(logLine.level.name)).append(',')
        append("\"tag\":").append(quote(logLine.tag)).append(',')
        append("\"content\":").append(quote(logLine.content)).append(',')
        append("\"packageName\":").append(logLine.packageName?.let(::quote) ?: "null").append(',')
        append("\"uid\":").append(quote(logLine.uid)).append(',')
        append("\"pid\":").append(quote(logLine.pid)).append(',')
        append("\"tid\":").append(quote(logLine.tid))
        append('}')
    }

    /** [value] as a JSON string literal (or `null` for `null`). */
    fun quote(value: String?): String {
        if (value == null) return "null"

        return buildString(value.length + 2) {
            append('"')

            for (index in value.indices) {
                val char = value[index]

                when (char) {
                    '"' -> append("\\\"")
                    '\\' -> append("\\\\")
                    '\b' -> append("\\b")
                    '\u000C' -> append("\\f")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else ->
                        if (char < ' ') {
                            // Anything else below 0x20 must be escaped as \u00XX, otherwise the
                            // document is not valid JSON
                            append("\\u")
                            append(char.code.toString(16).padStart(4, '0'))
                        } else {
                            append(char)
                        }
                }
            }

            append('"')
        }
    }
}
