package com.f0x1d.logfox.adb

import android.Manifest
import android.content.Intent
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.view.MotionEvent
import android.widget.EditText
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.f0x1d.logfox.core.context.hasNotificationsPermission
import com.f0x1d.logfox.core.ui.icons.Icons
import com.f0x1d.logfox.databinding.ActivityAdbSetupBinding
import com.f0x1d.logfox.feature.strings.Strings
import com.f0x1d.logfox.feature.preferences.api.domain.terminal.SetSelectedTerminalTypeUseCase
import com.f0x1d.logfox.feature.terminals.api.adb.AdbConnectionController
import com.f0x1d.logfox.feature.terminals.api.adb.AdbStatus
import com.f0x1d.logfox.feature.terminals.api.base.TerminalType
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections
import javax.inject.Inject

/**
 * Wireless ADB setup: pair with the code from «Developer options → Wireless debugging», then
 * connect to the debugging port.
 *
 * Reworked (1.155) after Stellar's starter screen: instead of a wall of text fields the screen
 * walks through a step timeline - check the «Wireless debugging» switch, detect the advertised
 * port, take the notification permission, pair (code typed in the notification), connect and
 * verify - with the old manual controls folded into a collapsible "advanced" card. The manual ids
 * are unchanged: the pairing notification extras and the self-check screen still target them.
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

        /** How often the flow re-reads the «Wireless debugging» switch while it waits for the user. */
        const val WIRELESS_POLL_MS = 1_000L

        /** Upper bound on the wait for that switch, so an abandoned screen does not poll forever. */
        const val WIRELESS_WAIT_MAX_MS = 120_000L

        /** A pairing emitted by the receiver shortly after the notification was sent counts as ours. */
        const val PAIR_WAIT_MS = 120_000L

        /** What to continue once the notification permission dialog is answered. */
        const val PENDING_NONE = 0
        const val PENDING_PAIR_NOTIFICATION = 1
        const val PENDING_SEND_PAIRING = 2

        /** Persisted form + flow so leaving the screen and coming back keeps the session. */
        const val SESSION_PREFS = "adb_setup_session"
        const val SESSION_KEY = "session"

        /** Automatic scrolling stays quiet for this long after the user touched the screen. */
        const val USER_SCROLL_GRACE_MS = 1_200L
    }

    @Inject
    lateinit var adbConnectionController: AdbConnectionController

    @Inject
    lateinit var adbStartupCheck: AdbStartupCheck

    @Inject
    lateinit var setSelectedTerminalTypeUseCase: SetSelectedTerminalTypeUseCase

    @Inject
    lateinit var loggingServiceDelegate: com.f0x1d.logfox.feature.logging.api.presentation.LoggingServiceDelegate

    private lateinit var binding: ActivityAdbSetupBinding

    private val stepAdapter = AdbStepAdapter()

    private val steps = ArrayList<AdbSetupStep>()

    /** One network action at a time for the manual buttons: a second tap must not start a second handshake. */
    private var actionJob: Job? = null

    /** The guided flow (timeline) job. */
    private var flowJob: Job? = null

    /**
     * Status *events* already consumed. `AdbStatus.paired`/`connected` are sticky state, so
     * watching them restarted the flow for ever (1.164: the screen looped CONNECT → PAIR →
     * CONNECT, scrolling the page back to the timeline on every lap). Each counter change is
     * handled exactly once.
     */
    private var handledPairCount: Long = 0L
    private var handledConnectCount: Long = 0L

    /** Last time the user touched the screen: automatic scrolling backs off while they scroll. */
    private var lastUserTouchAt: Long = 0L

    /** The y of the last automatic scroll target, so a repeated setStep does not re-scroll. */
    private var lastScrollTargetY: Int = -1

    /** The pending scroll runnable, removed when a newer setStep supersedes it. */
    private var pendingScrollRunnable: Runnable? = null

    /** Shows the «no pairing code arrived» warning when the user never types the code. */
    private var pairTimeoutJob: Job? = null

    /** A pairing code came with the intent; consumed once the flow reaches the PAIR step. */
    private var pendingAutoPair = false

    private var scanJob: Job? = null

    private val discoveryListeners = mutableListOf<NsdManager.DiscoveryListener>()

    private val foundDevices = LinkedHashMap<String, FoundDevice>()

    /** Address found on a previous run of the flow: re-running it does not have to scan again. */
    private var discoveredHost: String = ""
    private var discoveredPort: Int = 0

    /** Set by startFlow(): the next runFlow() re-checks everything instead of the fast path. */
    private var forceFullFlow: Boolean = false

    private var waitingForWireless = false
    private var waitingForPairing = false
    private var pairingRequestedAt = 0L
    private var pairingFailureShown: String? = null
    private var manualExpanded = false

    /** Action to resume after the notification permission dialog is granted. */
    private var pendingAfterPermission: Int = PENDING_NONE

    /** True when the timeline and fields came from a previous visit to this screen. */
    private var sessionRestored = false

    private val requestNotificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        val pending = pendingAfterPermission
        pendingAfterPermission = PENDING_NONE

        if (granted) {
            when (pending) {
                // Continue the tap that asked for the permission: it used to call resumeFlow()
                // instead, so «Send pairing notification» right after granting the dialog did
                // nothing visible until the user tapped the button a second time
                PENDING_PAIR_NOTIFICATION -> scanForPairingNotification()
                PENDING_SEND_PAIRING -> sendPairingNotification()
                else -> resumeFlow()
            }
        } else {
            val denied = getString(Strings.adb_pairing_notification_permission_denied)
            setStatus(denied)
            setStep(AdbStepId.NOTIFICATION, AdbStepStatus.WARNING, denied)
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

        binding.adbSetupSteps.layoutManager = LinearLayoutManager(this)
        binding.adbSetupSteps.adapter = stepAdapter
        binding.adbSetupSteps.isNestedScrollingEnabled = false
        binding.adbSetupSteps.itemAnimator = null
        binding.adbSetupSteps.addItemDecoration(AdbTimelineDecoration(this))

        binding.adbSetupStart.setOnClickListener { startFlow() }
        binding.adbSetupManualHeader.setOnClickListener { setManualExpanded(!manualExpanded) }

        binding.adbSetupPairNotification.setOnClickListener { onPairNotificationClicked() }
        binding.adbSetupPair.setOnClickListener { pair() }
        binding.adbSetupConnect.setOnClickListener { connect() }
        binding.adbSetupTest.setOnClickListener { test() }
        binding.adbSetupScan.setOnClickListener { scan() }
        binding.adbSetupFillLocalIp.setOnClickListener { fillLocalIp() }

        val restored = restoreSession()
        if (!restored) prefill()
        handleIncomingIntent(intent)
        observeAdbStatus()
        updateHero(adbConnectionController.status.value)
        if (restored) {
            resumeRestoredSession()
        } else {
            startFlow()
        }
    }

    /**
     * `singleTop` + `parentActivityName`: a pairing-notification tap can reuse this instance.
     * Prefill host/port (and pair immediately when an extra carries a pairing code).
     */
    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)

        if (pendingAutoPair) {
            if (waitingForPairing) {
                pendingAutoPair = false
                pair()
            } else {
                // Not at the pairing step yet (first run, or already connected): re-run the flow
                // so it reaches the PAIR step and consumes the code there, in order
                startFlow()
            }
        }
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
            // Not pair() here: in onCreate this ran concurrently with startFlow()'s connect and
            // the two network actions fought over the same connect mutex; the error of the
            // connect that lost was then displayed as "Pairing failed". The flow reaches the
            // PAIR step and pairs there, after the connect attempt has finished.
            pendingAutoPair = true
        }
    }

    private fun onPairNotificationClicked() {
        if (!hasNotificationsPermission()) {
            pendingAfterPermission = PENDING_PAIR_NOTIFICATION
            requestNotificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }

        if (!notificationsEnabled()) {
            setStatus(getString(Strings.adb_pairing_notifications_disabled))
            return
        }

        scanForPairingNotification()
    }

    /** The runtime permission can be granted while the app-level notification switch is off. */
    private fun notificationsEnabled(): Boolean =
        androidx.core.app.NotificationManagerCompat.from(this).areNotificationsEnabled()

    override fun onResume() {
        super.onResume()

        // Coming back from the notification or another app: the status may have changed while
        // the screen was stopped (collector restarted by repeatOnLifecycle replays the latest
        // value, but a flag-dependent decision made on that replay must see the current flags)
        onAdbStatus(adbConnectionController.status.value)
    }

    override fun onPause() {
        saveSession()
        super.onPause()
    }

    override fun onDestroy() {
        saveSession()
        pairTimeoutJob?.cancel()
        stopScan()
        super.onDestroy()
    }

    private fun stopPairingScan() {
        stopScan()
        scanJob?.cancel()
        scanJob = null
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

    // ---- Step timeline ----------------------------------------------------------------------

    private fun initialSteps(): List<AdbSetupStep> = listOf(
        AdbSetupStep(
            id = AdbStepId.WIRELESS,
            title = getString(Strings.adb_step_wireless_title),
            description = getString(Strings.adb_step_pending),
            iconRes = Icons.ic_adb,
        ),
        AdbSetupStep(
            id = AdbStepId.DETECT_PORT,
            title = getString(Strings.adb_step_detect_title),
            description = getString(Strings.adb_step_pending),
            iconRes = Icons.ic_search,
        ),
        AdbSetupStep(
            id = AdbStepId.NOTIFICATION,
            title = getString(Strings.adb_step_notification_title),
            description = getString(Strings.adb_step_notification_desc),
            iconRes = Icons.ic_notifications,
        ),
        AdbSetupStep(
            id = AdbStepId.PAIR,
            title = getString(Strings.adb_step_pair_title),
            description = getString(Strings.adb_step_pair_desc),
            iconRes = Icons.ic_add_link,
        ),
        AdbSetupStep(
            id = AdbStepId.CONNECT,
            title = getString(Strings.adb_step_connect_title),
            description = getString(Strings.adb_step_pending),
            iconRes = Icons.ic_adb,
        ),
        AdbSetupStep(
            id = AdbStepId.VERIFY,
            title = getString(Strings.adb_step_verify_title),
            description = getString(Strings.adb_step_pending),
            iconRes = Icons.ic_check_circle,
        ),
        AdbSetupStep(
            id = AdbStepId.DONE,
            title = getString(Strings.adb_step_done_title),
            description = getString(Strings.adb_step_done_desc),
            iconRes = Icons.ic_check_circle,
        ),
    )

    private fun setStep(
        id: AdbStepId,
        status: AdbStepStatus,
        description: String,
        primary: AdbStepAction? = null,
        secondary: AdbStepAction? = null,
    ) {
        val index = steps.indexOfFirst { it.id == id }
        if (index < 0) return

        val previous = steps[index]
        steps[index] = previous.copy(
            status = status,
            description = description,
            primaryAction = primary,
            secondaryAction = secondary,
        )
        stepAdapter.submit(steps)

        // Only pull the view to the step the user has to look at (running, waiting for an
        // action or failed). Marking a run of finished steps (completeAllSteps) used to scroll
        // seven times in a row and yanked the page away from wherever the user was.
        // The lambdas in AdbStepAction are compared by reference, so the check uses the labels.
        val visiblyChanged = previous.status != status || previous.description != description ||
            previous.primaryAction?.label != primary?.label ||
            previous.secondaryAction?.label != secondary?.label

        if (visiblyChanged && status != AdbStepStatus.COMPLETED && status != AdbStepStatus.PENDING) {
            scrollToStep(index)
        }

        saveSession()
    }

    /**
     * Keeps the current stage visible, without ever fighting the user: nothing is scrolled while
     * the user is touching the screen, a repeated target is ignored, and a superseded request
     * is dropped before the new one is posted (this was the «scroll jumps back» of 1.164).
     */
    private fun scrollToStep(index: Int) {
        pendingScrollRunnable?.let { binding.adbSetupSteps.removeCallbacks(it) }

        val runnable = Runnable {
            pendingScrollRunnable = null

            if (SystemClock.elapsedRealtime() - lastUserTouchAt < USER_SCROLL_GRACE_MS) return@Runnable

            val child = binding.adbSetupSteps.findViewHolderForAdapterPosition(index)?.itemView
                ?: binding.adbSetupSteps.getChildAt(index)
                ?: return@Runnable
            val y = binding.adbSetupStepsCard.top + binding.adbSetupSteps.top + child.top
            val margin = (12 * resources.displayMetrics.density).toInt()
            val target = (y - margin).coerceAtLeast(0)
            if (target == lastScrollTargetY && binding.adbSetupScroll.scrollY == target) return@Runnable

            lastScrollTargetY = target
            binding.adbSetupScroll.smoothScrollTo(0, target)
        }

        pendingScrollRunnable = runnable
        binding.adbSetupSteps.post(runnable)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE, MotionEvent.ACTION_SCROLL ->
                lastUserTouchAt = SystemClock.elapsedRealtime()

            else -> Unit
        }

        return super.dispatchTouchEvent(ev)
    }

    private fun setManualExpanded(expanded: Boolean) {
        manualExpanded = expanded
        binding.adbSetupManualContent.isVisible = expanded
        binding.adbSetupManualChevron.rotation = if (expanded) 180f else 0f
    }

    private fun observeAdbStatus() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                adbConnectionController.status.collect { status -> onAdbStatus(status) }
            }
        }
    }

    private fun onAdbStatus(status: AdbStatus) {
        updateHero(status)

        val now = SystemClock.elapsedRealtime()

        // The timeline is a pure function of the connection status: whether *this* screen is
        // currently "waiting for pairing" must not gate it. The old early return dropped every
        // status update that arrived while the flag was false - the usual case for a pairing
        // completed from the notification (the 2 min pairing window was already closed, or the
        // process had been restored) - so the page kept showing "waiting for pairing" while the
        // device was already paired/connected.
        val pairInProgress = stepIsRunning(AdbStepId.PAIR)
        val anyInProgress = steps.any { it.status == AdbStepStatus.RUNNING }

        when {
            // React to a *new* connection only: `connected` is sticky state, so gating on it
            // restarted the flow on every status emission. With a stale connect port the flow
            // then looped CONNECT → PAIR → CONNECT for ever: the page scrolled itself back to
            // the timeline on every lap and the user could not scroll it (1.164 report).
            status.connected && status.connectCount != handledConnectCount -> {
                handledConnectCount = status.connectCount
                handledPairCount = maxOf(handledPairCount, status.pairCount)

                if (waitingForPairing || pairingRequestedAt != 0L || anyInProgress || !allStepsCompleted()) {
                    waitingForPairing = false
                    pairingRequestedAt = 0L
                    stopPairingScan()
                    pairTimeoutJob?.cancel()
                    pairTimeoutJob = null
                    resumeFlowIfIdle()
                }
            }

            // Same for pairing: `paired` stays true while the saved address is authorised (it
            // even survives a restart), so only a bumped pairCount means "pairing just happened"
            // (notification receiver, manual card, auto-pair). pairingRequestedAt == 0 means the
            // pairing was triggered from the manual card or the intent's code (not from the
            // notification), so there is no timestamp to bound
            status.paired && status.pairCount != handledPairCount &&
                (pairingRequestedAt == 0L || now - pairingRequestedAt <= PAIR_WAIT_MS) &&
                (waitingForPairing || pairInProgress) -> {
                handledPairCount = status.pairCount
                waitingForPairing = false
                pairingRequestedAt = 0L
                stopPairingScan()
                pairTimeoutJob?.cancel()
                pairTimeoutJob = null
                setStep(
                    AdbStepId.PAIR,
                    AdbStepStatus.COMPLETED,
                    getString(Strings.adb_step_pair_done, discoveredHost, discoveredPort),
                )
                // A pairing restarts adbd, which picks a new connect port: drop the cached
                // endpoint so DETECT_PORT resolves what the phone advertises now instead of
                // dialing the pre-pairing port (that connect always failed)
                discoveredHost = ""
                discoveredPort = 0
                resumeFlowIfIdle()
            }

            status.lastError != null && status.lastError != pairingFailureShown &&
                (waitingForPairing || pairInProgress) -> {
                pairingFailureShown = status.lastError
                waitingForPairing = false
                setStep(
                    AdbStepId.PAIR,
                    AdbStepStatus.ERROR,
                    getString(Strings.adb_step_pair_failed, status.lastError),
                    primary = AdbStepAction(getString(Strings.adb_step_pair_send_notification)) {
                        sendPairingNotification()
                    },
                    secondary = AdbStepAction(getString(Strings.adb_step_open_dev_options)) {
                        openDeveloperOptions()
                    },
                )
            }
        }
    }

    /**
     * Restarts the flow unless one is already running: a running flow continues on its own, and
     * cancelling it from a status collector turned a normal connect-success status into a second
     * concurrent flow (and a loop when the connect kept failing).
     */
    private fun resumeFlowIfIdle() {
        if (flowJob?.isActive == true) return

        resumeFlow()
    }

    private fun stepIsRunning(id: AdbStepId): Boolean =
        steps.firstOrNull { it.id == id }?.status == AdbStepStatus.RUNNING

    private fun allStepsCompleted(): Boolean =
        steps.isNotEmpty() && steps.all { it.status == AdbStepStatus.COMPLETED }

    private fun updateHero(status: AdbStatus) {
        val title = when {
            status.connected -> getString(Strings.adb_setup_hero_connected, status.host, status.port)
            status.paired -> getString(Strings.adb_setup_hero_paired)
            else -> getString(Strings.adb_setup_hero_idle)
        }
        if (binding.adbSetupHeroTitle.text?.toString() != title) binding.adbSetupHeroTitle.text = title

        val subtitle = when {
            status.connected -> getString(Strings.adb_setup_hero_subtitle_connected)
            !status.lastError.isNullOrBlank() -> status.lastError
            else -> getString(Strings.adb_setup_hero_subtitle_idle)
        }
        if (binding.adbSetupHeroSubtitle.text?.toString() != subtitle) {
            binding.adbSetupHeroSubtitle.text = subtitle
        }
    }

    private fun startFlow() {
        // A restart is a full reset: the old flow, any pending manual action, the pairing scan
        // and the timeout watchdog are stopped, the address found by the previous run and the
        // flags are cleared. Leaving discoveredHost/discoveredPort behind made the next run jump
        // straight to CONNECT with the old endpoint, and the connected fast path turned the
        // timeline green again within the same frame - the button looked like it did nothing.
        flowJob?.cancel()
        flowJob = null
        actionJob?.cancel()
        actionJob = null
        scanJob?.cancel()
        scanJob = null
        pairTimeoutJob?.cancel()
        pairTimeoutJob = null

        waitingForWireless = false
        waitingForPairing = false
        pairingRequestedAt = 0L
        pairingFailureShown = null
        discoveredHost = ""
        discoveredPort = 0
        pendingAutoPair = false
        forceFullFlow = true

        steps.clear()
        steps.addAll(initialSteps())
        stepAdapter.submit(steps)

        binding.adbSetupStart.setText(Strings.adb_setup_restart_flow)
        binding.adbSetupHeroSubtitle.text = getString(Strings.adb_setup_hero_subtitle_idle)
        setStatus(getString(Strings.adb_setup_status_idle))

        launchFlow()
    }

    /** Re-runs the flow from the top without resetting the timeline (after the user acted). */
    private fun resumeFlow() {
        flowJob?.cancel()
        flowJob = null
        launchFlow()
    }

    private fun launchFlow() {
        flowJob = lifecycleScope.launch {
            try {
                runFlow()
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (throwable: Throwable) {
                setStatus(getString(Strings.adb_setup_status_failed, throwable.readableMessage()))
            }

            updateHero(adbConnectionController.status.value)
        }
    }

    private suspend fun runFlow() {
        // ── Fast path: the saved link already answers ───────────────────────────────────────
        // A restart (startFlow) skips it so the timeline really replays from step 1
        val forceFull = forceFullFlow
        forceFullFlow = false

        val initialStatus = adbConnectionController.status.value
        if (!forceFull && initialStatus.connected) {
            val probe = adbConnectionController.probe()

            if (probe.isSuccess) {
                completeAllSteps(initialStatus.host, initialStatus.port, probe.getOrDefault("ok"))
                return
            }
        }

        // ── 1. «Wireless debugging» switch ──────────────────────────────────────────────────
        setStep(AdbStepId.WIRELESS, AdbStepStatus.RUNNING, getString(Strings.adb_step_wireless_checking))

        if (!adbStartupCheck.isWirelessDebuggingEnabled()) {
            setStep(
                AdbStepId.WIRELESS,
                AdbStepStatus.WARNING,
                getString(Strings.adb_step_wireless_off_hint),
                primary = AdbStepAction(getString(Strings.adb_step_open_dev_options)) {
                    openDeveloperOptions()
                },
                secondary = AdbStepAction(getString(Strings.adb_step_already_enabled)) {
                    resumeFlow()
                },
            )
            setStatus(getString(Strings.adb_step_wireless_off_hint))

            // Like Stellar: keep checking while the screen is open, so flipping the switch in the
            // system settings lets the flow continue without coming back to tap anything.
            waitingForWireless = true
            val deadline = SystemClock.elapsedRealtime() + WIRELESS_WAIT_MAX_MS

            while (currentCoroutineContext().isActive) {
                delay(WIRELESS_POLL_MS)
                if (adbStartupCheck.isWirelessDebuggingEnabled()) break
                if (SystemClock.elapsedRealtime() >= deadline) break
            }

            waitingForWireless = false

            if (!adbStartupCheck.isWirelessDebuggingEnabled()) return
        }

        setStep(AdbStepId.WIRELESS, AdbStepStatus.COMPLETED, getString(Strings.adb_step_wireless_on))

        // ── 2. Detect the debug port ────────────────────────────────────────────────────────
        setStep(AdbStepId.DETECT_PORT, AdbStepStatus.RUNNING, getString(Strings.adb_step_detect_running))

        val saved = adbConnectionController.status.value
        var host = discoveredHost.takeIf { it.isNotBlank() } ?: saved.host.trim()
        var port = discoveredPort.takeIf { it in PORT_MIN..PORT_MAX } ?: saved.port

        if (host.isBlank() || port !in PORT_MIN..PORT_MAX) {
            // No runCatching around a suspend call: it swallowed CancellationException, so a
            // flow cancelled by Restart went on to overwrite the new flow's DETECT_PORT step
            // with "no port found".
            val devices = try {
                adbStartupCheck.discoverDevices()
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (throwable: Throwable) {
                emptyList()
            }
            val ownAddress = localWifiAddress()
            val pick = devices.firstOrNull { saved.host.isNotBlank() && it.host == saved.host.trim() }
                ?: devices.firstOrNull { ownAddress != null && it.host == ownAddress }
                ?: devices.firstOrNull()

            if (pick != null) {
                host = pick.host
                port = pick.port
            }
        }

        if (host.isBlank() || port !in PORT_MIN..PORT_MAX) {
            setStep(
                AdbStepId.DETECT_PORT,
                AdbStepStatus.WARNING,
                getString(Strings.adb_step_detect_none),
                primary = AdbStepAction(getString(Strings.adb_startup_rescan)) { startFlow() },
                secondary = AdbStepAction(getString(Strings.adb_step_open_dev_options)) {
                    openDeveloperOptions()
                },
            )
            setStatus(getString(Strings.adb_step_detect_none))
            return
        }

        discoveredHost = host
        discoveredPort = port
        binding.adbSetupHost.setText(host)
        binding.adbSetupConnectPort.setText(port.toString())
        setStep(
            AdbStepId.DETECT_PORT,
            AdbStepStatus.COMPLETED,
            getString(Strings.adb_step_detect_found, port, host),
        )

        // ── 3. Connect: an already authorised key works without pairing ─────────────────────
        setStep(
            AdbStepId.CONNECT,
            AdbStepStatus.RUNNING,
            getString(Strings.adb_step_connect_running, host, port),
        )

        var connection = adbConnectionController.connect(host, port)

        // The connect port changes every time «Wireless debugging» is toggled and again after a
        // pairing (adbd restarts): the saved/discovered port goes stale, the connect fails, and
        // the flow used to park on PAIR for ever although the phone advertises a new port. Ask
        // mDNS once for what the phone advertises now and retry once with that port.
        if (connection.isFailure) {
            val fresh = try {
                adbStartupCheck.discoverDevices()
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (throwable: Throwable) {
                emptyList()
            }

            val ownAddress = localWifiAddress()
            val rediscovered = fresh.firstOrNull { it.host == host && it.port != port }
                ?: fresh.firstOrNull { ownAddress != null && it.host == ownAddress && it.port != port }
                ?: fresh.firstOrNull { it.port != port }

            if (rediscovered != null) {
                host = rediscovered.host
                port = rediscovered.port
                discoveredHost = host
                discoveredPort = port
                binding.adbSetupHost.setText(host)
                binding.adbSetupConnectPort.setText(port.toString())
                setStep(
                    AdbStepId.DETECT_PORT,
                    AdbStepStatus.COMPLETED,
                    getString(Strings.adb_step_detect_found, port, host),
                )
                setStep(
                    AdbStepId.CONNECT,
                    AdbStepStatus.RUNNING,
                    getString(Strings.adb_step_connect_running, host, port),
                )
                connection = adbConnectionController.connect(host, port)
            }
        }

        if (connection.isSuccess) {
            setStep(
                AdbStepId.NOTIFICATION,
                AdbStepStatus.COMPLETED,
                getString(Strings.adb_step_pair_skipped),
            )
            setStep(AdbStepId.PAIR, AdbStepStatus.COMPLETED, getString(Strings.adb_step_pair_already))
            setStep(AdbStepId.CONNECT, AdbStepStatus.COMPLETED, getString(Strings.adb_step_connect_done))
            verifyConnection(host, port)
            return
        }

        if (connection.isFailure) {
            // The phone is already paired with this address, yet the connect failed (stale
            // port that mDNS did not answer for, adbd not authorised): a pairing step would
            // spin for ever waiting for a code the user cannot produce. Report the failure on
            // the connect step instead, with a retry that re-runs the discovery.
            val status = adbConnectionController.status.value

            if (status.paired && status.host == host) {
                val message = connection.exceptionOrNull()?.message?.takeIf { it.isNotBlank() }.orEmpty()

                setStep(
                    AdbStepId.CONNECT,
                    AdbStepStatus.ERROR,
                    getString(Strings.adb_step_connect_failed, message),
                    primary = AdbStepAction(getString(Strings.adb_step_retry)) { resumeFlow() },
                    secondary = AdbStepAction(getString(Strings.adb_step_open_dev_options)) {
                        openDeveloperOptions()
                    },
                )
                setStatus(getString(Strings.adb_setup_status_failed, message))
                return
            }
        }

        setStep(AdbStepId.CONNECT, AdbStepStatus.PENDING, getString(Strings.adb_step_pending))

        // ── 4. Notification permission: the pairing code is typed in the notification ───────
        if (!hasNotificationsPermission()) {
            setStep(
                AdbStepId.NOTIFICATION,
                AdbStepStatus.RUNNING,
                getString(Strings.adb_step_notification_desc),
                primary = AdbStepAction(getString(Strings.adb_step_notif_grant)) {
                    requestNotificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                },
            )
            setStatus(getString(Strings.adb_step_notification_desc))
            return
        }

        setStep(AdbStepId.NOTIFICATION, AdbStepStatus.COMPLETED, getString(Strings.adb_step_notif_done))

        // ── 5. Pair ─────────────────────────────────────────────────────────────────────────
        showPairingStep()
        setStatus(getString(Strings.adb_step_pair_desc))
    }

    private fun showPairingStep() {
        waitingForPairing = true
        pairingRequestedAt = 0L
        // The connect attempt above stored its own error; that one is not a pairing failure
        pairingFailureShown = adbConnectionController.status.value.lastError

        setStep(
            AdbStepId.PAIR,
            AdbStepStatus.RUNNING,
            getString(Strings.adb_step_pair_desc),
            primary = AdbStepAction(getString(Strings.adb_step_pair_send_notification)) {
                sendPairingNotification()
            },
            secondary = AdbStepAction(getString(Strings.adb_step_open_dev_options)) {
                openDeveloperOptions()
            },
        )

        // The status may already say "paired"/"connected" (the notification completed while this
        // step was not yet running): recompute now that the step is on screen
        onAdbStatus(adbConnectionController.status.value)

        if (pendingAutoPair) {
            pendingAutoPair = false
            // The pairing code arrived with the intent (or an earlier session): pair right away
            // on the prefilled fields now that the connect attempt above has finished
            pair()
        }
    }

    private fun sendPairingNotification() {
        if (!hasNotificationsPermission()) {
            pendingAfterPermission = PENDING_SEND_PAIRING
            requestNotificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }

        if (!notificationsEnabled()) {
            setStatus(getString(Strings.adb_pairing_notifications_disabled))
            return
        }

        waitingForPairing = true
        pairingRequestedAt = SystemClock.elapsedRealtime()
        armPairTimeout()
        scanForPairingNotification()
    }

    /** After PAIR_WAIT_MS without a code the step explains what to check instead of spinning. */
    private fun armPairTimeout(delayMs: Long = PAIR_WAIT_MS) {
        pairTimeoutJob?.cancel()
        pairTimeoutJob = lifecycleScope.launch {
            delay(delayMs)

            if (!waitingForPairing) return@launch

            waitingForPairing = false
            pairingRequestedAt = 0L
            setStep(
                AdbStepId.PAIR,
                AdbStepStatus.WARNING,
                getString(Strings.adb_step_pair_timeout, (PAIR_WAIT_MS / 1000L).toInt()),
                primary = AdbStepAction(getString(Strings.adb_step_pair_send_notification)) {
                    sendPairingNotification()
                },
                secondary = AdbStepAction(getString(Strings.adb_step_open_dev_options)) {
                    openDeveloperOptions()
                },
            )
            setStatus(getString(Strings.adb_step_pair_timeout, (PAIR_WAIT_MS / 1000L).toInt()))
        }
    }

    private suspend fun verifyConnection(host: String, port: Int) {
        setStep(AdbStepId.VERIFY, AdbStepStatus.RUNNING, getString(Strings.adb_step_verify_running))

        val probe = adbConnectionController.probe()

        probe.fold(
            onSuccess = { answer -> completeAllSteps(host, port, answer) },
            onFailure = { throwable ->
                val message = throwable.readableMessage()

                setStep(
                    AdbStepId.VERIFY,
                    AdbStepStatus.ERROR,
                    getString(Strings.adb_step_verify_failed, message),
                    primary = AdbStepAction(getString(Strings.adb_step_retry)) { resumeFlow() },
                )
                setStatus(getString(Strings.adb_setup_status_failed, message))
            },
        )
    }

    private fun completeAllSteps(host: String, port: Int, answer: String) {
        // Like Stellar's «service started»: a successful wireless connection is only useful if
        // the app actually runs through it. Switching the selected terminal here means log
        // collection, dumps, virtual display and MCP use ADB right away instead of silently
        // staying on the Default (unprivileged) backend until the user finds the picker.
        runCatching { setSelectedTerminalTypeUseCase(TerminalType.Adb) }
        // The logging service only re-resolves its backend on a restart; switching the setting
        // alone left a running collection on the old backend
        runCatching { loggingServiceDelegate.restartLogging() }

        setStep(AdbStepId.WIRELESS, AdbStepStatus.COMPLETED, getString(Strings.adb_step_wireless_on))
        setStep(
            AdbStepId.DETECT_PORT,
            AdbStepStatus.COMPLETED,
            getString(Strings.adb_step_detect_found, port, host),
        )
        setStep(
            AdbStepId.NOTIFICATION,
            AdbStepStatus.COMPLETED,
            getString(Strings.adb_step_notif_done),
        )
        setStep(AdbStepId.PAIR, AdbStepStatus.COMPLETED, getString(Strings.adb_step_pair_already))
        setStep(AdbStepId.CONNECT, AdbStepStatus.COMPLETED, getString(Strings.adb_step_connect_done))
        setStep(
            AdbStepId.VERIFY,
            AdbStepStatus.COMPLETED,
            getString(Strings.adb_step_verify_done, answer),
        )
        setStep(
            AdbStepId.DONE,
            AdbStepStatus.COMPLETED,
            getString(Strings.adb_step_done_desc),
            primary = AdbStepAction(getString(Strings.adb_step_done_action)) { finish() },
        )

        setStatus(getString(Strings.adb_setup_status_connected, host, port))
        binding.adbSetupHost.setText(host)
        binding.adbSetupConnectPort.setText(port.toString())
    }

    private fun openDeveloperOptions() {
        runCatching {
            startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
        }.onFailure {
            setStatus(getString(Strings.adb_cannot_open_dev_options))
        }
    }

    // ---- Manual controls --------------------------------------------------------------------

    private fun pair() {
        val host = hostInput() ?: return
        val port = portInput(binding.adbSetupPairPort) ?: return
        val code = binding.adbSetupPairCode.text?.toString()?.trim().orEmpty()

        if (code.isEmpty()) {
            setStatus(getString(Strings.adb_setup_pair_code_required))
            return
        }

        if (!AdbPairingNotifier.isValidPairingCode(code)) {
            setStatus(getString(Strings.adb_setup_invalid_code))
            return
        }

        val connectPort = binding.adbSetupConnectPort.text?.toString()?.trim()?.toIntOrNull()
            ?.takeIf { it in PORT_MIN..PORT_MAX }

        runAction(Strings.adb_setup_status_pairing) {
            val pairing = adbConnectionController.pair(host = host, pairingPort = port, code = code)

            if (pairing.isFailure) {
                setStatus(getString(Strings.adb_setup_status_failed, pairing.exceptionOrNull()?.readableMessage() ?: ""))
                return@runAction
            }

            if (connectPort == null) {
                setStatus(getString(Strings.adb_setup_status_paired, "$host:$port"))
                return@runAction
            }

            // More useful for beginners: one tap pairs and then connects to the debug port
            setStatus(getString(Strings.adb_setup_status_connecting))
            val connection = adbConnectionController.connect(host = host, port = connectPort)

            if (connection.isSuccess) {
                setStatus(getString(Strings.adb_setup_status_pair_connected, host, connectPort))
            } else {
                setStatus(getString(Strings.adb_setup_status_pair_only, "$host:$port"))
            }
        }
    }

    private fun fillLocalIp() {
        val local = localWifiAddress()

        if (local.isNullOrBlank()) {
            setStatus(getString(Strings.adb_setup_fill_local_ip_failed))
        } else {
            binding.adbSetupHost.setText(local)
            setStatus(getString(Strings.adb_setup_fill_local_ip_done, local))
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

    private fun runAction(labelRes: Int, block: suspend () -> Unit) {
        if (actionJob?.isActive == true) return

        setStatus(getString(labelRes))
        setButtonsEnabled(false)

        actionJob = lifecycleScope.launch {
            try {
                block()
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (throwable: Throwable) {
                setStatus(getString(Strings.adb_setup_status_failed, throwable.readableMessage()))
            } finally {
                // Without the finally an exception left the five manual buttons disabled for
                // good (there is no other place that re-enables them)
                setButtonsEnabled(true)
            }
        }
    }

    private fun setButtonsEnabled(enabled: Boolean) {
        binding.adbSetupPairNotification.isEnabled = enabled
        binding.adbSetupPair.isEnabled = enabled
        binding.adbSetupConnect.isEnabled = enabled
        binding.adbSetupTest.isEnabled = enabled
        binding.adbSetupScan.isEnabled = enabled
        binding.adbSetupFillLocalIp.isEnabled = enabled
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
        // A scan that is still running is stopped instead of silently ignoring the tap: its
        // delayed end cancelled *every* discovery listener and popped the result dialog while
        // the user had already moved on to the pairing notification flow
        stopPairingScan()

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
        // Same as scan(): the previous scan's delayed stopScan()/dialog must not fire after
        // this one registered its own listener
        stopPairingScan()

        val manager = runCatching { getSystemService(NsdManager::class.java) }.getOrNull()

        if (manager == null) {
            setStatus(getString(Strings.adb_setup_scan_failed, "NsdManager is unavailable"))
            return
        }

        var notified = false

        setStatus(getString(Strings.adb_pairing_notification_scanning))

        // Always show something right away: the notification used to appear only after mDNS
        // resolved a `_adb-tls-pairing._tcp` service, so tapping the button while the pairing
        // dialog was not open yet looked like it did nothing at all
        val waitingHost = binding.adbSetupHost.text?.toString()?.trim().orEmpty()
            .ifEmpty { localWifiAddress().orEmpty() }
        val waitingPort = binding.adbSetupPairPort.text?.toString()?.trim()?.toIntOrNull()
            ?.takeIf { it in PORT_MIN..PORT_MAX }
        AdbPairingNotifier.notifyWaiting(
            context = this,
            host = waitingHost,
            pairingPort = waitingPort,
            connectPort = adbConnectionController.status.value.port.takeIf { it in PORT_MIN..PORT_MAX },
        )

        if (steps.any { it.id == AdbStepId.PAIR }) {
            setStep(
                AdbStepId.PAIR,
                AdbStepStatus.RUNNING,
                getString(Strings.adb_step_pair_desc),
                primary = AdbStepAction(getString(Strings.adb_step_pair_send_notification)) {
                    sendPairingNotification()
                },
                secondary = AdbStepAction(getString(Strings.adb_step_open_dev_options)) {
                    openDeveloperOptions()
                },
            )
        }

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

                if (steps.any { it.id == AdbStepId.PAIR }) {
                    setStep(
                        AdbStepId.PAIR,
                        AdbStepStatus.RUNNING,
                        getString(Strings.adb_step_pair_waiting),
                        primary = AdbStepAction(getString(Strings.adb_step_pair_send_notification)) {
                            sendPairingNotification()
                        },
                        secondary = AdbStepAction(getString(Strings.adb_step_open_dev_options)) {
                            openDeveloperOptions()
                        },
                    )
                }
            }
        }

        // Keep listening for the pairing service for the same window the flow waits for the
        // code: a 4 s scan ended before most users finished opening the system «Pair device with
        // pairing code» dialog, so the waiting notification never updated to the code input.
        scanJob = lifecycleScope.launch {
            delay(PAIR_WAIT_MS)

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
                    manager.resolveServiceCompat(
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
                setManualExpanded(true)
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

    // ---- Session persistence ----------------------------------------------------------------

    /**
     * Keeps the whole flow (steps, inputs, waiting state) across leaving the screen: pressing
     * back and reopening used to reset the timeline to "Waiting…" and forget everything the
     * user had already typed or paired.
     */
    private fun saveSession() {
        if (!::binding.isInitialized) return

        val json = runCatching {
            JSONObject().apply {
                put("host", binding.adbSetupHost.text?.toString().orEmpty())
                put("connectPort", binding.adbSetupConnectPort.text?.toString().orEmpty())
                put("pairPort", binding.adbSetupPairPort.text?.toString().orEmpty())
                put("pairCode", binding.adbSetupPairCode.text?.toString().orEmpty())
                put("manualExpanded", manualExpanded)
                put("discoveredHost", discoveredHost)
                put("discoveredPort", discoveredPort)
                put("waitingForPairing", waitingForPairing)
                put(
                    "pairingRequestedAtWall",
                    if (pairingRequestedAt > 0L) {
                        System.currentTimeMillis() - (SystemClock.elapsedRealtime() - pairingRequestedAt)
                    } else {
                        0L
                    },
                )
                put("pendingAutoPair", pendingAutoPair)
                put("status", binding.adbSetupStatus.text?.toString().orEmpty())

                val array = JSONArray()
                steps.forEach { step ->
                    array.put(
                        JSONObject()
                            .put("id", step.id.name)
                            .put("status", step.status.name)
                            .put("description", step.description),
                    )
                }
                put("steps", if (array.length() > 0) array else JSONArray())
            }
        }.getOrNull() ?: return

        getSharedPreferences(SESSION_PREFS, MODE_PRIVATE)
            .edit()
            .putString(SESSION_KEY, json.toString())
            .apply()
    }

    private fun restoreSession(): Boolean {
        val raw = getSharedPreferences(SESSION_PREFS, MODE_PRIVATE).getString(SESSION_KEY, null)
            ?.takeIf { it.isNotBlank() } ?: return false
        val json = runCatching { JSONObject(raw) }.getOrNull() ?: return false
        val array = json.optJSONArray("steps") ?: return false
        if (array.length() == 0) return false

        val templates = initialSteps().associateBy { it.id }
        val restoredSteps = ArrayList<AdbSetupStep>()

        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            val id = runCatching { AdbStepId.valueOf(item.optString("id")) }.getOrNull() ?: continue
            val status = runCatching { AdbStepStatus.valueOf(item.optString("status")) }
                .getOrDefault(AdbStepStatus.PENDING)
            val template = templates[id] ?: continue
            val description = item.optString("description", template.description)
            restoredSteps += restoreStepActions(template.copy(status = status, description = description))
        }

        if (restoredSteps.isEmpty()) return false

        val status = adbConnectionController.status.value
        val savedHost = json.optString("host", "")
        binding.adbSetupHost.setText(
            savedHost.ifEmpty { status.host.ifEmpty { localWifiAddress().orEmpty() } },
        )
        val savedConnectPort = json.optString("connectPort", "")
        binding.adbSetupConnectPort.setText(
            savedConnectPort.ifEmpty {
                (status.port.takeIf { it > 0 } ?: DEFAULT_CONNECT_PORT).toString()
            },
        )
        binding.adbSetupPairPort.setText(json.optString("pairPort", ""))
        binding.adbSetupPairCode.setText(json.optString("pairCode", ""))

        discoveredHost = json.optString("discoveredHost", "")
        discoveredPort = json.optInt("discoveredPort", 0)
        pendingAutoPair = json.optBoolean("pendingAutoPair", false)

        val savedWaiting = json.optBoolean("waitingForPairing", false)
        val requestedWall = json.optLong("pairingRequestedAtWall", 0L)
        val age = if (requestedWall > 0L) System.currentTimeMillis() - requestedWall else -1L

        if (savedWaiting && (requestedWall <= 0L || age < PAIR_WAIT_MS)) {
            waitingForPairing = true
            pairingRequestedAt = if (requestedWall > 0L) {
                SystemClock.elapsedRealtime() - age.coerceAtLeast(0L)
            } else {
                0L
            }
        } else {
            waitingForPairing = false
            pairingRequestedAt = 0L

            if (savedWaiting) {
                val pairIndex = restoredSteps.indexOfFirst { it.id == AdbStepId.PAIR }
                if (pairIndex >= 0) {
                    restoredSteps[pairIndex] = restoredSteps[pairIndex].copy(
                        status = AdbStepStatus.WARNING,
                        description = getString(
                            Strings.adb_step_pair_timeout,
                            (PAIR_WAIT_MS / 1000L).toInt(),
                        ),
                    )
                }
            }
        }

        steps.clear()
        steps.addAll(restoredSteps)
        stepAdapter.submit(steps)
        val activeIndex = restoredSteps.indexOfLast { it.status != AdbStepStatus.PENDING }
        if (activeIndex >= 0) scrollToStep(activeIndex)
        setManualExpanded(json.optBoolean("manualExpanded", false))
        binding.adbSetupStart.setText(Strings.adb_setup_restart_flow)

        val savedStatus = json.optString("status", "")
        if (savedStatus.isNotEmpty()) setStatus(savedStatus)

        sessionRestored = true
        return true
    }

    /** Re-attaches the click handlers the persisted step descriptions cannot carry. */
    private fun restoreStepActions(step: AdbSetupStep): AdbSetupStep {
        val openDev = AdbStepAction(getString(Strings.adb_step_open_dev_options)) {
            openDeveloperOptions()
        }
        val sendNotification = AdbStepAction(getString(Strings.adb_step_pair_send_notification)) {
            sendPairingNotification()
        }

        return when (step.id) {
            AdbStepId.WIRELESS -> if (step.status == AdbStepStatus.WARNING) {
                step.copy(
                    primaryAction = openDev,
                    secondaryAction = AdbStepAction(getString(Strings.adb_step_already_enabled)) {
                        resumeFlow()
                    },
                )
            } else {
                step
            }

            AdbStepId.DETECT_PORT -> if (step.status == AdbStepStatus.WARNING) {
                step.copy(
                    primaryAction = AdbStepAction(getString(Strings.adb_startup_rescan)) {
                        startFlow()
                    },
                    secondaryAction = openDev,
                )
            } else {
                step
            }

            AdbStepId.NOTIFICATION -> if (step.status == AdbStepStatus.RUNNING) {
                step.copy(
                    primaryAction = AdbStepAction(getString(Strings.adb_step_notif_grant)) {
                        requestNotificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    },
                )
            } else {
                step
            }

            AdbStepId.PAIR -> if (step.status == AdbStepStatus.RUNNING ||
                step.status == AdbStepStatus.WARNING || step.status == AdbStepStatus.ERROR
            ) {
                step.copy(primaryAction = sendNotification, secondaryAction = openDev)
            } else {
                step
            }

            AdbStepId.VERIFY -> if (step.status == AdbStepStatus.ERROR) {
                step.copy(
                    primaryAction = AdbStepAction(getString(Strings.adb_step_retry)) {
                        resumeFlow()
                    },
                )
            } else {
                step
            }

            AdbStepId.DONE -> if (step.status == AdbStepStatus.COMPLETED) {
                step.copy(
                    primaryAction = AdbStepAction(getString(Strings.adb_step_done_action)) {
                        finish()
                    },
                )
            } else {
                step
            }

            else -> step
        }
    }

    private fun resumeRestoredSession() {
        val done = steps.lastOrNull()?.let {
            it.id == AdbStepId.DONE && it.status == AdbStepStatus.COMPLETED
        } == true

        if (done) return

        if (waitingForPairing && pairingRequestedAt > 0L) {
            val remaining = (PAIR_WAIT_MS - (SystemClock.elapsedRealtime() - pairingRequestedAt))
                .coerceIn(1_000L, PAIR_WAIT_MS)
            armPairTimeout(remaining)

            if (hasNotificationsPermission() && notificationsEnabled()) {
                scanForPairingNotification()
            }
        } else if (!waitingForPairing) {
            // Continue the guided flow from the restored timeline without wiping it
            resumeFlow()
        }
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
