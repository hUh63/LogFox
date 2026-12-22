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

        return formatLines(lines)
    }

    override fun formatForExportSequence(lines: Sequence<LogLine>): Sequence<String> {
        if (logsSettingsRepository.exportLogsInOriginalFormat().value) {
            return lines.map { it.originalContent }
        }

        return formatLinesSequence(lines)
    }

    override fun formatOriginal(logLine: LogLine): String =
        logLine.formatOriginal(
            values = getShowLogValues(),
            formatDate = dateTimeFormatter::formatDate,
            formatTime = dateTimeFormatter::formatTime,
        )

    override fun formatOriginalSequence(lines: Sequence<LogLine>): Sequence<String> =
        formatLinesSequence(lines)

    override fun formatOriginal(lines: List<LogLine>): List<String> =
        formatLines(lines)

    /**
     * One settings snapshot and one pair of method references for the whole list.
     *
     * The bound `::formatDate` / `::formatTime` references used to be created inside the map
     * lambda, i.e. two throw-away objects per line on export paths that can format 100k lines.
     */
    private fun formatLines(lines: List<LogLine>): List<String> {
        val values = getShowLogValues()
        val formatDate = dateTimeFormatter::formatDate
        val formatTime = dateTimeFormatter::formatTime

        return lines.map { line ->
            line.formatOriginal(values = values, formatDate = formatDate, formatTime = formatTime)
        }
    }

    private fun formatLinesSequence(lines: Sequence<LogLine>): Sequence<String> {
        val values = getShowLogValues()
        val formatDate = dateTimeFormatter::formatDate
        val formatTime = dateTimeFormatter::formatTime

        return lines.map { line ->
            line.formatOriginal(values = values, formatDate = formatDate, formatTime = formatTime)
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
