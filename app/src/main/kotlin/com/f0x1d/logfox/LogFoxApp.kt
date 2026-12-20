package com.f0x1d.logfox

import android.app.Application
import android.content.Context
import android.content.Intent
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.preference.PreferenceManager
import coil.ImageLoader
import coil.ImageLoaderFactory
import com.f0x1d.logfox.core.context.notificationManagerCompat
import com.f0x1d.logfox.core.logging.TimberFileTree
import com.f0x1d.logfox.core.tea.SideEffectPersistenceProvider
import com.f0x1d.logfox.data.SharedPreferencesSideEffectPersistence
import com.f0x1d.logfox.feature.crashes.api.data.cleanupLegacyCrashChannels
import com.f0x1d.logfox.feature.notifications.api.LOGGING_STATUS_CHANNEL_ID
import com.f0x1d.logfox.feature.notifications.api.MCP_SERVER_CHANNEL_ID
import com.f0x1d.logfox.feature.notifications.api.RECORDING_STATUS_CHANNEL_ID
import com.f0x1d.logfox.feature.preferences.api.data.UISettingsRepository
import com.f0x1d.logfox.feature.strings.Strings
import com.f0x1d.logfox.mcp.impl.McpServerService
import com.f0x1d.logfox.orientation.RotationController
import com.f0x1d.logfox.startup.StartupGuard
import com.google.android.material.color.DynamicColors
import com.google.android.material.color.DynamicColorsOptions
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Provider

@HiltAndroidApp
class LogFoxApp : Application(), ImageLoaderFactory {
    @Inject
    lateinit var uiSettingsRepository: UISettingsRepository

    @Inject
    lateinit var imageLoaderProvider: Provider<ImageLoader>

    @Inject
    lateinit var timberFileTree: TimberFileTree

    @Inject
    lateinit var rotationController: RotationController

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun attachBaseContext(base: Context?) {
        super.attachBaseContext(base)

        // Installed here, before @HiltAndroidApp's generated onCreate() performs the field
        // injection: a failure inside that generated code is one of the ways the process used
        // to die before the first frame, and it left no trace at all.
        runCatching { StartupGuard.installCrashHandler(this) }
    }

    /**
     * Every step below runs through [StartupGuard.step]: a dependency that cannot be created
     * (or a class R8 removed) is logged and skipped instead of closing the app before the first
     * frame. In safe mode the optional steps are skipped entirely.
     */
    override fun onCreate() {
        super.onCreate()

        // Must be the very first thing: installs the crash reporter and reads the failed-launch
        // counter that decides whether this launch runs in safe mode.
        StartupGuard.install(this)

        // Reliable side effects (a failed export, "go to this crash") must outlive a process
        // death: the TEA module cannot touch a Context, so the application installs the store
        StartupGuard.step("sideEffectPersistence") {
            SideEffectPersistenceProvider.install { namespace ->
                SharedPreferencesSideEffectPersistence(this, namespace)
            }
        }

        // Planted in release builds too: this app is a log viewer, and with nothing planted
        // every Timber call in the terminal/Shizuku/MCP/logging-service code was a no-op.
        // (The file tree stays opt-in: it writes to disk on every line.)
        StartupGuard.step("timber") {
            Timber.plant(if (LOGGING_ENABLED) timberFileTree else Timber.DebugTree())
            Timber.d("onCreate")
        }

        // "MCP server is running" lives in SharedPreferences and is only cleared on a clean
        // stop. After a force-stop or update it stayed true, so Settings kept showing a
        // running server with a link that could not work.
        StartupGuard.step("mcpRunningFlag") {
            PreferenceManager.getDefaultSharedPreferences(this)
                .edit()
                .putBoolean(PREF_MCP_SERVER_RUNNING, false)
                .apply()
        }

        // Older builds created one crash notification channel per (type, package). Those
        // channels, their groups and their notifications are removed once on startup.
        StartupGuard.step("legacyCrashChannels") {
            cleanupLegacyCrashChannels()
        }

        if (!StartupGuard.isSafeMode) {
            StartupGuard.step("nightMode") {
                AppCompatDelegate.setDefaultNightMode(uiSettingsRepository.nightTheme().value)
            }

            StartupGuard.step("rotation") {
                rotationController.bind(this)
                appScope.launch {
                    uiSettingsRepository.orientationMode().collect { mode ->
                        rotationController.onModeChanged(mode)
                    }
                }
            }

            StartupGuard.step("dynamicColors") {
                DynamicColors.applyToActivitiesIfAvailable(
                    this,
                    DynamicColorsOptions
                        .Builder()
                        .setPrecondition { _, _ -> uiSettingsRepository.monetEnabled().value }
                        .build(),
                )
            }
        }

        StartupGuard.step("notificationChannels") {
            createNotificationChannels()
        }

        if (!StartupGuard.isSafeMode) {
            StartupGuard.step("mcpServer") {
                setupMcpServer()
            }
        }

        StartupGuard.stage("application_ready")
    }

