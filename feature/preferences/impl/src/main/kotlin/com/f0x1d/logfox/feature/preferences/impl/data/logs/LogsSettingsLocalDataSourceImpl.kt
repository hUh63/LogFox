package com.f0x1d.logfox.feature.preferences.impl.data.logs

import android.content.Context
import com.f0x1d.logfox.feature.preferences.api.data.LogsSettingsRepository
import com.f0x1d.logfox.feature.preferences.impl.base.BasePreferences
import com.fredporciuncula.flow.preferences.Preference
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
internal class LogsSettingsLocalDataSourceImpl @Inject constructor(
    @ApplicationContext context: Context,
) : BasePreferences(context),
    LogsSettingsLocalDataSource {

    init {
        migrateLegacyDisplayLimit()
    }

    /**
     * The display limit used to default to a flat 10_000 and is now derived from the heap. Any
     * device that never touched the setting still has 10_000 stored explicitly, so it would keep
     * the crowded old value forever - exactly the case the new default is meant to fix. A stored
     * value that is exactly the legacy default is therefore moved once; anything else (including
     * a deliberately lower value) is left alone.
     */
    private fun migrateLegacyDisplayLimit() {
        val newDefault = LogsSettingsRepository.LOGS_DISPLAY_LIMIT_DEFAULT

        if (newDefault <= LEGACY_DISPLAY_LIMIT) return

        val prefs = sharedPreferences

        if (prefs.getInt(KEY_LOGS_DISPLAY_LIMIT, LEGACY_DISPLAY_LIMIT) == LEGACY_DISPLAY_LIMIT) {
            prefs.edit().putInt(KEY_LOGS_DISPLAY_LIMIT, newDefault).apply()
        }
    }

    override fun logsUpdateInterval(): Preference<Long> = longPreference(
        key = KEY_LOGS_UPDATE_INTERVAL,
        defaultValue = LogsSettingsRepository.LOGS_UPDATE_INTERVAL_DEFAULT,
    )

    override fun logsTextSize(): Preference<Int> = intPreference(
        key = KEY_LOGS_TEXT_SIZE,
        defaultValue = LogsSettingsRepository.LOGS_TEXT_SIZE_DEFAULT,
    )

    override fun logsDisplayLimit(): Preference<Int> = intPreference(
        key = KEY_LOGS_DISPLAY_LIMIT,
        defaultValue = LogsSettingsRepository.LOGS_DISPLAY_LIMIT_DEFAULT,
    )

    override fun logsLevelFilters(): Preference<String> = stringPreference(
        key = KEY_LOGS_LEVEL_FILTERS,
        defaultValue = LogsSettingsRepository.LOGS_LEVEL_FILTERS_DEFAULT,
    )

    override fun logsPidFilter(): Preference<String> = stringPreference(
        key = KEY_LOGS_PID_FILTER,
        defaultValue = LogsSettingsRepository.LOGS_PID_FILTER_DEFAULT,
    )

    override fun logsExpanded(): Preference<Boolean> = booleanPreference(
        key = KEY_LOGS_EXPANDED,
        defaultValue = LogsSettingsRepository.LOGS_EXPANDED_DEFAULT,
    )

    override fun resumeLoggingWithBottomTouch(): Preference<Boolean> = booleanPreference(
        key = KEY_RESUME_LOGS_WITH_TOUCH,
        defaultValue = true,
    )

    override fun exportLogsInOriginalFormat(): Preference<Boolean> = booleanPreference(
        key = KEY_EXPORT_LOGS_IN_ORIGINAL_FORMAT,
        defaultValue = true,
    )

    override fun exportLogsGzipped(): Preference<Boolean> = booleanPreference(
        key = KEY_EXPORT_LOGS_GZIPPED,
        defaultValue = false,
    )

    override fun showLogDate(): Preference<Boolean> = booleanPreference(
        key = KEY_SHOW_LOG_DATE,
        defaultValue = false,
    )

    override fun showLogTime(): Preference<Boolean> = booleanPreference(
        key = KEY_SHOW_LOG_TIME,
        defaultValue = false,
    )

    override fun showLogUid(): Preference<Boolean> = booleanPreference(
        key = KEY_SHOW_LOG_UID,
        defaultValue = false,
    )

    override fun showLogPid(): Preference<Boolean> = booleanPreference(
        key = KEY_SHOW_LOG_PID,
        defaultValue = false,
    )

    override fun showLogTid(): Preference<Boolean> = booleanPreference(
        key = KEY_SHOW_LOG_TID,
        defaultValue = false,
    )

    override fun showLogPackage(): Preference<Boolean> = booleanPreference(
        key = KEY_SHOW_LOG_PACKAGE,
        defaultValue = false,
    )

    override fun showLogTag(): Preference<Boolean> = booleanPreference(
        key = KEY_SHOW_LOG_TAG,
        defaultValue = true,
    )

    override fun showLogContent(): Preference<Boolean> = booleanPreference(
        key = KEY_SHOW_LOG_CONTENT,
        defaultValue = true,
    )

    private companion object {
        const val LEGACY_DISPLAY_LIMIT = 10_000
        const val KEY_LOGS_UPDATE_INTERVAL = "pref_logs_update_interval"
        const val KEY_LOGS_TEXT_SIZE = "pref_logs_text_size"
        const val KEY_LOGS_LEVEL_FILTERS = "pref_logs_level_filters"
        const val KEY_LOGS_PID_FILTER = "pref_logs_pid_filter"
        const val KEY_LOGS_DISPLAY_LIMIT = "pref_logs_display_limit"
        const val KEY_LOGS_EXPANDED = "pref_logs_expanded"
        const val KEY_RESUME_LOGS_WITH_TOUCH = "pref_resume_logs_with_touch"
        const val KEY_EXPORT_LOGS_IN_ORIGINAL_FORMAT = "pref_export_logs_in_original_format"
        const val KEY_EXPORT_LOGS_GZIPPED = "pref_export_logs_gzipped"
        const val KEY_SHOW_LOG_DATE = "pref_show_log_date"
        const val KEY_SHOW_LOG_TIME = "pref_show_log_time"
        const val KEY_SHOW_LOG_UID = "pref_show_log_uid"
        const val KEY_SHOW_LOG_PID = "pref_show_log_pid"
        const val KEY_SHOW_LOG_TID = "pref_show_log_tid"
        const val KEY_SHOW_LOG_PACKAGE = "pref_show_log_package"
        const val KEY_SHOW_LOG_TAG = "pref_show_log_tag"
        const val KEY_SHOW_LOG_CONTENT = "pref_show_log_content"
    }
}
