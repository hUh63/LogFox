package com.f0x1d.logfox.feature.logging.impl.data

import com.f0x1d.logfox.feature.datetime.api.DateTimeFormatter
import com.f0x1d.logfox.feature.logging.api.data.LogLineFormatterRepository
import com.f0x1d.logfox.feature.logging.api.model.LogLine
import com.f0x1d.logfox.feature.logging.api.model.ShowLogValues
import com.f0x1d.logfox.feature.preferences.api.data.LogsSettingsRepository
import javax.inject.Inject

internal class LogLineFormatterRepositoryImpl @Inject constructor(
    private val logsSettingsRepository: LogsSettingsRepository,
    private val dateTimeFormatter: DateTimeFormatter,
) : LogLineFormatterRepository {

    override fun formatForExport(logLine: LogLine): String =
        if (logsSettingsRepository.exportLogsInOriginalFormat().value) {
            logLine.originalContent
        } else {
            logLine.formatOriginal(
                values = getShowLogValues(),
                formatDate = dateTimeFormatter::formatDate,
                formatTime = dateTimeFormatter::formatTime,
            )
        }

    override fun formatForExport(lines: List<LogLine>): List<String> {
        if (logsSettingsRepository.exportLogsInOriginalFormat().value) {
            return lines.map { it.originalContent }
        }

        val values = getShowLogValues()

        return lines.map { line ->
            line.formatOriginal(
                values = values,
                formatDate = dateTimeFormatter::formatDate,
                formatTime = dateTimeFormatter::formatTime,
            )
        }
    }

    override fun formatForExportSequence(lines: Sequence<LogLine>): Sequence<String> {
        if (logsSettingsRepository.exportLogsInOriginalFormat().value) {
            return lines.map { it.originalContent }
        }

        val values = getShowLogValues()

        return lines.map { line ->
            line.formatOriginal(
                values = values,
                formatDate = dateTimeFormatter::formatDate,
                formatTime = dateTimeFormatter::formatTime,
            )
        }
    }

    override fun formatOriginal(logLine: LogLine): String =
        logLine.formatOriginal(
            values = getShowLogValues(),
            formatDate = dateTimeFormatter::formatDate,
            formatTime = dateTimeFormatter::formatTime,
        )

    override fun formatOriginalSequence(lines: Sequence<LogLine>): Sequence<String> {
        val values = getShowLogValues()

        return lines.map { line ->
            line.formatOriginal(
                values = values,
                formatDate = dateTimeFormatter::formatDate,
                formatTime = dateTimeFormatter::formatTime,
            )
        }
    }

    override fun formatOriginal(lines: List<LogLine>): List<String> {
        val values = getShowLogValues()

        return lines.map { line ->
            line.formatOriginal(
                values = values,
                formatDate = dateTimeFormatter::formatDate,
                formatTime = dateTimeFormatter::formatTime,
            )
        }
    }

    private fun getShowLogValues(): ShowLogValues = ShowLogValues(
        date = logsSettingsRepository.showLogDate().value,
        time = logsSettingsRepository.showLogTime().value,
        uid = logsSettingsRepository.showLogUid().value,
        pid = logsSettingsRepository.showLogPid().value,
        tid = logsSettingsRepository.showLogTid().value,
        packageName = logsSettingsRepository.showLogPackage().value,
        tag = logsSettingsRepository.showLogTag().value,
        content = logsSettingsRepository.showLogContent().value,
    )
}
