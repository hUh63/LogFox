package com.f0x1d.logfox.adb

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.provider.Settings
import com.f0x1d.logfox.core.di.IODispatcher
import com.f0x1d.logfox.feature.terminals.api.adb.AdbConnectionController
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume

/**
 * Why a startup check did not end in a usable link.
 *
 * Every value is a *diagnosis*, not a raw exception message: the point of the check is to tell
 * "this phone has no Wi-Fi at all" apart from "wireless debugging is switched off" and from "my
 * device is not paired any more", because those three need completely different user actions.
 */
enum class AdbStartupReason {
    /** No host/port was ever saved: the user has not paired yet. */
    NOT_CONFIGURED,

    /** No network with internet capability: Wi-Fi is off or the phone is on mobile data only. */
    NO_NETWORK,

    /** `adb_wifi_enabled` is 0: «Wireless debugging» is off in the developer options. */
    WIRELESS_DEBUGGING_OFF,

    /** Discovery ran, nothing is advertised and no pairing was ever stored. */
    NO_PAIRED_DEVICE,

    /** Discovery ran long enough and nothing answered. */
    SCAN_TIMEOUT,

    /** NSD itself refused to start (or NsdManager is unavailable on this build). */
    SCAN_FAILED,

    /** A device was found, but `connect` to its port failed (key not authorised, adbd gone). */
    CONNECT_FAILED,
}

/** One device advertising `_adb-tls-connect._tcp.` on the local network. */
data class AdbDiscoveredDevice(
    val host: String,
    val port: Int,
    val name: String,
)

/** Result of [AdbStartupCheck.run]. */
sealed interface AdbStartupResult {
    /** The saved address answered: nothing to do. */
    data class Ready(val host: String, val port: Int) : AdbStartupResult

    /**
     * Wireless debugging picked a new port (it changes every time the toggle is turned off and
     * on again). The new address is already stored and connected, [oldPort] is what it was.
     */
    data class PortUpdated(val host: String, val oldPort: Int, val newPort: Int) : AdbStartupResult

    /** Nothing is paired: the user has to run the pairing flow again. */
    data object NeedPairing : AdbStartupResult

    /** «Wireless debugging» is off in the developer options. */
    data object DebugOff : AdbStartupResult

    /** Everything else, with the reason and an optional short english detail for the log. */
    data class NotReachable(
        val reason: AdbStartupReason,
        val detail: String? = null,
    ) : AdbStartupResult
}

/**
 * Start-up check for the wireless ADB link.
 *
 * The problem it solves: Android picks a new debugging port every time «Wireless debugging» is
 * toggled, so the address saved by the setup screen is stale after the next reboot while the
 * terminal still believes ADB is configured - the user then sees "no logs" with no clue why.
 *
 * The check therefore walks the same path a user would: does the saved address still answer,
 * is there a network, is wireless debugging on, and finally - the interesting part - does the
 * device advertise a *different* port through mDNS (`_adb-tls-connect._tcp.`)? If it does, the
 * new address is connected and written back through [AdbConnectionController.connect], which is
 * the same store the setup screen and the ADB terminal read from, so the terminal heals itself
 * on the next command.
 *
 * That write-back is what has to stay narrow: `connect` stores the address it connected to, so a
 * device that merely *advertises* a port must not be allowed to repoint the saved link. Only an
 * address of the saved host (the same phone, on a port it picked after the toggle was flipped) or
 * a device seen while nothing was ever paired is connected here; anything else is reported as
 * found-but-not-ours.
 *
 * Everything here is read-only towards the system except for that one write-back (and the
 * discovery listener, which is always stopped before returning).
 */
