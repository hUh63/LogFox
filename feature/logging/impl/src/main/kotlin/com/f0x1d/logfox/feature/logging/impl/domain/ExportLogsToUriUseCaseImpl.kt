package com.f0x1d.logfox.feature.logging.impl.domain

import android.net.Uri
import com.f0x1d.logfox.core.di.IODispatcher
import com.f0x1d.logfox.feature.export.api.data.ExportRepository
import com.f0x1d.logfox.feature.logging.api.data.LogLineFormatterRepository
import com.f0x1d.logfox.feature.logging.api.domain.ExportLogsToUriUseCase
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
    override suspend fun invoke(lines: List<LogLine>, uri: Uri) = withContext(ioDispatcher) {
        // Lazy sequence: only one formatted line exists at a time, so the export no longer
        // allocates the entire document (and its String copy) before writing anything
        // Machine-readable metadata header ("#" comments): the file stays parseable by any
        // logcat reader while telling whoever opens it what it is and when it was captured.
        val generated = SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US).format(Date())
        val header = sequenceOf(
            "# LogFox Export",
            "# generated: $generated",
            "# lines: ${lines.size}",
            "#",
        )

        val payload = header + logLineFormatterRepository.formatForExportSequence(lines.asSequence())

        // The metadata header is part of the exported text, so it is gzipped with it
        if (logsSettingsRepository.exportLogsGzipped().value) {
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
    }
}
