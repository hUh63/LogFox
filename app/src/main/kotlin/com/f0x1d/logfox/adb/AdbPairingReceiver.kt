package com.f0x1d.logfox.adb

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.RemoteInput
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
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Handles the code the user typed into the wireless ADB pairing notification through
 * [RemoteInput].
 *
 * All it does itself is extract and validate the extras and hand them to [AdbPairingService],
 * which runs the TLS pairing (and the connect, when the connect port is known) in a foreground
 * service. The pairing used to run right here behind `goAsync()`, where the broadcast's async
 * window (~10 s) is shorter than a refused pairing attempt - kadb blocks in the socket and the
 * coroutine timeout cannot interrupt it - so the system killed the process mid-pairing and the
 * progress notification stayed forever.
 *
 * When the system refuses to start the foreground service (the app is in the background
 * without the notification-interaction allowlist), the pairing still runs in a local scope as
 * a fallback, with `goAsync()` only around that fallback.
 */
class AdbPairingReceiver : BroadcastReceiver() {

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface AdbPairingEntryPoint {
        fun adbConnectionController(): AdbConnectionController
        fun setSelectedTerminalTypeUseCase(): SetSelectedTerminalTypeUseCase
        fun loggingServiceDelegate(): LoggingServiceDelegate
    }

    private companion object {
        const val PAIR_TIMEOUT_MS = 20_000L
        const val CONNECT_TIMEOUT_MS = 10_000L
        const val CONNECT_ATTEMPTS = 3
        const val CONNECT_RETRY_DELAY_MS = 600L
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onReceive(context: Context?, intent: Intent?) {
        val appContext = context?.applicationContext

        if (appContext == null || intent == null) return

        val host = intent.getStringExtra(AdbPairingNotifier.EXTRA_HOST)?.trim().orEmpty()
        val pairingPort = intent.getIntExtra(AdbPairingNotifier.EXTRA_PAIR_PORT, -1)
        val connectPort = intent.getIntExtra(AdbPairingNotifier.EXTRA_CONNECT_PORT, -1)
        val code = RemoteInput.getResultsFromIntent(intent)
            ?.getCharSequence(AdbPairingNotifier.KEY_REMOTE_PAIR_CODE)
            ?.toString()
            ?.trim()
            .orEmpty()

        if (host.isEmpty() || pairingPort !in 1..65535) {
            AdbPairingNotifier.notifyFailure(
                appContext,
                appContext.getString(Strings.adb_setup_invalid_port),
            )
            return
        }

        if (!AdbPairingNotifier.isValidPairingCode(code)) {
            AdbPairingNotifier.notifyFailure(
                appContext,
                appContext.getString(Strings.adb_pairing_invalid_code),
            )
            return
        }

        val knownConnectPort = connectPort.takeIf { it in 1..65535 }

        AdbPairingNotifier.notifyPairing(appContext, host, pairingPort, knownConnectPort)

        if (AdbPairingService.start(appContext, host, pairingPort, knownConnectPort, code)) return

        // Fallback: the system refused the foreground service, so the broadcast itself has to
        // stay alive until the pairing finished
        val pendingResult = goAsync()

        scope.launch {
            try {
                val controller = EntryPointAccessors
                    .fromApplication(appContext, AdbPairingEntryPoint::class.java)
                    .adbConnectionController()

                val pairing = withTimeoutOrNull(PAIR_TIMEOUT_MS) {
                    controller.pair(host = host, pairingPort = pairingPort, code = code)
                }

                when {
                    pairing == null -> AdbPairingNotifier.notifyFailure(
                        appContext,
                        appContext.getString(Strings.adb_pairing_timeout),
                    )

                    pairing.isFailure -> AdbPairingNotifier.notifyFailure(
                        appContext,
                        pairing.exceptionOrNull().readableMessage(appContext),
                    )

                    knownConnectPort == null -> AdbPairingNotifier.notifySuccess(
                        context = appContext,
                        host = host,
                        port = pairingPort,
                        connected = false,
                    )

                    else -> {
                        var connected = false

                        for (attempt in 0 until CONNECT_ATTEMPTS) {
                            if (attempt > 0) delay(CONNECT_RETRY_DELAY_MS)

                            val connection = withTimeoutOrNull(CONNECT_TIMEOUT_MS) {
                                controller.connect(host = host, port = knownConnectPort)
                            }

                            if (connection != null && connection.isSuccess) {
                                connected = true
                                break
                            }
                        }

                        if (connected) {
                            // Make the connected ADB backend the active one right away, the same
                            // thing the setup screen does when it reaches its last step
                            val entry = EntryPointAccessors.fromApplication(appContext, AdbPairingEntryPoint::class.java)
                            runCatching { entry.setSelectedTerminalTypeUseCase()(TerminalType.Adb) }
                            runCatching { entry.loggingServiceDelegate().restartLogging() }
                        }

                        AdbPairingNotifier.notifySuccess(
                            context = appContext,
                            host = host,
                            port = knownConnectPort,
                            connected = connected,
                        )
                    }
                }
            } catch (throwable: CancellationException) {
                throw throwable
            } catch (throwable: Throwable) {
                AdbPairingNotifier.notifyFailure(
                    appContext,
                    throwable.readableMessage(appContext),
                )
            } finally {
                pendingResult.finish()
                scope.cancel()
            }
        }
    }

    private fun Throwable?.readableMessage(context: Context): String =
        this?.message?.takeIf { it.isNotBlank() }
            ?: this?.javaClass?.simpleName
            ?: context.getString(Strings.adb_setup_status_failed, "")
}
