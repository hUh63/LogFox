package com.f0x1d.logfox.feature.logging.impl.domain

import android.net.Uri
import com.f0x1d.logfox.core.di.IODispatcher
import com.f0x1d.logfox.feature.export.api.data.ExportRepository
import com.f0x1d.logfox.feature.logging.api.data.LogLineFormatterRepository
import com.f0x1d.logfox.feature.logging.api.domain.ExportLogsToUriUseCase
import com.f0x1d.logfox.feature.logging.api.export.ExportLogsCsv
import com.f0x1d.logfox.feature.logging.api.export.ExportLogsJson
import com.f0x1d.logfox.feature.logging.api.export.ExportLogsMeta
import com.f0x1d.logfox.feature.logging.api.model.ExportLogsFormat
import com.f0x1d.logfox.feature.logging.api.model.ExportLogsOptions
import com.f0x1d.logfox.feature.logging.api.model.ExportLogsResult
import com.f0x1d.logfox.feature.logging.api.model.LogLine
import com.f0x1d.logfox.feature.preferences.api.data.LogsSettingsRepository
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject

internal class ExportLogsToUriUseCaseImpl @Inject constructor(
    private val logLineFormatterRepository: LogLineFormatterRepository,
    private val exportRepository: ExportRepository,
    private val logsSettingsRepository: LogsSettingsRepository,
    @IODispatcher private val ioDispatcher: CoroutineDispatcher,
) : ExportLogsToUriUseCase {

    // Formatting 10 000 lines used to run on the main thread (the store dispatches effects
    // on viewModelScope = Main.immediate) and froze the UI
    override suspend fun invoke(
        lines: List<LogLine>,
        uri: Uri,
        options: ExportLogsOptions,
        deviceInfo: List<Pair<String, String>>,
    ): ExportLogsResult = withContext(ioDispatcher) {
        val generated = ExportLogsMeta.formatGenerated(System.currentTimeMillis())

        // Every format is a lazy sequence: one item is built, written and dropped, so the
        // export of a 200 000 line buffer never becomes a document in memory
        val payload: Sequence<String> = when (options.format) {
            ExportLogsFormat.TXT -> txtPayload(lines, generated, options, deviceInfo)
            ExportLogsFormat.CSV -> csvPayload(lines, generated, options, deviceInfo)
            ExportLogsFormat.JSON -> jsonPayload(lines, generated, options, deviceInfo)
        }

        // The gzip setting describes the historical plain-text export ("Export logs
        // gzip-compressed (.log.gz)"): a gzipped CSV/JSON would be a file whose name lies about
        // its content, so CSV and JSON are always written as plain UTF-8 text
        val gzipped = options.format == ExportLogsFormat.TXT && logsSettingsRepository.exportLogsGzipped().value

        val byteCount = if (gzipped) {
            exportRepository.writeLinesToGzipUri(
                uri = uri,
                lines = payload,
            )
        } else {
            exportRepository.writeLinesToUri(
                uri = uri,
                // One settings snapshot for the whole export instead of 8 preference reads per line
                lines = payload,
            )
        }

        ExportLogsResult(
            lineCount = lines.size,
            byteCount = byteCount,
            format = options.format,
        )
    }

    /**
     * Plain text: the same `# LogFox Export` header as before plus the formatted lines.
     *
     * The header stays parseable by any logcat reader and tells whoever opens the file what it
     * is and when it was captured; the device rows (when asked for) are appended to it in the
     * same comment style.
     */
    private fun txtPayload(
        lines: List<LogLine>,
        generated: String,
        options: ExportLogsOptions,
        deviceInfo: List<Pair<String, String>>,
    ): Sequence<String> {
        val header = ExportLogsMeta.lines(
            generated = generated,
            lineCount = lines.size,
            includeDeviceInfo = options.includeDeviceInfo,
            deviceInfo = deviceInfo,
        ) + ExportLogsMeta.BLOCK_END

        return header.asSequence() + logLineFormatterRepository.formatForExportSequence(lines.asSequence())
    }

    private fun csvPayload(
        lines: List<LogLine>,
        generated: String,
        options: ExportLogsOptions,
        deviceInfo: List<Pair<String, String>>,
    ): Sequence<String> {
        val formatDate = isoDateFormatter()

        val header = ExportLogsMeta.lines(
            generated = generated,
            lineCount = lines.size,
            includeDeviceInfo = options.includeDeviceInfo,
            deviceInfo = deviceInfo,
        ) + ExportLogsCsv.HEADER

        return header.asSequence() + lines.asSequence().map { logLine ->
            ExportLogsCsv.line(logLine, formatDate)
        }
    }

    private fun jsonPayload(
        lines: List<LogLine>,
        generated: String,
        options: ExportLogsOptions,
        deviceInfo: List<Pair<String, String>>,
    ): Sequence<String> {
        val formatDate = isoDateFormatter()

        return sequence {
            yieldAll(
                ExportLogsJson.header(
                    generated = generated,
                    lineCount = lines.size,
                    includeDeviceInfo = options.includeDeviceInfo,
                    deviceInfo = deviceInfo,
                ),
            )

            // One record of look-ahead: the comma belongs to the *previous* line, so a record is
            // only yielded once the next one is known (the last one closes without a comma)
            var pending: String? = null

            val records = lines.asSequence().map { logLine -> ExportLogsJson.line(logLine, formatDate) }

            for (record in records) {
                pending?.let { yield("$it,") }
                pending = record
            }

            pending?.let { yield(it) }

            yield(ExportLogsJson.LOGS_CLOSE)
            yield(ExportLogsJson.CLOSE)
        }
    }

    /** ISO-8601 with milliseconds and offset: unambiguous and sortable, unlike the display format. */
    private fun isoDateFormatter(): (Long) -> String {
        val format = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.US)

        // Sequential use from a single sequence: the formatter is created here and lives only
        // for this export, so the thread-safety of SimpleDateFormat is not an issue
        return { time -> format.format(Date(time)) }
    }
}
