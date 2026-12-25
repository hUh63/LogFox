package com.f0x1d.logfox

import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.util.Log
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.preference.PreferenceManager
import coil.ImageLoader
import coil.ImageLoaderFactory
import com.f0x1d.logfox.activitychain.ActivityChainStore
import com.f0x1d.logfox.crashselfcheck.DropboxCrashAutoSync
import com.f0x1d.logfox.feature.terminals.api.domain.GetSelectedTerminalUseCase
import com.f0x1d.logfox.links.LinkEventStore
import com.f0x1d.logfox.sensitive.SensitiveEventStore
import com.f0x1d.logfox.core.context.notificationManagerCompat
import com.f0x1d.logfox.core.logging.TimberFileTree
import com.f0x1d.logfox.core.tea.SideEffectPersistenceProvider
import com.f0x1d.logfox.data.SharedPreferencesSideEffectPersistence
import com.f0x1d.logfox.feature.crashes.api.data.cleanupLegacyCrashChannels
import com.f0x1d.logfox.feature.notifications.api.ADB_PAIRING_CHANNEL_ID
import com.f0x1d.logfox.feature.notifications.api.LOGGING_STATUS_CHANNEL_ID
import com.f0x1d.logfox.feature.notifications.api.MCP_SERVER_CHANNEL_ID
import com.f0x1d.logfox.feature.notifications.api.RECORDING_STATUS_CHANNEL_ID
import com.f0x1d.logfox.feature.preferences.api.data.UISettingsRepository
import com.f0x1d.logfox.feature.strings.Strings
import com.f0x1d.logfox.mcp.impl.McpServerService
import com.f0x1d.logfox.net.proxy.HttpCaptureState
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

    @Inject
    lateinit var activityChainStore: ActivityChainStore

    @Inject
    lateinit var sensitiveEventStore: SensitiveEventStore

    @Inject
    lateinit var linkEventStore: LinkEventStore

    @Inject
    lateinit var dropboxCrashAutoSync: DropboxCrashAutoSync

    @Inject
    lateinit var getSelectedTerminalUseCase: GetSelectedTerminalUseCase

    /**
     * The `http_proxy` backup left on disk by a killed capture lives in this state (it also
     * owns the backup key in SharedPreferences). Used by the `proxyRepair` startup step.
     */
    @Inject
    lateinit var httpCaptureState: HttpCaptureState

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
        //
        // Release used to plant the debug tree, which writes every `v`/`d`/`i` call to logcat:
        // a log viewer that floods logcat with its own lines (and proguard cannot strip the
        // calls - `assumenosideeffects` for Timber is what would do that, see the report).
        // Debug keeps the full tree, release only what a bug report needs: warnings and errors.
        // (The file tree stays opt-in: it writes to disk on every line.)
        StartupGuard.step("timber") {
            when {
                LOGGING_ENABLED -> Timber.plant(timberFileTree)
                isDebuggableBuild -> Timber.plant(Timber.DebugTree())
                else -> Timber.plant(WarnAndErrorTree())
            }

            Timber.d("onCreate")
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

        // Everything below reads and writes the default SharedPreferences and/or calls into the
        // NotificationManager - none of it is needed before the first frame, and all of it was
        // synchronous IO on the main thread of a cold start.
        //
        // It has to run *after* the channels above: [McpServerService] does `startForeground` on
        // MCP_SERVER_CHANNEL_ID and a missing channel kills the process, so this coroutine is
        // launched only once the channels are in place.
        appScope.launch(Dispatchers.IO) {
            StartupGuard.step("proxyRepair") {
                repairLegacyProxyBackup()
            }

            // Older builds created one crash notification channel per (type, package). Those
            // channels, their groups and their notifications are removed once - the marker
            // below keeps this from walking every channel of the app on every start.
            StartupGuard.step("legacyCrashChannels") {
                cleanupLegacyCrashChannelsOnce()
            }

            // "MCP server is running" lives in SharedPreferences and is only cleared on a clean
            // stop. After a force-stop or update it stayed true, so Settings kept showing a
            // running server with a link that could not work.
            StartupGuard.step("mcpRunningFlag") {
                PreferenceManager.getDefaultSharedPreferences(this@LogFoxApp)
                    .edit()
                    .putBoolean(PREF_MCP_SERVER_RUNNING, false)
                    .apply()
            }

            if (!StartupGuard.isSafeMode) {
                StartupGuard.step("mcpServer") {
                    setupMcpServer()
                }
            }
        }

        if (!StartupGuard.isSafeMode) {
            // The activity chains are built from the log stream the app already collects, so the
            // collector starts with the process: a launch that happened before the screen (or the
            // MCP tool) was opened would otherwise be lost, because the lines are gone from the
            // buffer by the time anyone looks.
            StartupGuard.step("activityChain") {
                activityChainStore.start()
            }

            StartupGuard.step("sensitiveEvents") {
                sensitiveEventStore.start()
            }

            StartupGuard.step("linkEvents") {
                linkEventStore.start()
            }

            // Only runs when the user enabled it in Settings -> Crashes; it needs a privileged
            // terminal, so it must never run on the main thread or block start-up.
            StartupGuard.step("dropboxCrashAutoSync") {
                appScope.launch(Dispatchers.IO) {
                    runCatching { dropboxCrashAutoSync.runIfEnabled() }
                }
            }
        }

        StartupGuard.stage("application_ready")
    }

    /** True for a debug build; `BuildConfig` is not generated for this module. */
    private val isDebuggableBuild: Boolean
        get() = (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0

    override fun newImageLoader(): ImageLoader = imageLoaderProvider.get()

    /**
     * Each channel is built on its own: one broken string resource used to abort the whole
     * block, leaving [McpServerService] without its channel - and `startForeground` with a
     * missing channel kills the process during launch.
     *
     * Re-creating them on every cold start is three binder calls into the NotificationManager
     * for channels that are already there, so a version marker gates it: [CHANNELS_VERSION] has
     * to be bumped whenever a channel is added or its importance/name changes. (A system locale
     * change is the one case where the old name stays visible until the marker is bumped: the
     * name is stored on the channel by the system at creation time.)
     */
    private fun createNotificationChannels() {
        val preferences = PreferenceManager.getDefaultSharedPreferences(this)

        if (preferences.getInt(PREF_CHANNELS_VERSION, 0) >= CHANNELS_VERSION) return

        var created = 0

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

                runCatching {
                    add(
                        NotificationChannelCompat
                            .Builder(
                                ADB_PAIRING_CHANNEL_ID,
                                NotificationManagerCompat.IMPORTANCE_HIGH,
                            )
                            .setName(getString(Strings.adb_pairing_channel_name))
                            .setDescription(getString(Strings.adb_pairing_channel_desc))
                            .setShowBadge(true)
                            .build(),
                    )
                }.onFailure { Timber.w(it, "failed to build the ADB pairing channel") }
            }

            if (channels.isNotEmpty()) {
                createNotificationChannelsCompat(channels)
            }

            created = channels.size
        }

        // Only when every channel was built: a channel whose string resource is broken has to be
        // retried on the next start instead of being skipped as "already created" forever.
        if (created == CHANNELS_COUNT) {
            preferences.edit().putInt(PREF_CHANNELS_VERSION, CHANNELS_VERSION).apply()
        }
    }

    /**
     * [cleanupLegacyCrashChannels] walks every channel, group and live notification of the app
     * through the NotificationManager. It is a one-shot migration, so a marker keeps it from
     * being repeated on every cold start.
     */
    private fun cleanupLegacyCrashChannelsOnce() {
        val preferences = PreferenceManager.getDefaultSharedPreferences(this)

        if (preferences.getBoolean(PREF_LEGACY_CRASH_CHANNELS_CLEANED, false)) return

        cleanupLegacyCrashChannels()

        preferences.edit().putBoolean(PREF_LEGACY_CRASH_CHANNELS_CLEANED, true).apply()
    }

    /**
     * Restores the system `http_proxy` value a killed capture left behind.
     *
     * The backup lives on disk (see [HttpCaptureState]). Only the proxy module can put the value
     * back because that needs a terminal, and [HttpCaptureState.repairIfNeeded] is a suspend
     * function - this step runs on the IO dispatcher already, so it blocks that worker for at
     * most the restore timeout instead of the main thread. Nothing is written unless a backup is
     * actually left over, so the common path is a single StateFlow read.
     */
    private fun repairLegacyProxyBackup() {
        val state = httpCaptureState

        if (state.backup.value == null) return

        runCatching {
            kotlinx.coroutines.runBlocking {
                val terminal = getSelectedTerminalUseCase()
                state.repairIfNeeded(terminal)
            }
        }.onFailure { throwable ->
            Timber.w(throwable, "proxyRepair failed")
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

        /** Bump when a channel is added, or its name/importance/description changes. */
        private const val CHANNELS_VERSION = 2
        private const val PREF_CHANNELS_VERSION = "pref_channels_version"

        /** Number of channels [createNotificationChannels] is supposed to build. */
        private const val CHANNELS_COUNT = 4

        private const val PREF_LEGACY_CRASH_CHANNELS_CLEANED = "pref_legacy_crash_channels_cleaned"

    }
}

/**
 * Release tree: warnings and errors only.
 *
 * The debug tree logs every priority, which in a log viewer means logcat is filled with the
 * app's own debug chatter - the very thing the user opened the app to read. The platform calls
 * are kept instead of a no-op tree so a warning from a terminal, Shizuku or the MCP server is
 * still visible in a bug report.
 */
private class WarnAndErrorTree : Timber.Tree() {

    override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
        if (priority < Log.WARN) return

        val text = if (t != null) "$message\n${Log.getStackTraceString(t)}" else message

        Log.println(priority, tag ?: DEFAULT_TAG, text)
    }

    private companion object {
        const val DEFAULT_TAG = "LogFox"
    }
}
