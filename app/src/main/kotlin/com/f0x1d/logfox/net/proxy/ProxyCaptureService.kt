package com.f0x1d.logfox.net.proxy

import android.app.Notification
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.f0x1d.logfox.core.context.makeActivityPendingIntent
import com.f0x1d.logfox.core.context.makeServicePendingIntent
import com.f0x1d.logfox.core.context.sendService
import com.f0x1d.logfox.core.ui.icons.Icons
import com.f0x1d.logfox.feature.strings.Strings
import com.f0x1d.logfox.feature.terminals.api.domain.GetSelectedTerminalUseCase
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import javax.inject.Inject

/**
 * Foreground service that runs the local HTTP proxy for as long as the user wants to capture.
 *
 * Starting it: binds [HttpProxyServer] on a loopback port, remembers the current
 * `http_proxy` value and points the system proxy at the local port through the selected
 * terminal (root / Shizuku / ADB). Stopping it (or the process dying) puts the remembered value
 * back - a device left pointing at a dead local port has no network at all, so the restore
 * happens in every exit path and is idempotent.
 *
 * `START_NOT_STICKY`: a restart without the user asking for it would re-point the system proxy
 * with no UI behind it.
 */
@AndroidEntryPoint
class ProxyCaptureService : LifecycleService() {

