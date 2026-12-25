package com.f0x1d.logfox.feature.preferences.impl.data.logs

import android.content.Context
import com.f0x1d.logfox.core.di.IODispatcher
import com.f0x1d.logfox.feature.preferences.api.data.LogsSettingsRepository
import com.f0x1d.logfox.feature.preferences.impl.base.BasePreferences
import com.f0x1d.logfox.feature.preferences.impl.base.LazyMigratedPreference
import com.fredporciuncula.flow.preferences.Preference
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
internal class LogsSettingsLocalDataSourceImpl @Inject constructor(
    @ApplicationContext context: Context,
    @IODispatcher private val ioDispatcher: CoroutineDispatcher,
) : BasePreferences(context),
    LogsSettingsLocalDataSource {

    /** Guards [migrateLegacyDisplayLimit] against two threads running it at the same time. */
    private val migrationLock = Any()

    @Volatile
    private var migrationDone = false

    private val migrationScope = CoroutineScope(SupervisorJob() + ioDispatcher)

    init {
        // Run the one-shot migration on IO at pre-initialization: never touch the disk on the
        // Main thread when Hilt constructs this singleton.
        migrationScope.launch {
            runCatching { ensureMigratedSuspend() }
        }
    }

    /**
     * Moves the old numeric defaults to "unlimited" - once.
     *
     * Runs only on [ioDispatcher] (pre-warmed above or awaited on the IO dispatcher by the
     * first read/collection). Once [migrationDone] is true the fast path in [logsDisplayLimit]
     * reads the cached in-memory value without locks or disk I/O.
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

                // Only mark the migration done when the marker really reached the disk.
                val committed = runCatching {
                    editor.putBoolean(KEY_LOGS_DISPLAY_LIMIT_MIGRATED, true).commit()
                }.getOrDefault(false)

                if (!committed) return
            }

            // Warm the underlying Preference (and SharedPreferences XML load) on IO so later
            // Main-thread .get() reads are pure memory lookups.
            logsDisplayLimitPreferenceInternal
            migrationDone = true
        }
    }

    private suspend fun ensureMigratedSuspend() {
        if (migrationDone) return
        withContext(ioDispatcher) {
            migrateLegacyDisplayLimit()
        }
    }

    private fun ensureMigratedBlocking() {
        if (migrationDone) return
        runBlocking { ensureMigratedSuspend() }
    }

    private val logsDisplayLimitPreferenceInternal: Preference<Int> by lazy {
        intPreference(
            key = KEY_LOGS_DISPLAY_LIMIT,
            defaultValue = LogsSettingsRepository.LOGS_DISPLAY_LIMIT_DEFAULT,
        )
    }

    private val logsDisplayLimitPreference: Preference<Int> by lazy {
        LazyMigratedPreference(
            delegate = { logsDisplayLimitPreferenceInternal },
            isMigrated = { migrationDone },
            migrateBlocking = { ensureMigratedBlocking() },
            migrateSuspend = { ensureMigratedSuspend() },
        )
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
        // Zero I/O here: called from PreferencesUIViewModel's constructor on the Main thread.
        // Returns a cached wrapper; migration is pre-warmed on IO and completed before first read.
        return logsDisplayLimitPreference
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
