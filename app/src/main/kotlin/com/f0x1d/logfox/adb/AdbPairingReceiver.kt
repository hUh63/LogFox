package com.f0x1d.logfox.adb

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.RemoteInput
import com.f0x1d.logfox.feature.strings.Strings
import com.f0x1d.logfox.feature.terminals.api.adb.AdbConnectionController
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Handles the code the user typed into the wireless ADB pairing notification through
 * [RemoteInput]. Never blocks the main thread: [goAsync] keeps the broadcast alive while a
 * single IO coroutine performs the TLS pairing and, if a connect port is known, the connect.
 */
class AdbPairingReceiver : BroadcastReceiver() {

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface AdbPairingEntryPoint {
        fun adbConnectionController(): AdbConnectionController
    }

    private companion object {
        const val PAIR_TIMEOUT_MS = 20_000L
        const val CONNECT_TIMEOUT_MS = 10_000L
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onReceive(context: Context?, intent: Intent?) {
        val pendingResult = goAsync()
        val appContext = context?.applicationContext

        if (appContext == null || intent == null) {
            pendingResult.finish()
            return
        }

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
            pendingResult.finish()
            return
        }

        if (!AdbPairingNotifier.isValidPairingCode(code)) {
            AdbPairingNotifier.notifyFailure(
                appContext,
                appContext.getString(Strings.adb_pairing_invalid_code),
            )
            pendingResult.finish()
            return
        }

        val knownConnectPort = connectPort.takeIf { it in 1..65535 }
        AdbPairingNotifier.notifyPairing(appContext, host, pairingPort, knownConnectPort)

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
                        val connection = withTimeoutOrNull(CONNECT_TIMEOUT_MS) {
                            controller.connect(host = host, port = knownConnectPort)
                        }

                        when {
                            connection == null -> AdbPairingNotifier.notifyFailure(
                                appContext,
                                appContext.getString(Strings.adb_pairing_timeout),
                            )

                            connection.isSuccess -> AdbPairingNotifier.notifySuccess(
                                context = appContext,
                                host = host,
                                port = knownConnectPort,
                                connected = true,
                            )

                            else -> AdbPairingNotifier.notifySuccess(
                                context = appContext,
                                host = host,
                                port = knownConnectPort,
                                connected = false,
                            )
                        }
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
            }
        }
    }

    private fun Throwable?.readableMessage(context: Context): String =
        this?.message?.takeIf { it.isNotBlank() }
            ?: this?.javaClass?.simpleName
            ?: context.getString(Strings.adb_setup_status_failed, "")
}
