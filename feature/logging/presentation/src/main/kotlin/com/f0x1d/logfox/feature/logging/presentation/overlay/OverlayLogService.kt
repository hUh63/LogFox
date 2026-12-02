package com.f0x1d.logfox.feature.logging.presentation.overlay

import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.f0x1d.logfox.core.context.OPEN_APP_INTENT_ID
import com.f0x1d.logfox.core.ui.icons.Icons
import com.f0x1d.logfox.feature.logging.api.domain.GetLogsFlowUseCase
import com.f0x1d.logfox.feature.logging.api.domain.GetLogsSnapshotUseCase
import com.f0x1d.logfox.feature.logging.api.model.LogLine
import com.f0x1d.logfox.feature.logging.presentation.R
import com.f0x1d.logfox.feature.logging.presentation.service.MainActivityPendingIntentProvider
import com.f0x1d.logfox.feature.notifications.api.LOGGING_STATUS_CHANNEL_ID
import com.f0x1d.logfox.feature.strings.Strings
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject
import kotlin.math.abs

/**
 * A draggable floating window with the live log tail, modelled on the "floating logcat" that
 * Logcat Extreme offers. It reads the same in-memory buffer the list uses, so nothing extra is
 * collected and the window keeps working while the app itself is in the background.
 *
 * Everything here is an independent implementation: the panel is inflated from a local layout,
 * positioned with a single [WindowManager.LayoutParams] and updated by a throttled collect on
 * the logs flow.
 */
@AndroidEntryPoint
class OverlayLogService : LifecycleService() {

    companion object {
        const val ACTION_STOP = "logfox.OVERLAY_STOP"

        // Positive, and different from the LoggingService id so both can run side by side
        private const val NOTIFICATION_ID = 0x10F2
        private const val MAX_LINES = 300
        private const val TAP_SLOP_DP = 6f

        // The buffer can update faster than anyone can read it; rebuilding the tail string on
        // every emission kept the main thread busy for no visible benefit
        private const val MIN_RENDER_INTERVAL_MS = 120L

        // How much of the panel has to stay on screen while dragging
        private const val MIN_VISIBLE_DP = 72
    }

    @Inject
    internal lateinit var getLogsFlowUseCase: GetLogsFlowUseCase

    @Inject
    internal lateinit var getLogsSnapshotUseCase: GetLogsSnapshotUseCase

    @Inject
    internal lateinit var mainActivityPendingIntentProvider: MainActivityPendingIntentProvider

    private lateinit var windowManager: WindowManager

    private var panelView: View? = null
    private var panelParams: WindowManager.LayoutParams? = null
    private var panelText: TextView? = null
    private var panelScroll: ScrollView? = null
    private var pauseButton: TextView? = null

    private var collectJob: Job? = null
    private var paused = false

    private var lastRenderAt = 0L
    private var pendingRender: Runnable? = null

    // Kept so resuming can repaint immediately: if logging itself is paused/stopped the flow
    // emits nothing new, and the panel would stay frozen on the pre-pause frame
    @Volatile
    private var lastLines: List<LogLine>? = null

    override fun onCreate() {
        super.onCreate()

        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        ensureForeground()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)

