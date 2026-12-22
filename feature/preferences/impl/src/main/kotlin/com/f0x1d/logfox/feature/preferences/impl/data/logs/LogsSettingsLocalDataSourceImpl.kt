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

    /** Guards [migrateLegacyDisplayLimit] against two threads running it at the same time. */
    private val migrationLock = Any()

    @Volatile
    private var migrationDone = false

    /**
     * Moves the old numeric defaults to "unlimited" - once.
     *
     * Previous versions stored their default explicitly: 10_000 in older builds, then a
     * heap-derived 12_000 / 24_000 / 40_000 / 60_000. To the user those values were "the
     * default", not a decision, and now that the default means "keep every line" a device that
     * never touched the setting would keep discarding lines forever. A stored value that is one
     * of those defaults is therefore reset to 0; any other value (a limit the user typed, e.g.
     * 50_000 or 3_000_000) is left alone.
     *
     * The boolean marker makes this a one-shot migration: a user who deliberately picks 60_000
     * after the update must not have it reset again on the next start. It is committed, not
     * applied: the marker has to be on disk before anything else happens, otherwise a crash in
     * the same session would run the migration a second time.
     *
     * Called from the first read of the display limit instead of the constructor: this is a
     * `@Singleton` created during Hilt's application injection, which happens on the main
     * thread of a cold start, and loading the default SharedPreferences file is a synchronous
     * read of every setting.
     */
    private fun migrateLegacyDisplayLimit() {
        if (migrationDone) return

        synchronized(migrationLock) {
            if (migrationDone) return

            val prefs = sharedPreferences

            if (!prefs.getBoolean(KEY_LOGS_DISPLAY_LIMIT_MIGRATED, false)) {
                val stored = prefs.getInt(
                    KEY_LOGS_DISPLAY_LIMIT,
                    LogsSettingsRepository.LOGS_DISPLAY_LIMIT_UNLIMITED,
                )

                val editor = prefs.edit()

                if (stored in LEGACY_DISPLAY_LIMITS) {
                    editor.putInt(
                        KEY_LOGS_DISPLAY_LIMIT,
                        LogsSettingsRepository.LOGS_DISPLAY_LIMIT_UNLIMITED,
                    )
                }

                // Only mark the migration done when the marker really reached the disk. The
                // result used to be ignored: on a failed write the process kept the in-memory
                // "migrated" flag, and the next cold start ran the migration again - resetting
                // a value the user had deliberately typed afterwards.
                val committed = runCatching {
                    editor.putBoolean(KEY_LOGS_DISPLAY_LIMIT_MIGRATED, true).commit()
                }.getOrDefault(false)

                if (!committed) return
            }

            migrationDone = true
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

    override fun logsDisplayLimit(): Preference<Int> {
        // The migration has to run before this value is ever read, and this is the only way the
        // old value reaches anybody. Doing it here keeps the constructor free of disk IO
        // (see migrateLegacyDisplayLimit)
        migrateLegacyDisplayLimit()

        return intPreference(
            key = KEY_LOGS_DISPLAY_LIMIT,
            defaultValue = LogsSettingsRepository.LOGS_DISPLAY_LIMIT_DEFAULT,
        )
    }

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

    override fun keepScreenOn(): Preference<Boolean> = booleanPreference(
        key = KEY_KEEP_SCREEN_ON,
        defaultValue = LogsSettingsRepository.KEEP_SCREEN_ON_DEFAULT,
    )

    override fun secretsOnly(): Preference<Boolean> = booleanPreference(
        key = KEY_SECRETS_ONLY,
        defaultValue = LogsSettingsRepository.SECRETS_ONLY_DEFAULT,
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
        /**
         * Defaults older builds wrote into `pref_logs_display_limit`: the flat 10_000 first,
         * then the heap-derived values (see `LogsSettingsRepository.logsDisplayLimitForHeap`).
         */
        val LEGACY_DISPLAY_LIMITS = setOf(10_000, 12_000, 24_000, 40_000, 60_000)

        /** One-shot marker for [migrateLegacyDisplayLimit]. */
        const val KEY_LOGS_DISPLAY_LIMIT_MIGRATED = "pref_logs_display_limit_migrated"

        const val KEY_LOGS_UPDATE_INTERVAL = "pref_logs_update_interval"
        const val KEY_LOGS_TEXT_SIZE = "pref_logs_text_size"
        const val KEY_LOGS_LEVEL_FILTERS = "pref_logs_level_filters"
        const val KEY_LOGS_PID_FILTER = "pref_logs_pid_filter"
        const val KEY_LOGS_DISPLAY_LIMIT = "pref_logs_display_limit"
        const val KEY_LOGS_EXPANDED = "pref_logs_expanded"
        const val KEY_KEEP_SCREEN_ON = "pref_keep_screen_on"
        const val KEY_SECRETS_ONLY = "pref_secrets_only"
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
