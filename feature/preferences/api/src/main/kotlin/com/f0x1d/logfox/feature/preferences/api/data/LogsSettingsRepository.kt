package com.f0x1d.logfox.feature.preferences.api.data

import com.f0x1d.logfox.core.preferences.api.PreferenceStateFlow

interface LogsSettingsRepository {
    companion object {
        const val LOGS_EXPANDED_DEFAULT = false
        const val LOGS_UPDATE_INTERVAL_DEFAULT = 300L
        const val LOGS_TEXT_SIZE_DEFAULT = 14

        /**
         * Off by default: keeping the screen on while the log list is open is the user's
         * decision, not something a fresh install does. The settings XML carries the same
         * `android:defaultValue="false"` - a literal, because a resource cannot reference a
         * Kotlin constant (see the report).
         */
        const val KEEP_SCREEN_ON_DEFAULT = false

        /** Off by default: the credentials-only filter hides most of the stream. */
        const val SECRETS_ONLY_DEFAULT = false

        /** Empty string: no level filter (every level is shown). */
        const val LOGS_LEVEL_FILTERS_DEFAULT = ""

        /** Empty string: every process is collected (no `--pid` filter on logcat). */
        const val LOGS_PID_FILTER_DEFAULT = ""

        /**
         * `logsDisplayLimit()` value that means "keep every line".
         *
         * The default used to be a number (10_000 first, then a heap-derived 12k/24k/40k/60k),
         * which silently dropped the oldest lines of a session - and made the "N new lines" chip
         * stop at the buffer size. Keeping everything is the default now; a user who wants a cap
         * sets one explicitly.
         */
        const val LOGS_DISPLAY_LIMIT_UNLIMITED = 0

        val LOGS_DISPLAY_LIMIT_DEFAULT: Int = LOGS_DISPLAY_LIMIT_UNLIMITED

        /**
         * Heap-derived limit of the previous versions. Nothing uses it as a default anymore -
         * it is kept because the migration in `LogsSettingsLocalDataSourceImpl` has to recognise
         * the values it wrote, and for callers that still want a budget-based number.
         */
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
     * Whether the screen should stay on while the log list is open. Lives in the settings now
     * (Settings -> UI) instead of a menu check mark, so it is a plain persisted preference.
     */
    fun keepScreenOn(): PreferenceStateFlow<Boolean>

    /**
     * "Only credentials & hashes" filter. Also a settings switch now; the filter itself is
     * unchanged (`LogSecretFocus`).
     */
    fun secretsOnly(): PreferenceStateFlow<Boolean>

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
