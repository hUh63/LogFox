package com.f0x1d.logfox.mcp.impl

import android.app.Notification
import android.content.Intent
import android.content.SharedPreferences
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import androidx.preference.PreferenceManager
import com.f0x1d.logfox.core.context.OPEN_APP_INTENT_ID
import com.f0x1d.logfox.core.context.makeServicePendingIntent
import com.f0x1d.logfox.core.ui.icons.Icons
import com.f0x1d.logfox.feature.logging.presentation.service.MainActivityPendingIntentProvider
import com.f0x1d.logfox.feature.notifications.api.MCP_SERVER_CHANNEL_ID
import com.f0x1d.logfox.feature.strings.Strings
import com.f0x1d.logfox.mcp.api.McpServerManager
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject

/**
 * Foreground service hosting the MCP server, so that it survives while
 * LogFox is in background.
 */
@AndroidEntryPoint
class McpServerService : LifecycleService() {

    companion object {
        const val ACTION_STOP_SERVER = "mcp.STOP_SERVER"
        const val ACTION_RESTART_SERVER = "mcp.RESTART_SERVER"

        const val DEFAULT_PORT = McpServerManager.DEFAULT_PORT

        const val PREF_MCP_SERVER_ENABLED = "pref_mcp_server_enabled"
        const val PREF_MCP_SERVER_PORT = "pref_mcp_server_port"

        private const val NOTIFICATION_ID = 8765

        private const val RESTART_DELAY_MS = 250L
    }

    @Inject
    lateinit var mcpServerManager: McpServerManager

    @Inject
    lateinit var mainActivityPendingIntentProvider: MainActivityPendingIntentProvider

    // The notification used to claim "running on port N" even when the port was busy and
    // nothing was listening, so the user could not tell a failed start from a working one
    private var startFailed = false

    override fun onCreate() {
        super.onCreate()

        Timber.d("[MCP] Service onCreate() called")

        // A missing notification channel or icon used to make this throw, and a throwing
        // onCreate kills the whole process with RemoteServiceException - right after the user
        // tapped the icon. Without a foreground notification the service cannot keep running
        // anyway, so stop quietly instead of taking the app down.
        val foregroundStarted = runCatching { startForeground(NOTIFICATION_ID, notification()) }
            .onFailure { Timber.e(it, "[MCP] Failed to enter the foreground, stopping the service") }
            .isSuccess

        if (!foregroundStarted) {
            stopSelf()

            return
        }

        // The system may restart the service (START_STICKY) even after the user
        // disabled the server, so the preference is verified here as well.
        if (!preferences().getBoolean(PREF_MCP_SERVER_ENABLED, false)) {
            Timber.i("[MCP] Server is disabled in settings, stopping service")

            stopSelf()

            return
        }

        lifecycleScope.launch {
            Timber.d("[MCP] Launching coroutine to start server...")

            startServer()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)

        // startForegroundService() (Application.onCreate, the settings toggle) must be
        // followed by startForeground() within 5 seconds on EVERY start - also when the
        // service instance already exists and onCreate is not called again. Otherwise the
        // process is killed with ForegroundServiceDidNotStartInTimeException.
        runCatching { startForeground(NOTIFICATION_ID, notification()) }
            .onFailure { Timber.w(it, "[MCP] Failed to post the foreground notification") }

        when (intent?.action) {
            ACTION_STOP_SERVER -> {
                Timber.i("[MCP] Received stop server action, calling stopSelf()")

                // Stopping from the notification also disables the server: otherwise
                // Application.onCreate started it again on the next process start, so
                // "stop" did not stick and there was no other way to turn it off
                runCatching {
                    preferences().edit()
                        .putBoolean(PREF_MCP_SERVER_ENABLED, false)
                        .apply()
                }

                lifecycleScope.launch {
                    stopServer()

                    stopSelf()
                }
            }

            ACTION_RESTART_SERVER -> {
                Timber.i("[MCP] Received restart server action")

                // A port changed in settings must be picked up by the restart
                cachedPort = null

                lifecycleScope.launch {
                    stopServer()

                    delay(RESTART_DELAY_MS)

                    startServer()
                }
            }

            else -> Timber.d("[MCP] Service started with action: ${intent?.action}")
        }

        return START_STICKY
    }

    override fun onDestroy() {
        Timber.d("[MCP] Service onDestroy() called")

        // lifecycleScope is cancelled right after this method, so the server has to be
        // shut down synchronously here - otherwise the socket would stay bound.
        runCatching { mcpServerManager.stopNow() }
            .onFailure { Timber.e(it, "[MCP] Failed to stop server") }

        super.onDestroy()
    }

    private suspend fun startServer() {
        val started = runCatching { mcpServerManager.start(configuredPort()) }
            .onFailure { Timber.e(it, "[MCP] Failed to start server") }
            .isSuccess && mcpServerManager.isRunning

        startFailed = !started

        runCatching {
            NotificationManagerCompat.from(this)
                .notify(NOTIFICATION_ID, notification())
        }
    }

    private suspend fun stopServer() {
        runCatching { mcpServerManager.stop() }
            .onFailure { Timber.e(it, "[MCP] Failed to stop server") }
    }

    private fun preferences(): SharedPreferences = PreferenceManager.getDefaultSharedPreferences(this)

    // notification() runs on the main thread on every start, and the first SharedPreferences
    // read may hit disk (StrictMode diskRead). Cached instead of re-read per notification.
    @Volatile
    private var cachedPort: Int? = null

    private fun configuredPort(): Int {
        cachedPort?.let { return it }

        val port = preferences().getInt(PREF_MCP_SERVER_PORT, DEFAULT_PORT)
        val value = if (port < 1024 || port > 65535) DEFAULT_PORT else port

        cachedPort = value

        return value
    }

    private fun notification(): Notification =
        NotificationCompat.Builder(this, MCP_SERVER_CHANNEL_ID)
            .setContentTitle(getString(Strings.mcp_server_notification_title))
            .setContentText(
                if (startFailed) {
                    getString(Strings.mcp_server_notification_failed, configuredPort())
                } else {
                    getString(Strings.mcp_server_notification_text, configuredPort())
                },
            )
            .setSmallIcon(Icons.ic_logfox)
            .setOngoing(true)
            .setContentIntent(mainActivityPendingIntentProvider.provide(OPEN_APP_INTENT_ID))
            .addAction(
                Icons.ic_clear,
                getString(Strings.mcp_server_stop),
                makeServicePendingIntent<McpServerService>(NOTIFICATION_ID + 1) {
                    action = ACTION_STOP_SERVER
                },
            )
            .build()
}
