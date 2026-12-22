package com.f0x1d.logfox.feature.logging.api.export

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The `#`-prefixed metadata block shared by the TXT and CSV exports.
 *
 * Format (one item per line, written as-is):
 *
 * ```
 * # LogFox Export
 * # generated: 2026-01-02 03:04:05 +0800
 * # lines: 1234
 * # device: brand_model = F0x1D Pixel 9
 * ...
 * ```
 *
 * The device rows are only present when the user asked for them (and the collector returned
 * something). CSV parsers that follow RFC 4180 do not understand comments - such a row simply
 * has a single column - so the rows are kept `#`-prefixed like the TXT block and consumers can
 * skip them with `comment='#'` (pandas / csv readers) or by testing the first character.
 */
object ExportLogsMeta {

    /** Separator line that closes the block in the TXT export. */
    const val BLOCK_END = "#"

    fun lines(
        generated: String,
        lineCount: Int,
        includeDeviceInfo: Boolean,
        deviceInfo: List<Pair<String, String>>,
    ): List<String> = buildList {
        add("# LogFox Export")
        add("# generated: $generated")
        add("# lines: $lineCount")

        if (includeDeviceInfo) {
            // One row per device value, never a single joined line: a grep-able export is the
            // whole point of the block. Newlines would break the one-row-per-line layout
            deviceInfo.forEach { (key, value) ->
                add("# device: $key = ${value.replace('\n', ' ')}")
            }
        }
    }

    /** `yyyy-MM-dd HH:mm:ss Z` - the stamp the export header has always carried. */
    fun formatGenerated(time: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US).format(Date(time))
}
