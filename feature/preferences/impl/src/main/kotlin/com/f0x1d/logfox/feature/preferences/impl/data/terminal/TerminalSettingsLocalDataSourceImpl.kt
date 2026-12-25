package com.f0x1d.logfox.feature.preferences.impl.data.terminal

import android.content.Context
import com.f0x1d.logfox.core.di.IODispatcher
import com.f0x1d.logfox.feature.preferences.impl.base.BasePreferences
import com.f0x1d.logfox.feature.preferences.impl.base.LazyMigratedPreference
import com.f0x1d.logfox.feature.terminals.api.base.TerminalType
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
internal class TerminalSettingsLocalDataSourceImpl @Inject constructor(
    @ApplicationContext context: Context,
    @IODispatcher private val ioDispatcher: CoroutineDispatcher,
) : BasePreferences(context),
    TerminalSettingsLocalDataSource {

    private val migrationLock = Any()

    @Volatile
    private var migrationDone = false

    private val migrationScope = CoroutineScope(SupervisorJob() + ioDispatcher)

    init {
        // Pre-warm the one-shot migration on IO only. Hilt constructs this @Singleton on the
        // Main thread, so init must never synchronously load the whole SharedPreferences XML.
        migrationScope.launch {
            runCatching { ensureMigratedSuspend() }
        }
    }

    private fun migrateTerminalIndexToType() {
        if (migrationDone) return

        synchronized(migrationLock) {
            if (migrationDone) return

            val oldKey = "pref_selected_terminal_index"
            val newKey = KEY_SELECTED_TERMINAL_TYPE
            val prefs = sharedPreferences

            if (prefs.contains(oldKey) && !prefs.contains(newKey)) {
                val oldIndex = prefs.getInt(oldKey, 0)
                val terminalType = when (oldIndex) {
                    0 -> TerminalType.Default
                    1 -> TerminalType.Root
                    2 -> TerminalType.Shizuku
                    else -> TerminalType.Default
                }
                val committed = runCatching {
                    prefs.edit()
                        .putString(newKey, terminalType.key)
                        .remove(oldKey)
                        .commit()
                }.getOrDefault(false)

                if (!committed) return
            }

            // Initialise the cached Preference (and SharedPreferences itself) on the IO thread.
            selectedTerminalTypePreferenceInternal
            migrationDone = true
        }
    }

    private suspend fun ensureMigratedSuspend() {
        if (migrationDone) return
        withContext(ioDispatcher) {
            migrateTerminalIndexToType()
        }
    }

    private fun ensureMigratedBlocking() {
        if (migrationDone) return
        runBlocking { ensureMigratedSuspend() }
    }

    private val selectedTerminalTypePreferenceInternal: Preference<String> by lazy {
        stringPreference(
            key = KEY_SELECTED_TERMINAL_TYPE,
            defaultValue = TerminalType.Default.key,
        )
    }

    private val selectedTerminalTypePreference: Preference<String> by lazy {
        LazyMigratedPreference(
            delegate = { selectedTerminalTypePreferenceInternal },
            isMigrated = { migrationDone },
            migrateBlocking = { ensureMigratedBlocking() },
            migrateSuspend = { ensureMigratedSuspend() },
        )
    }

    override fun selectedTerminalTypeKey(): Preference<String> = selectedTerminalTypePreference

    override fun fallbackToDefaultTerminal(): Preference<Boolean> = booleanPreference(
        key = KEY_FALLBACK_TO_DEFAULT_TERMINAL,
        defaultValue = true,
    )

    private companion object {
        const val KEY_SELECTED_TERMINAL_TYPE = "pref_selected_terminal_type"
        const val KEY_FALLBACK_TO_DEFAULT_TERMINAL = "pref_fallback_to_default_terminal"
    }

    override fun flushToDisk(): Boolean {
        ensureMigratedBlocking()
        return sharedPreferences.edit().commit()
    }

}
