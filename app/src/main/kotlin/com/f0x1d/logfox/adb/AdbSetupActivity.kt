package com.f0x1d.logfox.adb

import android.Manifest
import android.content.Intent
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Bundle
import android.widget.EditText
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import com.f0x1d.logfox.core.context.hasNotificationsPermission
import com.f0x1d.logfox.databinding.ActivityAdbSetupBinding
import com.f0x1d.logfox.feature.strings.Strings
import com.f0x1d.logfox.feature.terminals.api.adb.AdbConnectionController
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections
import javax.inject.Inject

/**
 * Wireless ADB setup: pair with the code from «Developer options → Wireless debugging», then
 * connect to the debugging port.
 *
 * The connection it drives is the one the `ADB` terminal backend uses, so once this screen has
 * paired and connected, log collection, the `--pid` filter, crash/dmesg dumps, the virtual
 * display, uiautomator dumps and MCP all run over ADB without any further change.
 */
@AndroidEntryPoint
class AdbSetupActivity : AppCompatActivity() {

    private companion object {
        const val DEFAULT_CONNECT_PORT = 5555

        const val SERVICE_TYPE_CONNECT = "_adb-tls-connect._tcp"
        const val SERVICE_TYPE_PAIRING = "_adb-tls-pairing._tcp"

        /** Local discovery only; a device that is advertised shows up in a second or two. */
        const val SCAN_DURATION_MS = 4_000L

        const val PORT_MIN = 1
        const val PORT_MAX = 65535
    }

    @Inject
    lateinit var adbConnectionController: AdbConnectionController

    @Inject
    lateinit var adbStartupCheck: AdbStartupCheck

    private lateinit var binding: ActivityAdbSetupBinding

    /** One network action at a time: a second tap must not start a second handshake. */
    private var actionJob: Job? = null

    private var scanJob: Job? = null

    private val discoveryListeners = mutableListOf<NsdManager.DiscoveryListener>()

    private val foundDevices = LinkedHashMap<String, FoundDevice>()

    private val requestNotificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (!granted) {
            setStatus(getString(Strings.adb_pairing_notification_permission_denied))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        binding = ActivityAdbSetupBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // targetSdk 36 draws edge-to-edge: the status line would sit under the gesture bar
        ViewCompat.setOnApplyWindowInsetsListener(binding.adbSetupScroll) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.updatePadding(bottom = bars.bottom)
            insets
        }

