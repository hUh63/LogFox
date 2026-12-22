package com.f0x1d.logfox.feature.logging.api.model

/**
 * Output format of a log export.
 *
 * [TXT] is the historical format: the formatted log lines behind a `#` metadata header.
 * [CSV] and [JSON] are machine readable: every row carries the semantic fields of a
 * [LogLine] instead of the display-formatted text the user configured in the settings.
 */
enum class ExportLogsFormat {
    TXT,
    CSV,
    JSON,
    ;

    /** Extension suggested to the document picker (the file name ends with it). */
    val extension: String
        get() = when (this) {
            TXT -> "txt"
            CSV -> "csv"
            JSON -> "json"
        }
}
