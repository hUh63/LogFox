package com.f0x1d.logfox.feature.logging.api.model

/**
 * What an export actually produced, for the "exported N lines (X KB) to ..." report.
 *
 * @param lineCount number of [com.f0x1d.logfox.feature.logging.api.model.LogLine]s written
 *   (the metadata header and the device info block are not counted)
 * @param byteCount bytes handed to the destination stream; when the gzip setting is on this is
 *   the compressed size, so it can be smaller than the text itself
 * @param format format the lines were written in
 */
data class ExportLogsResult(
    val lineCount: Int,
    val byteCount: Long,
    val format: ExportLogsFormat,
)