        // startForegroundService() only gives ~5 s, and a re-start of an existing instance also
        // reaches here, so this is not limited to onCreate()
        ensureForeground()

        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }

        if (!Settings.canDrawOverlays(this)) {
            // Revoked while the service was already running, or started from a stale check
            Timber.w("Overlay permission missing, stopping floating logs")
            stopSelf()
            return START_NOT_STICKY
        }

        if (panelView == null) {
            showPanel()
        } else if (collectJob?.isActive != true) {
            // The window survived but its collector did not (it used to end after the first
            // failed frame). Without this the panel stayed frozen - showing rows the list had
            // long moved past - until the app was restarted.
            startCollecting()
        }

        return START_NOT_STICKY
    }

    override fun onDestroy() {
        collectJob?.cancel()
        collectJob = null

        pendingRender?.let { pending -> panelText?.removeCallbacks(pending) }
        pendingRender = null

        hidePanel()

        runCatching {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        }

        super.onDestroy()
    }

    private fun ensureForeground() {
        runCatching {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification(),
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                } else {
                    0
                },
            )
        }.onFailure { throwable ->
            Timber.e(throwable, "Failed to enter the foreground, stopping floating logs")
            stopSelf()
        }
    }

    private fun notification() = NotificationCompat.Builder(this, LOGGING_STATUS_CHANNEL_ID)
        .setContentTitle(getString(Strings.overlay_logs))
        .setSmallIcon(Icons.ic_logfox)
        .setOngoing(true)
        .setContentIntent(mainActivityPendingIntentProvider.provide(OPEN_APP_INTENT_ID))
        .build()

    @SuppressLint("ClickableViewAccessibility", "InflateParams")
    private fun showPanel() {
        val view = runCatching {
            LayoutInflater.from(this).inflate(R.layout.overlay_log_panel, null)
        }.onFailure { throwable ->
            Timber.e(throwable, "Failed to inflate the floating log panel")
        }.getOrNull() ?: run {
            stopSelf()
            return
        }

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            dp(320),
            dp(220),
            type,
            // NOT_FOCUSABLE keeps the window from stealing input (an overlay that takes focus
            // blocks the keyboard in whatever app is underneath); it can still be touched and
            // scrolled.
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(8)
            y = dp(96)
        }

        panelText = view.findViewById(R.id.panelText)
        panelScroll = view.findViewById(R.id.panelScroll)
        pauseButton = view.findViewById(R.id.pauseButton)

        view.findViewById<TextView>(R.id.closeButton).setOnClickListener {
            stopSelf()
        }

        // Tapping the title opens the app: the panel is often used while another app is in
        // front, and getting back to the full list meant finding the launcher icon again
        view.findViewById<TextView>(R.id.panelTitle)?.setOnClickListener {
            runCatching {
                mainActivityPendingIntentProvider.provide(OPEN_APP_INTENT_ID).send()
            }.onFailure { throwable ->
                Timber.w(throwable, "Failed to open the app from the floating panel")
            }
        }

        pauseButton?.apply {
            text = getString(Strings.pause)
            setOnClickListener { setPaused(!paused) }
        }

        installDrag(view.findViewById(R.id.panelHeader), params)

        val added = runCatching {
            windowManager.addView(view, params)
        }.onFailure { throwable ->
            Timber.e(throwable, "Failed to add the floating log panel")
        }.isSuccess

        if (!added) {
            stopSelf()
            return
        }

        panelView = view
        panelParams = params

        startCollecting()
    }

    private fun hidePanel() {
        val view = panelView ?: return
        panelView = null
        panelText = null
        panelScroll = null
        pauseButton = null
        panelParams = null

        runCatching { windowManager.removeView(view) }
            .onFailure { throwable -> Timber.w(throwable, "Failed to remove the floating panel") }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun installDrag(handle: View?, params: WindowManager.LayoutParams) {
        if (handle == null) return

        val slop = TAP_SLOP_DP * resources.displayMetrics.density

        var startX = 0
        var startY = 0
        var touchX = 0f
        var touchY = 0f

        handle.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x
                    startY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - touchX
                    val dy = event.rawY - touchY

                    if (abs(dx) > slop || abs(dy) > slop) {
                        // Clamped: a window with LAYOUT_NO_LIMITS could be dragged completely
                        // off screen and there was no way to get it back
                        val metrics = resources.displayMetrics
                        val minVisible = dp(MIN_VISIBLE_DP)

                        params.x = (startX + dx.toInt()).coerceIn(
                            minVisible - params.width,
                            metrics.widthPixels - minVisible,
                        )
                        params.y = (startY + dy.toInt()).coerceIn(
                            0,
                            metrics.heightPixels - minVisible,
                        )

                        val view = panelView ?: return@setOnTouchListener true

                        runCatching { windowManager.updateViewLayout(view, params) }
                            .onFailure { throwable ->
                                Timber.w(throwable, "Failed to move the floating panel")
                            }
                    }

                    true
                }

                else -> true
            }
        }
    }

    private fun startCollecting() {
        collectJob?.cancel()

        collectJob = lifecycleScope.launch {
            // Paint what is already buffered immediately. The panel used to stay empty until
            // the next update tick, which took as long as the configured interval - and never
            // filled at all when logging was paused at that moment, which read as "the
            // floating window is blank".
            runCatching { getLogsSnapshotUseCase() }
                .getOrNull()
                ?.let { snapshot -> safelyRender(snapshot) }

            getLogsFlowUseCase().collect { lines -> safelyRender(lines) }
        }
    }

    /**
     * One failing frame must neither end the stream nor reach the default handler: the panel
     * would freeze on the last frame (while the notification still claimed it was live), or the
     * service would take the whole process down.
     */
    private fun safelyRender(lines: List<LogLine>) {
        try {
            render(lines)
        } catch (throwable: Throwable) {
            if (throwable is CancellationException) throw throwable

            Timber.w(throwable, "Failed to render a floating log frame")
        }
    }

    private fun setPaused(value: Boolean) {
        paused = value
        pauseButton?.text = getString(if (paused) Strings.resume else Strings.pause)

        if (!paused) {
            // Resume has to repaint right away: logging may be paused/stopped, so waiting for
            // the next emission would leave the panel frozen on the pre-pause frame
            lastLines?.let { lines -> safelyRenderNow(lines) }
        }
    }

    private fun safelyRenderNow(lines: List<LogLine>) {
        try {
            renderNow(lines)
        } catch (throwable: Throwable) {
            if (throwable is CancellationException) throw throwable

            Timber.w(throwable, "Failed to repaint the floating log panel")
        }
    }

    private fun render(lines: List<LogLine>) {
        lastLines = lines

        if (paused) return

        // Throttle the repaints: the last frame is scheduled instead of dropped, so the panel
        // never lags behind the list it mirrors
        val now = SystemClock.elapsedRealtime()
        val wait = MIN_RENDER_INTERVAL_MS - (now - lastRenderAt)

        if (wait > 0) {
            scheduleRender(wait)
            return
        }

        renderNow(lines)
    }

    private fun scheduleRender(delayMs: Long) {
        val text = panelText ?: return

        pendingRender?.let { pending -> text.removeCallbacks(pending) }

        val runnable = Runnable {
            pendingRender = null

            if (!paused) {
                lastLines?.let { lines -> safelyRenderNow(lines) }
            }
        }

        pendingRender = runnable
        text.postDelayed(runnable, delayMs)
    }

    private fun renderNow(lines: List<LogLine>) {
        lastRenderAt = SystemClock.elapsedRealtime()
        lastLines = lines

        if (paused) return

        val text = panelText ?: return

        // Only the tail is rendered: a 60k-row buffer rebuilt into one string per tick would
        // burn the UI thread for no visible benefit (the panel shows a few dozen rows)
        val tail = if (lines.size > MAX_LINES) {
            lines.subList(lines.size - MAX_LINES, lines.size)
        } else {
            lines
        }

        val builder = StringBuilder(tail.size * 64)

        for (line in tail) {
            builder
                .append(line.level.letter)
                .append(' ')
                .append(line.tag)

            if (line.content.isNotEmpty()) {
                builder.append(": ").append(line.content)
            }

            builder.append('\n')
        }

        text.text = builder

        panelScroll?.post {
            runCatching { panelScroll?.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()
}
