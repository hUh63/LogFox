package com.f0x1d.logfox.adb

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import androidx.core.content.ContextCompat
import com.f0x1d.logfox.feature.logging.api.presentation.LoggingServiceDelegate
import com.f0x1d.logfox.feature.preferences.api.domain.terminal.SetSelectedTerminalTypeUseCase
import com.f0x1d.logfox.feature.strings.Strings
import com.f0x1d.logfox.feature.terminals.api.adb.AdbConnectionController
import com.f0x1d.logfox.feature.terminals.api.base.TerminalType
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber

/**
 * Performs the wireless ADB pairing (and, when the connect port is known, the connect) typed
 * into the pairing notification.
 *
 * It used to run in the [AdbPairingReceiver] behind `goAsync()`. A broadcast receiver's async
 * window is ~10 s (60 s at most for a foreground broadcast) - and from Android 12 the system
 * kills the process / reports a broadcast timeout after that. kadb is a blocking client whose
 * socket calls a coroutine timeout cannot interrupt, so a refused pairing port or a
 * half-started adbd kept the receiver open long enough to be killed, and the user saw the
 * spinner of [AdbPairingNotifier.notifyPairing] forever.
 *
 * A foreground service has no such deadline: the notification is the foreground notification
 * (also when the app is in the background, where starting one from a receiver is allowed
 * because the user just interacted with the notification's RemoteInput action) and the work
 * is cancelled and restarted when a new code arrives.
 */
class AdbPairingService : Service() {

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface AdbPairingServiceEntryPoint {
        fun adbConnectionController(): AdbConnectionController
        fun setSelectedTerminalTypeUseCase(): SetSelectedTerminalTypeUseCase
        fun loggingServiceDelegate(): LoggingServiceDelegate
    }

