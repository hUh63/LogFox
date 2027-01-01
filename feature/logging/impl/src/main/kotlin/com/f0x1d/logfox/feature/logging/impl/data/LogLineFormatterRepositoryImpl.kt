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

    /**
     * The preference flows and both formatter references are resolved once per repository, not
     * once per formatted line. Single-line copy/share calls run on the main thread and used to
     * allocate 8 PreferenceStateFlow wrappers + a ShowLogValues (with its BooleanArray) + 2
     * bound method references for every call.
     */
    private val exportLogsInOriginalFormat = logsSettingsRepository.exportLogsInOriginalFormat()
    private val showLogDate = logsSettingsRepository.showLogDate()
    private val showLogTime = logsSettingsRepository.showLogTime()
    private val showLogUid = logsSettingsRepository.showLogUid()
    private val showLogPid = logsSettingsRepository.showLogPid()
    private val showLogTid = logsSettingsRepository.showLogTid()
    private val showLogPackage = logsSettingsRepository.showLogPackage()
    private val showLogTag = logsSettingsRepository.showLogTag()
    private val showLogContent = logsSettingsRepository.showLogContent()

    private val formatDate: (Long) -> String = dateTimeFormatter::formatDate
    private val formatTime: (Long) -> String = dateTimeFormatter::formatTime

    /**
     * Last [ShowLogValues] snapshot, reused while all eight preferences still read the same.
     *
     * The values are re-read on every call instead of relying on a listener: a preference set
     * through any path (including another process) is therefore visible to the very next format
     * call, with no missing invalidation and no coroutine scope to keep alive.
     */
    @Volatile
    private var cachedValues: ShowLogValues? = null

    override fun formatForExport(logLine: LogLine): String =
        if (exportLogsInOriginalFormat.value) {
            logLine.originalContent
        } else {
            logLine.formatOriginal(
                values = getShowLogValues(),
                formatDate = formatDate,
                formatTime = formatTime,
            )
        }

    override fun formatForExport(lines: List<LogLine>): List<String> {
        if (exportLogsInOriginalFormat.value) {
            return lines.map { it.originalContent }
        }

        return formatLines(lines)
    }

    override fun formatForExportSequence(lines: Sequence<LogLine>): Sequence<String> {
        if (exportLogsInOriginalFormat.value) {
            return lines.map { it.originalContent }
        }

        return formatLinesSequence(lines)
    }

    override fun formatOriginal(logLine: LogLine): String =
        logLine.formatOriginal(
            values = getShowLogValues(),
            formatDate = formatDate,
            formatTime = formatTime,
            includeLevel = true,
        )

    override fun formatOriginalSequence(lines: Sequence<LogLine>): Sequence<String> =
        formatLinesSequence(lines)

    override fun formatOriginal(lines: List<LogLine>): List<String> =
        formatLines(lines)

    /** One settings snapshot and one pair of method references for the whole list. */
    private fun formatLines(lines: List<LogLine>): List<String> {
        val values = getShowLogValues()

        return lines.map { line ->
            line.formatOriginal(
                values = values,
                formatDate = formatDate,
                formatTime = formatTime,
                includeLevel = true,
            )
        }
    }

    private fun formatLinesSequence(lines: Sequence<LogLine>): Sequence<String> {
        val values = getShowLogValues()

        return lines.map { line ->
            line.formatOriginal(
                values = values,
                formatDate = formatDate,
                formatTime = formatTime,
                includeLevel = true,
            )
        }
    }

    private fun getShowLogValues(): ShowLogValues {
        val date = showLogDate.value
        val time = showLogTime.value
        val uid = showLogUid.value
        val pid = showLogPid.value
        val tid = showLogTid.value
        val packageName = showLogPackage.value
        val tag = showLogTag.value
        val content = showLogContent.value

        val cached = cachedValues

        if (cached != null &&
            cached.date == date &&
            cached.time == time &&
            cached.uid == uid &&
            cached.pid == pid &&
            cached.tid == tid &&
            cached.packageName == packageName &&
            cached.tag == tag &&
            cached.content == content
        ) {
            return cached
        }

        return ShowLogValues(
            date = date,
            time = time,
            uid = uid,
            pid = pid,
            tid = tid,
            packageName = packageName,
            tag = tag,
            content = content,
        ).also { cachedValues = it }
    }
}
