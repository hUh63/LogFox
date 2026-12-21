package com.f0x1d.logfox.feature.preferences.api.data

import com.f0x1d.logfox.core.preferences.api.PreferenceStateFlow

interface LogsSettingsRepository {
    companion object {
        const val LOGS_EXPANDED_DEFAULT = false
        const val LOGS_UPDATE_INTERVAL_DEFAULT = 300L
        const val LOGS_TEXT_SIZE_DEFAULT = 14

        /** Empty string: no level filter (every level is shown). */
        const val LOGS_LEVEL_FILTERS_DEFAULT = ""

        /** Empty string: every process is collected (no `--pid` filter on logcat). */
        const val LOGS_PID_FILTER_DEFAULT = ""

        // A flat 10_000 lines was both wasteful (a device with a 512 MB heap can hold far more)
        // and cramped at the same time. The default is now derived from the heap budget: a log
        // line costs roughly 400-600 bytes once the strings are counted, so a heap / 8 budget
        // with a 2x safety factor still leaves plenty of room for the UI copies.
        val LOGS_DISPLAY_LIMIT_DEFAULT: Int = logsDisplayLimitForHeap(
            Runtime.getRuntime().maxMemory(),
        )

        fun logsDisplayLimitForHeap(heapBytes: Long): Int {
            val heapMb = heapBytes / (1024L * 1024L)

            return when {
                heapMb >= 512L -> 60_000
                heapMb >= 256L -> 40_000
                heapMb >= 128L -> 24_000
                else -> 12_000
            }
        }
    }

    fun logsUpdateInterval(): PreferenceStateFlow<Long>
    fun logsTextSize(): PreferenceStateFlow<Int>
    fun logsDisplayLimit(): PreferenceStateFlow<Int>
    fun logsExpanded(): PreferenceStateFlow<Boolean>
    fun logsLevelFilters(): PreferenceStateFlow<String>

    /**
     * Process id the collector is limited to, as typed by the user. Empty (the default) means
     * every process: the raw string is stored so that a half typed value is not lost, parsing
     * happens in `GetLogsPidFilterUseCase`.
     */
    fun logsPidFilter(): PreferenceStateFlow<String>
    fun resumeLoggingWithBottomTouch(): PreferenceStateFlow<Boolean>
    fun exportLogsInOriginalFormat(): PreferenceStateFlow<Boolean>

    /**
     * Whether an exported log file is written as a gzip member (`.log.gz`) instead of plain
     * text. Off by default: the plain export stays the format every other tool expects.
     */
    fun exportLogsGzipped(): PreferenceStateFlow<Boolean>

    fun showLogDate(): PreferenceStateFlow<Boolean>
    fun showLogTime(): PreferenceStateFlow<Boolean>
    fun showLogUid(): PreferenceStateFlow<Boolean>
    fun showLogPid(): PreferenceStateFlow<Boolean>
    fun showLogTid(): PreferenceStateFlow<Boolean>
    fun showLogPackage(): PreferenceStateFlow<Boolean>
    fun showLogTag(): PreferenceStateFlow<Boolean>
    fun showLogContent(): PreferenceStateFlow<Boolean>
}