    companion object {
        const val EXTRA_HOST = AdbPairingNotifier.EXTRA_HOST
        const val EXTRA_PAIR_PORT = AdbPairingNotifier.EXTRA_PAIR_PORT
        const val EXTRA_CONNECT_PORT = AdbPairingNotifier.EXTRA_CONNECT_PORT

        const val EXTRA_CODE = "logfox_adb_pair_code_extra"

        const val PAIR_TIMEOUT_MS = 20_000L
        const val CONNECT_TIMEOUT_MS = 10_000L
        const val CONNECT_ATTEMPTS = 3
        const val CONNECT_RETRY_DELAY_MS = 600L

        /**
         * Starts the service with the pairing code [code].
         *
         * @return false when the system refused to start a foreground service (for instance
         * because the app was in the background without the notification-interaction allowlist);
         * the caller then runs the pairing in its own scope as a fallback.
         */
        fun start(
            context: Context,
            host: String,
            pairingPort: Int,
            connectPort: Int?,
            code: String,
        ): Boolean = runCatching {
            val intent = Intent(context, AdbPairingService::class.java).apply {
                putExtra(EXTRA_HOST, host)
                putExtra(EXTRA_PAIR_PORT, pairingPort)
                if (connectPort != null) putExtra(EXTRA_CONNECT_PORT, connectPort)
                putExtra(EXTRA_CODE, code)
            }

            ContextCompat.startForegroundService(context, intent)
        }.onFailure {
            Timber.w(it, "ADB pairing: could not start the foreground service, falling back")
        }.isSuccess
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val host = intent?.getStringExtra(EXTRA_HOST)?.trim().orEmpty()
        val pairingPort = intent?.getIntExtra(EXTRA_PAIR_PORT, -1) ?: -1
        val connectPort = (intent?.getIntExtra(EXTRA_CONNECT_PORT, -1) ?: -1).takeIf { it in 1..65535 }
        val code = intent?.getStringExtra(EXTRA_CODE)?.trim().orEmpty()

        // startForegroundService() must be followed by startForeground() on EVERY start, also
        // when the instance already exists and onCreate does not run again - otherwise the
        // process is killed with ForegroundServiceDidNotStartInTimeException (the same rule the
        // MCP server service documents). The notification is handed over directly instead of
        // through the doIfNotificationsAllowed wrapper: a foreground service without its
        // notification would be stopped.
        val foregroundStarted = runCatching {
            startForeground(
                AdbPairingNotifier.NOTIFICATION_ID,
                AdbPairingNotifier.pairingNotification(this, host, pairingPort, connectPort),
            )
        }.onFailure {
            Timber.e(it, "ADB pairing: failed to enter the foreground")
        }.isSuccess

        if (!foregroundStarted) {
            // Without the foreground the process is not allowed to keep pairing in the
            // background; report it instead of showing a spinner forever
            AdbPairingNotifier.notifyFailure(this, getString(Strings.adb_pairing_invalid_code))
            stopSelf(startId)

            return START_NOT_STICKY
        }

        if (host.isEmpty() || pairingPort !in 1..65535) {
            finishWithFailure(startId, getString(Strings.adb_setup_invalid_port))

            return START_NOT_STICKY
        }

        if (!AdbPairingNotifier.isValidPairingCode(code)) {
            finishWithFailure(startId, getString(Strings.adb_pairing_invalid_code))

            return START_NOT_STICKY
        }

        // A second code (or a second notification action) replaces the first attempt: the old
        // job would otherwise keep a stale socket busy and could overwrite the new result
        job?.cancel()
        job = scope.launch {
            val self = coroutineContext[Job]

            try {
                val result = pairAndConnect(host, pairingPort, connectPort, code)

                // Detach: the result notification takes the service notification's place and
                // has to stay visible after the service is gone
                stopForeground(STOP_FOREGROUND_DETACH)

                when (result) {
                    is Outcome.Connected -> {
                        // Make the ADB backend the active one right away, the same thing the
                        // setup screen does when it reaches its last step
                        runCatching { entry().setSelectedTerminalTypeUseCase()(TerminalType.Adb) }
                        runCatching { entry().loggingServiceDelegate().restartLogging() }

                        AdbPairingNotifier.notifySuccess(this@AdbPairingService, host, result.port, connected = true)
                    }

                    is Outcome.PairedOnly -> AdbPairingNotifier.notifySuccess(
                        context = this@AdbPairingService,
                        host = host,
                        port = result.port,
                        connected = false,
                    )

                    is Outcome.Failed -> AdbPairingNotifier.notifyFailure(this@AdbPairingService, result.message)
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (throwable: Throwable) {
                Timber.e(throwable, "ADB pairing failed")
                stopForeground(STOP_FOREGROUND_DETACH)
                AdbPairingNotifier.notifyFailure(this@AdbPairingService, readableMessage(throwable))
            } finally {
                // Only the job that is still the current one may end the service: a replaced
                // job (a newer code arrived) must not stop the service the new job runs in
                if (job === self) stopSelf(startId)
            }
        }

        return START_NOT_STICKY
    }

    override fun onDestroy() {
        job?.cancel()
        scope.cancel()

        super.onDestroy()
    }

    private fun finishWithFailure(startId: Int, message: String) {
        stopForeground(STOP_FOREGROUND_DETACH)
        AdbPairingNotifier.notifyFailure(this, message)
        stopSelf(startId)
    }

    private sealed interface Outcome {
        data class Connected(val host: String, val port: Int) : Outcome
        data class PairedOnly(val port: Int) : Outcome
        data class Failed(val message: String) : Outcome
    }

    private suspend fun pairAndConnect(
        host: String,
        pairingPort: Int,
        connectPort: Int?,
        code: String,
    ): Outcome {
        val controller = entry().adbConnectionController()

        val pairing = withTimeoutOrNull(PAIR_TIMEOUT_MS) {
            controller.pair(host = host, pairingPort = pairingPort, code = code)
        }

        when {
            pairing == null -> return Outcome.Failed(getString(Strings.adb_pairing_timeout))
            pairing.isFailure -> return Outcome.Failed(readableMessage(pairing.exceptionOrNull()))
            connectPort == null -> return Outcome.PairedOnly(pairingPort)
        }

        // Right after pairing the wireless-debugging connect service is often still starting:
        // retry a few times, each attempt bounded, instead of giving up on the first refusal
        var lastFailure: Throwable? = null

        for (attempt in 0 until CONNECT_ATTEMPTS) {
            currentCoroutineContext().ensureActive()
            if (attempt > 0) delay(CONNECT_RETRY_DELAY_MS)

            val connection = withTimeoutOrNull(CONNECT_TIMEOUT_MS) {
                controller.connect(host = host, port = connectPort)
            }

            if (connection == null) {
                lastFailure = IllegalStateException(getString(Strings.adb_pairing_timeout))
                continue
            }

            if (connection.isSuccess) return Outcome.Connected(host, connectPort)

            lastFailure = connection.exceptionOrNull()
        }

        Timber.w(lastFailure, "ADB pairing: paired with %s:%d but the connect to %d failed", host, pairingPort, connectPort)

        return Outcome.PairedOnly(connectPort)
    }

    private fun entry(): AdbPairingServiceEntryPoint =
        EntryPointAccessors.fromApplication(applicationContext, AdbPairingServiceEntryPoint::class.java)

    private fun readableMessage(throwable: Throwable?): String =
        throwable?.message?.takeIf { it.isNotBlank() }
            ?: throwable?.javaClass?.simpleName
            ?: getString(Strings.adb_setup_status_failed, "")
}