    override fun newImageLoader(): ImageLoader = imageLoaderProvider.get()

    /**
     * Each channel is built on its own: one broken string resource used to abort the whole
     * block, leaving [McpServerService] without its channel - and `startForeground` with a
     * missing channel kills the process during launch.
     */
    private fun createNotificationChannels() {
        notificationManagerCompat.apply {
            val channels = buildList {
                runCatching {
                    add(
                        NotificationChannelCompat
                            .Builder(
                                LOGGING_STATUS_CHANNEL_ID,
                                NotificationManagerCompat.IMPORTANCE_MIN,
                            )
                            .setName(getString(Strings.logging_status))
                            .setShowBadge(false)
                            .build(),
                    )
                }.onFailure { Timber.w(it, "failed to build the logging status channel") }

                runCatching {
                    add(
                        NotificationChannelCompat
                            .Builder(
                                RECORDING_STATUS_CHANNEL_ID,
                                NotificationManagerCompat.IMPORTANCE_DEFAULT,
                            )
                            .setName(getString(Strings.recording_status))
                            .setLightsEnabled(false)
                            .setVibrationEnabled(false)
                            .setSound(null, null)
                            .build(),
                    )
                }.onFailure { Timber.w(it, "failed to build the recording status channel") }

                runCatching {
                    add(
                        NotificationChannelCompat
                            .Builder(
                                MCP_SERVER_CHANNEL_ID,
                                NotificationManagerCompat.IMPORTANCE_LOW,
                            )
                            .setName(getString(Strings.mcp_server_notification_channel))
                            .setDescription(getString(Strings.mcp_server_notification_desc))
                            .setShowBadge(false)
                            .build(),
                    )
                }.onFailure { Timber.w(it, "failed to build the MCP server channel") }
            }

            if (channels.isNotEmpty()) {
                createNotificationChannelsCompat(channels)
            }
        }
    }

    /**
     * Starts MCP server on app launch when it is enabled in settings.
     */
    private fun setupMcpServer() {
        val preferences = PreferenceManager.getDefaultSharedPreferences(this)

        if (!preferences.contains(PREF_MCP_SERVER_ENABLED_DEFAULT_V2)) {
            preferences.edit().apply {
                // Only fill in a default for users who never made a choice. The default is
                // OFF: an MCP server that listens on the LAN and hands out logcat to whoever
                // finds the port must be opt-in, not something a fresh install starts.
                // Existing users already have the key and keep whatever they chose.
                if (!preferences.contains(McpServerService.PREF_MCP_SERVER_ENABLED)) {
                    putBoolean(McpServerService.PREF_MCP_SERVER_ENABLED, false)
                }

                putBoolean(PREF_MCP_SERVER_ENABLED_DEFAULT_V2, true)
            }.apply()
        }

        val enabled = preferences.getBoolean(McpServerService.PREF_MCP_SERVER_ENABLED, false)

        if (!enabled) {
            return
        }

        runCatching {
            ContextCompat.startForegroundService(this, Intent(this, McpServerService::class.java))
        }.onFailure {
            Timber.e(it, "failed to start MCP server")
        }
    }

    companion object {
        private const val LOGGING_ENABLED = false

        private const val PREF_MCP_SERVER_ENABLED_DEFAULT_V2 = "pref_mcp_server_enabled_default_v2"
        private const val PREF_MCP_SERVER_RUNNING = "pref_mcp_server_running"
    }
}