        binding.adbSetupToolbar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }

        prefill()
        handleIncomingIntent(intent)

        binding.adbSetupPairNotification.setOnClickListener { onPairNotificationClicked() }
        binding.adbSetupPair.setOnClickListener { pair() }
        binding.adbSetupConnect.setOnClickListener { connect() }
        binding.adbSetupTest.setOnClickListener { test() }
        binding.adbSetupScan.setOnClickListener { scan() }

        autoCheck()
    }

    /**
     * `singleTop` + `parentActivityName`: a pairing-notification tap can reuse this instance.
     * Prefill host/port (and pair immediately when an extra carries a pairing code).
     */
    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return

        val host = intent.getStringExtra(AdbPairingNotifier.EXTRA_HOST)?.trim().orEmpty()
        val pairPort = intent.getIntExtra(AdbPairingNotifier.EXTRA_PAIR_PORT, -1)
        val connectPort = intent.getIntExtra(AdbPairingNotifier.EXTRA_CONNECT_PORT, -1)
        val pairCode = intent.getStringExtra(AdbPairingNotifier.EXTRA_PAIR_CODE)?.trim().orEmpty()

        if (host.isNotEmpty()) binding.adbSetupHost.setText(host)
        if (pairPort in PORT_MIN..PORT_MAX) binding.adbSetupPairPort.setText(pairPort.toString())
        if (connectPort in PORT_MIN..PORT_MAX) {
            binding.adbSetupConnectPort.setText(connectPort.toString())
        }

        if (AdbPairingNotifier.isValidPairingCode(pairCode) && host.isNotEmpty() &&
            pairPort in PORT_MIN..PORT_MAX
        ) {
            binding.adbSetupPairCode.setText(pairCode)
            pair()
        }
    }

    private fun onPairNotificationClicked() {
        if (!hasNotificationsPermission()) {
            requestNotificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }

        scanForPairingNotification()
    }

    override fun onDestroy() {
        stopScan()
        super.onDestroy()
    }

    /** Shows the address from the last session, or this phone's own Wi-Fi address as a hint. */
    private fun prefill() {
        val status = adbConnectionController.status.value

        binding.adbSetupHost.setText(status.host.ifEmpty { localWifiAddress().orEmpty() })
        binding.adbSetupConnectPort.setText(
            (status.port.takeIf { it > 0 } ?: DEFAULT_CONNECT_PORT).toString(),
        )

        if (status.connected) {
            setStatus(getString(Strings.adb_setup_status_connected, status.host, status.port))
        } else if (status.paired && status.host.isNotEmpty()) {
            setStatus(getString(Strings.adb_setup_status_paired, "${status.host}:${status.port}"))
        }
    }

    private fun pair() {
        val host = hostInput() ?: return
        val port = portInput(binding.adbSetupPairPort) ?: return
        val code = binding.adbSetupPairCode.text?.toString()?.trim().orEmpty()

        if (code.isEmpty()) {
            setStatus(getString(Strings.adb_setup_invalid_code))
            return
        }

        runAction(Strings.adb_setup_status_pairing) {
            adbConnectionController.pair(host = host, pairingPort = port, code = code).fold(
                onSuccess = {
                    setStatus(getString(Strings.adb_setup_status_paired, "$host:$port"))
                },
                onFailure = { throwable ->
                    setStatus(getString(Strings.adb_setup_status_failed, throwable.readableMessage()))
                },
            )
        }
    }

    private fun connect() {
        val host = hostInput() ?: return
        val port = portInput(binding.adbSetupConnectPort) ?: return

        runAction(Strings.adb_setup_status_connecting) {
            adbConnectionController.connect(host = host, port = port).fold(
                onSuccess = {
                    setStatus(getString(Strings.adb_setup_status_connected, host, port))
                },
                onFailure = { throwable ->
                    setStatus(getString(Strings.adb_setup_status_failed, throwable.readableMessage()))
                },
            )
        }
    }

    private fun test() {
        runAction(Strings.adb_setup_status_testing) {
            adbConnectionController.probe().fold(
                onSuccess = { answer ->
                    setStatus(getString(Strings.adb_setup_status_probe_ok, answer))
                },
                onFailure = { throwable ->
                    setStatus(getString(Strings.adb_setup_status_failed, throwable.readableMessage()))
                },
            )
        }
    }

    /**
     * Start-up check (see [AdbStartupCheck]): the address saved last session is probed and, when
     * wireless debugging is advertising a *different* port now, that port is connected and
     * written back. Without it the screen - and the ADB terminal behind it - kept using the port
     * of a session that ended when «Wireless debugging» was toggled or the phone rebooted.
     *
     * Only runs when an address is already stored: on a fresh install the fields are prefilled
     * with this phone's own Wi-Fi address and there is nothing to check yet.
     */
    private fun autoCheck() {
        val status = adbConnectionController.status.value

        if (status.host.isBlank() || status.port <= 0) {
            setStatus(getString(Strings.adb_startup_no_address))
            return
        }

        runAction(Strings.adb_startup_checking) {
            handleStartupResult(adbStartupCheck.run())
        }
    }

    private fun handleStartupResult(result: AdbStartupResult) {
        when (result) {
            is AdbStartupResult.Ready -> {
                binding.adbSetupHost.setText(result.host)
                binding.adbSetupConnectPort.setText(result.port.toString())

                setStatus(getString(Strings.adb_setup_status_connected, result.host, result.port))
            }

            is AdbStartupResult.PortUpdated -> {
                binding.adbSetupHost.setText(result.host)
                binding.adbSetupConnectPort.setText(result.newPort.toString())

                setStatus(
                    getString(
                        Strings.adb_startup_port_updated,
                        result.host,
                        result.newPort,
                        result.oldPort,
                    ),
                )
            }

            AdbStartupResult.NeedPairing -> setStatus(getString(Strings.adb_startup_need_pairing))

            AdbStartupResult.DebugOff -> setStatus(getString(Strings.adb_startup_debug_off))

            is AdbStartupResult.NotReachable -> setStatus(startupFailureText(result))
        }
    }

    private fun startupFailureText(result: AdbStartupResult.NotReachable): String {
        val head = when (result.reason) {
            AdbStartupReason.NOT_CONFIGURED -> getString(Strings.adb_startup_no_address)
            AdbStartupReason.NO_NETWORK -> getString(Strings.adb_startup_no_network)
            AdbStartupReason.WIRELESS_DEBUGGING_OFF -> getString(Strings.adb_startup_debug_off)
            AdbStartupReason.NO_PAIRED_DEVICE -> getString(Strings.adb_startup_need_pairing)
            AdbStartupReason.SCAN_TIMEOUT -> getString(Strings.adb_startup_scan_timeout)
            AdbStartupReason.SCAN_FAILED -> getString(Strings.adb_startup_scan_failed, result.detail.orEmpty())
            AdbStartupReason.CONNECT_FAILED ->
                getString(Strings.adb_startup_connect_failed, result.detail.orEmpty())
        }

        val detail = result.detail

        // SCAN_FAILED / CONNECT_FAILED already carry the detail inside the sentence
        return if (detail.isNullOrBlank() ||
            result.reason == AdbStartupReason.SCAN_FAILED ||
            result.reason == AdbStartupReason.CONNECT_FAILED
        ) {
            head
        } else {
            head + "\n" + getString(Strings.adb_startup_detail, detail)
        }
    }

    private fun runAction(labelRes: Int, block: suspend () -> Unit) {
        if (actionJob?.isActive == true) return

        setStatus(getString(labelRes))
        setButtonsEnabled(false)

        actionJob = lifecycleScope.launch {
            block()

            setButtonsEnabled(true)
        }
    }

    private fun setButtonsEnabled(enabled: Boolean) {
        binding.adbSetupPairNotification.isEnabled = enabled
        binding.adbSetupPair.isEnabled = enabled
        binding.adbSetupConnect.isEnabled = enabled
        binding.adbSetupTest.isEnabled = enabled
        binding.adbSetupScan.isEnabled = enabled
    }

    private fun hostInput(): String? {
        val host = binding.adbSetupHost.text?.toString()?.trim().orEmpty()

        if (host.isEmpty()) {
            setStatus(getString(Strings.adb_setup_invalid_host))
            return null
        }

        return host
    }

    private fun portInput(field: EditText): Int? {
        val port = field.text?.toString()?.trim()?.toIntOrNull()

        if (port == null || port !in PORT_MIN..PORT_MAX) {
            setStatus(getString(Strings.adb_setup_invalid_port))
            return null
        }

        return port
    }

    // ---- Local discovery ------------------------------------------------------------------

    /**
     * Finds phones advertising themselves through «Wireless debugging» using the platform NSD
     * service (no mDNS library: the kadb-mdns artifact is built with a Kotlin version this
     * project cannot compile against).
     */
    private fun scan() {
        if (scanJob?.isActive == true) return

        val manager = runCatching { getSystemService(NsdManager::class.java) }.getOrNull()

        if (manager == null) {
            setStatus(getString(Strings.adb_setup_scan_failed, "NsdManager is unavailable"))
            return
        }

        foundDevices.clear()
        setStatus(getString(Strings.adb_setup_scanning))

        startDiscovery(manager, SERVICE_TYPE_CONNECT, pairing = false)
        startDiscovery(manager, SERVICE_TYPE_PAIRING, pairing = true)

        scanJob = lifecycleScope.launch {
            delay(SCAN_DURATION_MS)

            stopScan()

            showFoundDevices()
        }
    }

    /**
     * mDNS path for the full-width pairing notification: discovers the first
     * `_adb-tls-pairing._tcp` service and posts the notification, where the user enters the
     * 6-digit code through RemoteInput. Reuses the same NsdManager discovery helper as [scan].
     */
    private fun scanForPairingNotification() {
        if (scanJob?.isActive == true) return

        val manager = runCatching { getSystemService(NsdManager::class.java) }.getOrNull()

        if (manager == null) {
            setStatus(getString(Strings.adb_setup_scan_failed, "NsdManager is unavailable"))
            return
        }

        var notified = false

        setStatus(getString(Strings.adb_pairing_notification_scanning))

        startDiscovery(manager, SERVICE_TYPE_PAIRING, pairing = true) { device ->
            if (notified) return@startDiscovery

            notified = true
            stopScan()
            scanJob?.cancel()

            val connectPort = adbConnectionController.status.value.port.takeIf { it in PORT_MIN..PORT_MAX }
            AdbPairingNotifier.notifyDiscovered(
                context = this,
                host = device.host,
                pairingPort = device.port,
                connectPort = connectPort,
            )

            runOnUiThread {
                binding.adbSetupHost.setText(device.host)
                binding.adbSetupPairPort.setText(device.port.toString())
                setStatus(
                    getString(
                        Strings.adb_pairing_notification_discovered,
                        "${device.host}:${device.port}",
                    ),
                )
            }
        }

        scanJob = lifecycleScope.launch {
            delay(SCAN_DURATION_MS)

            stopScan()

            if (!notified) setStatus(getString(Strings.adb_pairing_notification_not_found))
        }
    }

    private fun startDiscovery(
        manager: NsdManager,
        serviceType: String,
        pairing: Boolean,
        onDeviceResolved: (FoundDevice) -> Unit = { device ->
            synchronized(foundDevices) { foundDevices[device.key] = device }
        },
    ) {
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) = Unit

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                // resolveService handles one query at a time on older releases: a failure here
                // simply means the next advertised device gets resolved instead
                runCatching {
                    manager.resolveService(
                        serviceInfo,
                        object : NsdManager.ResolveListener {
                            override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) = Unit

                            override fun onServiceResolved(info: NsdServiceInfo) {
                                val device = info.toFoundDevice(pairing) ?: return

                                onDeviceResolved(device)
                            }
                        },
                    )
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) = Unit

            override fun onDiscoveryStopped(serviceType: String) = Unit

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                runCatching { manager.stopServiceDiscovery(this) }
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
        }

        runCatching {
            manager.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, listener)
            discoveryListeners += listener
        }
    }

    private fun stopScan() {
        val manager = runCatching { getSystemService(NsdManager::class.java) }.getOrNull()

        discoveryListeners.forEach { listener ->
            runCatching { manager?.stopServiceDiscovery(listener) }
        }
        discoveryListeners.clear()
    }

    private fun showFoundDevices() {
        val devices = synchronized(foundDevices) { foundDevices.values.toList() }

        if (devices.isEmpty()) {
            setStatus(getString(Strings.adb_setup_scan_empty))
            return
        }

        val labels = devices.map { device ->
            getString(Strings.adb_setup_device_entry, device.name, device.host, device.port)
        }.toTypedArray()

        MaterialAlertDialogBuilder(this)
            .setTitle(Strings.adb_setup_scan_title)
            .setItems(labels) { _, which ->
                val device = devices[which]

                binding.adbSetupHost.setText(device.host)

                if (device.pairing) {
                    binding.adbSetupPairPort.setText(device.port.toString())
                } else {
                    binding.adbSetupConnectPort.setText(device.port.toString())
                }

                setStatus(getString(Strings.adb_setup_status_idle))
            }
            .setNegativeButton(Strings.close, null)
            .show()
    }

    @Suppress("DEPRECATION")
    private fun NsdServiceInfo.toFoundDevice(pairing: Boolean): FoundDevice? {
        // `host` is deprecated on API 34+ but still filled in; hostAddresses needs API 34
        val host = host?.hostAddress?.takeIf { it.isNotBlank() } ?: return null

        return FoundDevice(
            host = host,
            port = port,
            name = serviceName.orEmpty().ifBlank { host },
            pairing = pairing,
        )
    }

    // ---- Helpers --------------------------------------------------------------------------

    private fun setStatus(text: String) {
        binding.adbSetupStatus.text = text
    }

    private fun Throwable.readableMessage(): String =
        message?.takeIf { it.isNotBlank() } ?: javaClass.simpleName

    /**
     * This phone's own Wi-Fi address. The wireless debugging port lives on the same interface,
     * so it is a good default for the host field when nothing has been paired yet.
     */
    private fun localWifiAddress(): String? = runCatching {
        Collections.list(NetworkInterface.getNetworkInterfaces())
            .filter { it.isUp && !it.isLoopback && !it.isVirtual }
            .sortedByDescending { it.name.startsWith("wlan") || it.name.startsWith("eth") }
            .flatMap { Collections.list(it.inetAddresses) }
            .filterIsInstance<Inet4Address>()
            .firstOrNull { it.isSiteLocalAddress && !it.isLoopbackAddress }
            ?.hostAddress
    }.getOrNull()

    private data class FoundDevice(
        val host: String,
        val port: Int,
        val name: String,
        val pairing: Boolean,
    ) {
        val key: String get() = "$host:$port"
    }
}