@Singleton
class AdbStartupCheck @Inject constructor(
    @ApplicationContext private val context: Context,
    private val adbConnectionController: AdbConnectionController,
    @IODispatcher private val ioDispatcher: CoroutineDispatcher,
) {

    private companion object {
        const val SERVICE_TYPE_CONNECT = "_adb-tls-connect._tcp"

        /** Long enough for an already-paired device to show up, short enough for a UI wait. */
        const val SCAN_DURATION_MS = 4_500L

        /** `resolveService` may only run one query at a time on Android 10 and older. */
        const val RESOLVE_ATTEMPTS = 2
        const val RESOLVE_TIMEOUT_MS = 2_500L
        const val RESOLVE_RETRY_DELAY_MS = 300L

        /** Budget for resolving everything that was found, so a chatty network cannot hang us. */
        const val RESOLVE_BUDGET_MS = 6_000L

        /** `probe()` already reconnects (twice) with kadb's own 8 s socket timeout. */
        const val PROBE_TIMEOUT_MS = 12_000L

        const val SETTING_ADB_WIFI_ENABLED = "adb_wifi_enabled"
        const val SETTING_UNKNOWN = -1

        /** `onServiceFound` must not block the binder thread it is delivered on. */
        const val OFFER_TIMEOUT_MS = 200L
    }

    /**
     * Runs the whole check. Never throws: a failure of one step is returned as a
     * [AdbStartupResult.NotReachable] carrying the reason, so callers can always render
     * something meaningful. Cancellation is rethrown as usual.
     */
    suspend fun run(): AdbStartupResult = withContext(ioDispatcher) {
        val status = adbConnectionController.status.value
        val host = status.host.trim()
        val port = status.port

        if (host.isEmpty() || port <= 0) {
            return@withContext diagnoseUnconfigured()
        }

        if (probe()) {
            return@withContext AdbStartupResult.Ready(host, port)
        }

        if (!isNetworkAvailable()) {
            return@withContext AdbStartupResult.NotReachable(AdbStartupReason.NO_NETWORK, "$host:$port")
        }

        if (!isWirelessDebuggingEnabled()) {
            return@withContext AdbStartupResult.DebugOff
        }

        val discovery = discover()

        discovery.failure?.let { failure ->
            // A refused discovery says nothing about the phone, only about the platform
            return@withContext AdbStartupResult.NotReachable(AdbStartupReason.SCAN_FAILED, failure)
        }

        if (discovery.devices.isEmpty()) {
            // Nothing on the air: either this device is no longer paired (an unpaired device
            // does not advertise a connect port at all) or it was not advertising in the window
            return@withContext AdbStartupResult.NotReachable(
                reason = if (status.paired) AdbStartupReason.SCAN_TIMEOUT else AdbStartupReason.NO_PAIRED_DEVICE,
                detail = "$host:$port",
            )
        }

        var lastFailure: String? = null

        var otherHost: String? = null

        for (device in discovery.devices) {
            // A device advertising a connect port on this network is not necessarily the one that
            // was set up: `connect` writes the address it connected to back into the store (that
            // is what makes a changed *port* of the saved phone heal itself), so a device with
            // another host would silently repoint the saved link. Only the saved host - the phone
            // the user configured, whose port moved - and a device seen while nothing was ever
            // paired may replace it.
            if (device.host != host && status.paired) {
                otherHost = "${device.host}:${device.port}"

                continue
            }

            val result = try {
                adbConnectionController.connect(device.host, device.port)
            } catch (throwable: Throwable) {
                if (throwable is CancellationException) throw throwable

                Result.failure(throwable)
            }

            if (result.isSuccess) {
                return@withContext if (device.host == host && device.port == port) {
                    AdbStartupResult.Ready(device.host, device.port)
                } else {
                    // connect() already wrote the new address into the store the ADB terminal
                    // reads, so the very next log command runs on the new port
                    AdbStartupResult.PortUpdated(
                        host = device.host,
                        oldPort = port,
                        newPort = device.port,
                    )
                }
            }

            lastFailure = result.exceptionOrNull()?.message
                ?: device.name.ifEmpty { "${device.host}:${device.port}" }
        }

        AdbStartupResult.NotReachable(
            reason = AdbStartupReason.CONNECT_FAILED,
            detail = lastFailure ?: otherHost?.let { other -> "another address was found at $other" },
        )
    }

    /** Discovery on its own, for a manual "rescan" action that must not dial anything. */
    suspend fun discoverDevices(): List<AdbDiscoveredDevice> = withContext(ioDispatcher) {
        discover().devices
    }

    private fun diagnoseUnconfigured(): AdbStartupResult = when {
        !isNetworkAvailable() -> AdbStartupResult.NotReachable(AdbStartupReason.NO_NETWORK)
        isWirelessDebuggingEnabled() -> AdbStartupResult.NeedPairing
        else -> AdbStartupResult.DebugOff
    }

    /**
     * `echo ok` over the saved address, bounded by a timeout on top of kadb's own socket ones.
     *
     * The timeout is only half of the bound: kadb is a blocking client, so the probe cannot be
     * interrupted in the middle of a socket read - the real bound is kadb's own 8 s
     * `connectTimeout`/`socketTimeout`, and this window only makes sure a caller that gets here
     * stops waiting even when the call behind it does not suspend yet.
     */
    private suspend fun probe(): Boolean {
        val answered = withTimeoutOrNull(PROBE_TIMEOUT_MS) {
            try {
                adbConnectionController.probe().isSuccess
            } catch (cancellation: CancellationException) {
                // Cancellation is not a failed probe: swallowing it here would turn a cancelled
                // check into a "the saved address does not answer" answer
                throw cancellation
            } catch (throwable: Throwable) {
                Timber.d(throwable, "ADB probe failed")

                false
            }
        }

        return answered ?: false
    }

    private fun isNetworkAvailable(): Boolean {
        return try {
            val manager = context.getSystemService(ConnectivityManager::class.java)
            val network = manager.activeNetwork
            val capabilities = network?.let { manager.getNetworkCapabilities(it) }

            // Same tolerant reading as the ADB terminal itself: an unreadable state must not
            // block a link the user configured on purpose (ACCESS_NETWORK_STATE is not declared)
            capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ?: (network != null)
        } catch (throwable: Throwable) {
            if (throwable is CancellationException) throw throwable

            Timber.d(throwable, "Network state is not readable")

            true
        }
    }

    /**
     * «Wireless debugging» toggle. Reading `Settings.Global` needs no permission; an unknown
     * value (releases before Android 11 have no such setting) counts as "on", so the check
     * falls through to discovery instead of blaming a setting that does not exist.
     */
    fun isWirelessDebuggingEnabled(): Boolean = runCatching {
        Settings.Global.getInt(context.contentResolver, SETTING_ADB_WIFI_ENABLED, SETTING_UNKNOWN)
    }.getOrDefault(SETTING_UNKNOWN) != 0

    private data class DiscoveryOutcome(
        val devices: List<AdbDiscoveredDevice>,
        val failure: String? = null,
    )

    /**
     * Collects the connect ports advertised on the local network.
     *
     * Discovery and resolution are two phases on purpose: `onServiceFound` runs on a binder
     * thread where nothing may block, and `resolveService` may only answer one query at a time
     * on Android 10 and older (the next call fails with `FAILURE_ALREADY_ACTIVE`). The found
     * services are therefore queued while discovery runs and resolved one after another once it
     * stopped, each with [RESOLVE_ATTEMPTS] tries because the first resolve of a service is
     * regularly lost while the device is still answering its own mDNS queries.
     */
    private suspend fun discover(): DiscoveryOutcome {
        val manager = runCatching { context.getSystemService(NsdManager::class.java) }.getOrNull()
            ?: return DiscoveryOutcome(emptyList(), "NsdManager is unavailable")

        val pending = LinkedBlockingQueue<NsdServiceInfo>()

        // Written from the binder thread NsdManager delivers the failure on and read on the
        // coroutine's thread: an atomic reference is what makes that hand-over safe (a plain `var`
        // captured in the listener is not)
        val discoveryFailure = AtomicReference<String?>(null)

        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) = Unit

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                runCatching { pending.offer(serviceInfo, OFFER_TIMEOUT_MS, TimeUnit.MILLISECONDS) }
                    .onFailure { Timber.d(it, "ADB service could not be queued") }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) = Unit

            override fun onDiscoveryStopped(serviceType: String) = Unit

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                discoveryFailure.set("discoverServices failed with error $errorCode")

                runCatching { manager.stopServiceDiscovery(this) }
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
        }

        try {
            manager.discoverServices(SERVICE_TYPE_CONNECT, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (throwable: Throwable) {
            if (throwable is CancellationException) throw throwable

            Timber.d(throwable, "ADB service discovery could not start")

            return DiscoveryOutcome(emptyList(), throwable.message ?: "discoverServices was refused")
        }

        try {
            delay(SCAN_DURATION_MS)
        } finally {
            runCatching { manager.stopServiceDiscovery(listener) }
        }

        discoveryFailure.get()?.let { return DiscoveryOutcome(emptyList(), it) }

        val devices = LinkedHashMap<String, AdbDiscoveredDevice>()
        val deadline = System.nanoTime() + RESOLVE_BUDGET_MS * 1_000_000

        while (System.nanoTime() < deadline) {
            val serviceInfo = pending.poll() ?: break

            val device = resolveWithRetry(manager, serviceInfo) ?: continue

            devices[device.host + ":" + device.port] = device
        }

        return DiscoveryOutcome(devices.values.toList())
    }

    private suspend fun resolveWithRetry(
        manager: NsdManager,
        serviceInfo: NsdServiceInfo,
    ): AdbDiscoveredDevice? {
        repeat(RESOLVE_ATTEMPTS) { attempt ->
            resolve(manager, serviceInfo)?.let { return it }

            if (attempt < RESOLVE_ATTEMPTS - 1) delay(RESOLVE_RETRY_DELAY_MS)
        }

        return null
    }

    private suspend fun resolve(
        manager: NsdManager,
        serviceInfo: NsdServiceInfo,
    ): AdbDiscoveredDevice? = withTimeoutOrNull(RESOLVE_TIMEOUT_MS) {
        suspendCancellableCoroutine<AdbDiscoveredDevice?> { continuation ->
            try {
                manager.resolveServiceCompat(
                    serviceInfo,
                    object : NsdManager.ResolveListener {
                        override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                            if (continuation.isActive) continuation.resume(null)
                        }

                        override fun onServiceResolved(info: NsdServiceInfo) {
                            val device = info.toDiscoveredDevice()

                            if (continuation.isActive) continuation.resume(device)
                        }
                    },
                )
            } catch (throwable: Throwable) {
                Timber.d(throwable, "ADB service resolve could not start")

                if (continuation.isActive) continuation.resume(null)
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun NsdServiceInfo.toDiscoveredDevice(): AdbDiscoveredDevice? {
        // `host` is deprecated on API 34+ but still filled in; `hostAddresses` is API 34+
        // while minSdk is 26, so keep reading `host` with a suppression.
        val host = host?.hostAddress?.takeIf { it.isNotBlank() }
        val port = port

        if (host == null || port !in 1..65535) return null

        return AdbDiscoveredDevice(host = host, port = port, name = serviceName.orEmpty())
    }
}