    companion object {
        const val ACTION_STOP = "http_proxy.STOP"

        /** SharedPreferences key holding the `http_proxy` value read before the capture. */
        const val PREF_HTTP_PROXY_BACKUP = "pref_http_proxy_backup"

        const val CHANNEL_ID = "http_proxy_capture"

        private const val NOTIFICATION_ID = 14701

        /** PendingIntent request codes (must not collide with the other notifications). */
        private const val CONTENT_INTENT_ID = 14702
        private const val STOP_INTENT_ID = 14703

        /** How long the background restore started by `onDestroy` may take. */
        private const val RESTORE_TIMEOUT_MS = 3_000L

        /**
         * Runs the restore that `onDestroy` starts. Deliberately not the service's own scope:
         * `lifecycleScope` is cancelled the moment `onDestroy` returns and this work has to be
         * able to finish afterwards.
         */
        private val restoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        /** Starts the capture (the service validates the terminal itself). */
        fun start(context: Context) {
            runCatching {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, ProxyCaptureService::class.java),
                )
            }.onFailure { Timber.w(it, "failed to start the HTTP proxy service") }
        }

        /** Asks the running service to stop and restore the system proxy. */
        fun stop(context: Context) {
            runCatching { context.sendService<ProxyCaptureService>(ACTION_STOP) }
                .onFailure { Timber.w(it, "failed to stop the HTTP proxy service") }
        }
    }

    @Inject
    lateinit var store: HttpTransactionStore

    @Inject
    lateinit var state: HttpCaptureState

    @Inject
    lateinit var proxySystemSettings: ProxySystemSettings

    @Inject
    lateinit var getSelectedTerminalUseCase: GetSelectedTerminalUseCase

    /** Serialises start/stop: both come from different sources (intent, notification, destroy). */
    private val captureMutex = Mutex()

    @Volatile
    private var server: HttpProxyServer? = null

    @Volatile
    private var started = false

    override fun onCreate() {
        super.onCreate()

        ensureChannel()

        // A missing channel or icon used to kill the process with RemoteServiceException
        val foregroundStarted = runCatching { startForeground(NOTIFICATION_ID, buildNotification()) }
            .onFailure { Timber.e(it, "failed to enter the foreground, stopping the capture") }
            .isSuccess

        if (!foregroundStarted) {
            stopSelf()

            return
        }

        lifecycleScope.launch { startCapture() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)

        // Required on every start, also when the instance already exists (onCreate is not
        // called again) - otherwise the process is killed with
        // ForegroundServiceDidNotStartInTimeException
        runCatching { startForeground(NOTIFICATION_ID, buildNotification()) }
            .onFailure { Timber.w(it, "failed to post the foreground notification") }

        if (intent?.action == ACTION_STOP) {
            lifecycleScope.launch {
                stopCapture()

                stopSelf()
            }
        }

        return START_NOT_STICKY
    }

    override fun onDestroy() {
        // The listener and the pools are ours: they are stopped synchronously. The system proxy
        // is NOT: `settings put` goes through a root / Shizuku / ADB shell (a binder round trip
        // that can take seconds), so it is restored on an IO scope that outlives the service.
        // The main thread used to be blocked here for up to RESTORE_TIMEOUT_MS.
        runCatching { server?.stop() }
        server = null
        started = false

        state.stopped()

        restoreAsync()

        runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
        runCatching { NotificationManagerCompat.from(this).cancel(NOTIFICATION_ID) }

        super.onDestroy()
    }

    // ---------------------------------------------------------------- start / stop

    private suspend fun startCapture() {
        captureMutex.withLock {
            if (started) return@withLock

            val terminal = runCatching { getSelectedTerminalUseCase() }.getOrNull()

            if (terminal == null) {
                fail(getString(Strings.http_proxy_error_no_terminal))

                return@withLock
            }

            // ensureAccess (not isSupported): starting the capture is an explicit user action,
            // so the backend is allowed to show its own access prompt
            val access = runCatching { terminal.ensureAccess() }.getOrDefault(false)

            if (!access) {
                fail(getString(Strings.http_proxy_error_no_terminal))

                return@withLock
            }

            // A backup left behind by a killed process must be put back before a new one is
            // taken, otherwise the dead local address would be stored as the original
            val leftover = state.backup.value

            if (leftover != null) {
                val restored = proxySystemSettings.restore(terminal, leftover)

                if (!restored.isSuccessful) {
                    fail(
                        getString(
                            Strings.http_proxy_error_terminal,
                            restored.errorOutput.trim().ifEmpty { "exit code ${restored.exitCode}" },
                        ),
                    )

                    return@withLock
                }

                withContext(Dispatchers.IO) { state.clearBackup() }
            }

            val current = proxySystemSettings.read(terminal)

            if (current.error != null) {
                fail(getString(Strings.http_proxy_error_terminal, current.error))

                return@withLock
            }

            val original = ProxySystemSettings.restoreValue(current.value ?: ProxySystemSettings.UNSET_VALUE)

            // Written to disk synchronously and BEFORE `settings put` below: the process may be
            // killed between the two, and a device left on our loopback port without a backup on
            // disk has no network at all and nothing to repair it from. Both the commit and the
            // socket bind run on IO so the main thread is never blocked by disk or networking.
            val backedUp = withContext(Dispatchers.IO) { state.saveBackup(original) }

            if (!backedUp) {
                fail(
                    getString(
                        Strings.http_proxy_error_proxy,
                        "the original proxy backup could not be written to disk",
                    ),
                )

                return@withLock
            }

            val proxyServer = HttpProxyServer(store)

            val port = try {
                withContext(Dispatchers.IO) { proxyServer.start() }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (e: Exception) {
                Timber.e(e, "failed to bind the local proxy")

                withContext(Dispatchers.IO) { state.clearBackup() }
                fail(getString(Strings.http_proxy_error_server, e.message ?: e.javaClass.simpleName))

                return@withLock
            }

            server = proxyServer

            val written = proxySystemSettings.set(terminal, port)

            if (!written.isSuccessful) {
                try {
                    withContext(Dispatchers.IO) { proxyServer.stop() }
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (error: Exception) {
                    Timber.w(error, "failed to stop the local proxy after a failed set")
                }
                server = null

                // Nothing was changed on the device, but the backup has to go back anyway.
                // Only clear it when the restore actually succeeded: otherwise keep it on disk
                // (and tell the user to restore manually) so a process kill can still be repaired.
                val details = written.errorOutput.trim().ifEmpty { "exit code ${written.exitCode}" }
                val restored = proxySystemSettings.restore(terminal, original)

                if (restored.isSuccessful) {
                    withContext(Dispatchers.IO) { state.clearBackup() }
                } else {
                    Timber.w("failed to restore the system proxy after set failed: %s", restored.errorOutput)
                }

                val message = getString(Strings.http_proxy_error_proxy, details) +
                    if (restored.isSuccessful) {
                        ""
                    } else {
                        "\n" + getString(Strings.http_proxy_repair) + " (" +
                            getString(Strings.http_proxy_status_backup, state.backup.value.orEmpty()) + ")"
                    }

                fail(message)

                return@withLock
            }

            started = true

            state.started(port)
            publishNotification()

            Timber.i("HTTP proxy capture started on port %d", port)
        }
    }

    private suspend fun stopCapture() {
        captureMutex.withLock {
            runCatching { server?.stop() }
            server = null
            started = false

            val original = state.backup.value ?: return@withLock

            val terminal = runCatching { getSelectedTerminalUseCase() }.getOrNull()

            if (terminal == null) {
                Timber.w("no terminal to restore the system proxy with")

                return@withLock
            }

            val restored = proxySystemSettings.restore(terminal, original)

            if (restored.isSuccessful) {
                withContext(Dispatchers.IO) { state.clearBackup() }
            } else {
                Timber.w("failed to restore the system proxy: %s", restored.errorOutput)
            }
        }
    }

    /**
     * The restore path of [onDestroy], off the main thread.
     *
     * `lifecycleScope` is already gone by then, so the work runs on [restoreScope], which is not
     * tied to this service instance. The backup stays on disk until the command actually
     * succeeded: a process killed in the middle of it leaves the backup behind and
     * [HttpCaptureState.repairIfNeeded] puts the original value back on the next app start.
     *
     * Idempotent: writing the same original value twice changes nothing, and the backup is only
     * cleared once it worked.
     */
    private fun restoreAsync() {
        val original = state.backup.value ?: return

        val terminal = runCatching { getSelectedTerminalUseCase() }.getOrNull()

        if (terminal == null) {
            Timber.w("no terminal to restore the system proxy with")

            return
        }

        restoreScope.launch {
            val restored = withTimeoutOrNull(RESTORE_TIMEOUT_MS) {
                try {
                    proxySystemSettings.restore(terminal, original).isSuccessful
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.w(e, "failed to restore the system proxy while stopping")

                    false
                }
            } ?: false

            if (restored) {
                state.clearBackup()
            } else {
                Timber.w("failed to restore the system proxy while stopping")
            }
        }
    }

    private fun fail(message: String) {
        Timber.w("HTTP proxy capture failed: %s", message)

        state.failed(message)
        publishNotification()

        stopSelf()
    }

    // ---------------------------------------------------------------- notification

    private fun ensureChannel() {
        runCatching {
            NotificationManagerCompat.from(this).createNotificationChannel(
                NotificationChannelCompat
                    .Builder(CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_LOW)
                    .setName(getString(Strings.http_proxy_notification_channel))
                    .setDescription(getString(Strings.http_proxy_notification_channel_desc))
                    .setShowBadge(false)
                    .build(),
            )
        }.onFailure { Timber.w(it, "failed to create the HTTP proxy notification channel") }
    }

    private fun publishNotification() {
        runCatching {
            NotificationManagerCompat.from(this).notify(NOTIFICATION_ID, buildNotification())
        }.onFailure { Timber.w(it, "failed to update the HTTP proxy notification") }
    }

    private fun buildNotification(): Notification {
        val port = state.port.value
        val error = state.lastError.value

        val text = when {
            error != null -> error

            port > 0 -> getString(Strings.http_proxy_notification_text, port)

            else -> getString(Strings.http_proxy_notification_starting)
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(Strings.http_proxy_notification_title))
            .setContentText(text)
            .setSmallIcon(Icons.ic_logfox)
            .setOngoing(true)
            .setContentIntent(makeActivityPendingIntent<HttpCaptureActivity>(CONTENT_INTENT_ID))
            .addAction(
                Icons.ic_clear,
                getString(Strings.http_proxy_stop),
                makeServicePendingIntent<ProxyCaptureService>(STOP_INTENT_ID) {
                    action = ACTION_STOP
                },
            )
            .build()
    }
}
