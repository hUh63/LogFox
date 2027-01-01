package com.f0x1d.logfox.feature.logging.presentation.overlay

import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewTreeObserver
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
import com.f0x1d.logfox.feature.preferences.api.domain.logs.GetLogsTextSizeFlowUseCase
import com.f0x1d.logfox.feature.strings.Strings
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.catch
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

        /** Rows painted before the panel has been measured (finish the first frame quickly). */
        private const val DEFAULT_VISIBLE_LINES = 60
        private const val MIN_VISIBLE_LINES = 8

        private const val TAP_SLOP_DP = 6f

        // The buffer can update faster than anyone can read it; rebuilding the tail string on
        // every emission kept the main thread busy for no visible benefit
        private const val MIN_RENDER_INTERVAL_MS = 120L

        // How much of the panel has to stay on screen while dragging
        private const val MIN_VISIBLE_DP = 72

        // Smallest panel the resize handles stop at
        private const val MIN_WIDTH_DP = 180
        private const val MIN_HEIGHT_DP = 120

        private const val PREFS_NAME = "overlay_panel"
        private const val KEY_X = "x"
        private const val KEY_Y = "y"
        private const val KEY_W = "width"
        private const val KEY_H = "height"

        /**
         * Opacity of the whole panel, stored in the same preference file as the bounds.
         *
         * Read as a float 0.3..1.0; an int value is read as a percentage (30..100), so a
         * SeekBar preference works without this falling back to the default. Nothing writes the
         * key yet - the default is what the panel has always looked like.
         */
        private const val KEY_ALPHA = "alpha"
        private const val DEFAULT_ALPHA = 0.85f
        private const val DEFAULT_PERCENT = 85
        private const val MIN_ALPHA = 0.3f
        private const val MAX_ALPHA = 1.0f

        /** Text size of the panel until the main list's preference is read (the layout's 10sp). */
        private const val DEFAULT_TEXT_SIZE_SP = 10f

        // The log list allows a much wider range than a 320dp overlay can show: clamped so the
        // panel stays usable whatever the preference says
        private const val MIN_TEXT_SIZE_SP = 8
        private const val MAX_TEXT_SIZE_SP = 24

        // The panel was designed dark: these are the night colours of overlay_log_panel.xml,
        // repeated here because the day ones have to be applied by code (the layout carries one
        // background per view, not a ?attr color)
        private val COLOR_NIGHT_BACKGROUND = 0xFF101214.toInt()
        private val COLOR_NIGHT_HEADER = 0xFF1E2124.toInt()
        private val COLOR_NIGHT_TITLE = 0xFF9AA0A6.toInt()
        private val COLOR_NIGHT_TEXT = 0xFFE3E3E3.toInt()

        private val COLOR_DAY_BACKGROUND = 0xFFF7F8FA.toInt()
        private val COLOR_DAY_HEADER = 0xFFE8EAED.toInt()
        private val COLOR_DAY_TITLE = 0xFF5F6368.toInt()
        private val COLOR_DAY_TEXT = 0xFF202124.toInt()

        // Edge flags for the resize handles
        private const val EDGE_LEFT = 1
        private const val EDGE_TOP = 2
        private const val EDGE_RIGHT = 4
        private const val EDGE_BOTTOM = 8
    }

    @Inject
    internal lateinit var getLogsFlowUseCase: GetLogsFlowUseCase

    @Inject
    internal lateinit var getLogsSnapshotUseCase: GetLogsSnapshotUseCase

    @Inject
    internal lateinit var mainActivityPendingIntentProvider: MainActivityPendingIntentProvider

    /**
     * The text size of the log list, which the panel follows so the two never disagree. It needs
     * no switch of its own: whoever reads the list also reads the panel.
     */
    @Inject
    internal lateinit var getLogsTextSizeFlowUseCase: GetLogsTextSizeFlowUseCase

    private lateinit var windowManager: WindowManager

    private var panelView: View? = null
    private var panelParams: WindowManager.LayoutParams? = null
    private var panelText: TextView? = null
    private var panelScroll: ScrollView? = null
    private var pauseButton: TextView? = null
    private var newLogsButton: TextView? = null

    private var collectJob: Job? = null
    private var textSizeJob: Job? = null
    private var paused = false

    /** Text size last applied to [panelText], in sp. */
    private var currentTextSizeSp = DEFAULT_TEXT_SIZE_SP

    private var lastRenderAt = 0L

    /** Snapshot last painted; a repeated emission of the same instance needs no repaint. */
    private var lastRenderedLines: List<LogLine>? = null

    /**
     * Text last handed to the panel TextView.
     *
     * A new snapshot with the same visible tail (a tick that only appended rows the panel does
     * not show, a re-anchor after resuming) rebuilt and re-assigned an identical string, and
     * `setText` then ran a full text layout for a frame that did not change.
     */
    private var appliedText: String? = null

    /**
     * True while the newest line should stay in view. Every tick used to force the scroll to
     * the bottom, so scrolling up to read an earlier line was undone 120 ms later.
     */
    private var followTail = true
    private var scrollWatcher: ViewTreeObserver.OnScrollChangedListener? = null

    /** Reused across frames: a fresh builder per tick was pure garbage for a 300-row tail. */
    private val renderBuilder = StringBuilder(MAX_LINES * 64)
    private var pendingRender: Runnable? = null

    // Kept so resuming can repaint immediately: if logging itself is paused/stopped the flow
    // emits nothing new, and the panel would stay frozen on the pre-pause frame
    @Volatile
    private var lastLines: List<LogLine>? = null

    /** Last painted tail line id: the anchor of the unread counter while the user reads history. */
    private var lastPaintedTailId: Long = -1L

    /** New lines arrived since the panel stopped following; -1 = the chip is hidden. */
    private var unreadLines: Int = -1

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

        textSizeJob?.cancel()
        textSizeJob = null

        pendingRender?.let { pending -> panelText?.removeCallbacks(pending) }
        pendingRender = null

        hidePanel()

        runCatching {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        }

        super.onDestroy()
    }

    /**
     * A running service is not recreated for a configuration change, so the panel would keep the
     * colours of the mode it was created in - it has to be repainted by hand.
     */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)

        panelView?.let { view -> applyTheme(view) }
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

        restorePanelBounds(params)

        panelText = view.findViewById(R.id.panelText)
        panelScroll = view.findViewById(R.id.panelScroll)
        pauseButton = view.findViewById(R.id.pauseButton)
        newLogsButton = view.findViewById(R.id.newLogsButton)

        // Opacity, day/night colours and the log text size of the main list: a few property
        // writes on the view that was just inflated - nothing is re-inflated, the panel keeps
        // the size and position it was restored with
        applyAppearance(view)

        // A fresh TextView is empty: whatever the previous panel showed must be painted again
        appliedText = null

        followTail = true
        lastPaintedTailId = -1L
        unreadLines = -1
        updateNewLogsButton()

        newLogsButton?.setOnClickListener { jumpToTail() }

        panelScroll?.let { scroll ->
            val watcher = ViewTreeObserver.OnScrollChangedListener {
                val child = scroll.getChildAt(0) ?: return@OnScrollChangedListener

                val atTail = child.height - scroll.height - scroll.scrollY <= dp(24)

                if (atTail && !followTail) {
                    // Back at the newest line by hand: the unread chip has served its purpose
                    followTail = true
                    unreadLines = -1
                    updateNewLogsButton()
                    lastRenderedLines = null
                    lastLines?.let { lines -> safelyRenderNow(lines) }
                } else {
                    followTail = atTail
                }
            }

            scrollWatcher = watcher
            scroll.viewTreeObserver.addOnScrollChangedListener(watcher)
        }

        view.findViewById<TextView>(R.id.closeButton).setOnClickListener {
            stopSelf()
        }

        pauseButton?.apply {
            text = getString(Strings.pause)
            setOnClickListener { setPaused(!paused) }
        }

        // The whole header drags, and a tap (no movement) opens the app: the panel is often
        // used while another app is in front, and getting back to the full list meant finding
        // the launcher icon again. The title used to own a click listener, which made it
        // consume the touch and the header could not be dragged from the middle of the bar.
        installDrag(view.findViewById(R.id.panelHeader), params) {
            runCatching {
                mainActivityPendingIntentProvider.provide(OPEN_APP_INTENT_ID).send()
            }.onFailure { throwable ->
                Timber.w(throwable, "Failed to open the app from the floating panel")
            }
        }

        installResize(view.findViewById(R.id.resizeLeft), params, EDGE_LEFT)
        installResize(view.findViewById(R.id.resizeRight), params, EDGE_RIGHT)
        installResize(view.findViewById(R.id.resizeTop), params, EDGE_TOP)
        installResize(view.findViewById(R.id.resizeBottom), params, EDGE_BOTTOM)
        installResize(view.findViewById(R.id.resizeTopLeft), params, EDGE_LEFT or EDGE_TOP)
        installResize(view.findViewById(R.id.resizeTopRight), params, EDGE_RIGHT or EDGE_TOP)
        installResize(view.findViewById(R.id.resizeBottomLeft), params, EDGE_LEFT or EDGE_BOTTOM)
        installResize(view.findViewById(R.id.resizeBottomRight), params, EDGE_RIGHT or EDGE_BOTTOM)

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
        startFollowingTextSize()
    }

    private fun hidePanel() {
        val view = panelView ?: return
        scrollWatcher?.let { watcher ->
            runCatching { panelScroll?.viewTreeObserver?.removeOnScrollChangedListener(watcher) }
        }
        scrollWatcher = null
        panelView = null
        panelText = null
        panelScroll = null
        pauseButton = null
        newLogsButton = null
        panelParams = null
        appliedText = null
        unreadLines = -1
        lastPaintedTailId = -1L

        runCatching { windowManager.removeView(view) }
            .onFailure { throwable -> Timber.w(throwable, "Failed to remove the floating panel") }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun installDrag(
        handle: View?,
        params: WindowManager.LayoutParams,
        onTap: (() -> Unit)? = null,
    ) {
        if (handle == null) return

        val slop = TAP_SLOP_DP * resources.displayMetrics.density

        var startX = 0
        var startY = 0
        var touchX = 0f
        var touchY = 0f
        var moved = false

        handle.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x
                    startY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    moved = false
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - touchX
                    val dy = event.rawY - touchY

                    if (!moved && (abs(dx) > slop || abs(dy) > slop)) moved = true

                    if (moved) {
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

                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        onTap?.invoke()
                    } else {
                        rememberPanelBounds(params)
                    }

                    true
                }

                else -> true
            }
        }
    }

    /**
     * Resizes the panel by dragging an edge or a corner, like a free-form window.
     *
     * [edges] is a mask of [EDGE_LEFT]/[EDGE_TOP]/[EDGE_RIGHT]/[EDGE_BOTTOM]: dragging the left
     * or top side moves the origin as well, so the opposite side stays where the user put it.
     */
    @SuppressLint("ClickableViewAccessibility")
    private fun installResize(
        handle: View?,
        params: WindowManager.LayoutParams,
        edges: Int,
    ) {
        if (handle == null) return

        var startX = 0
        var startY = 0
        var startWidth = 0
        var startHeight = 0
        var downRawX = 0f
        var downRawY = 0f

        handle.setOnTouchListener { _, event ->
            val metrics = resources.displayMetrics
            val minWidth = dp(MIN_WIDTH_DP)
            val minHeight = dp(MIN_HEIGHT_DP)

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x
                    startY = params.y
                    startWidth = params.width
                    startHeight = params.height
                    downRawX = event.rawX
                    downRawY = event.rawY
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downRawX).toInt()
                    val dy = (event.rawY - downRawY).toInt()

                    var width = startWidth
                    var height = startHeight
                    var x = startX
                    var y = startY

                    if (edges and EDGE_RIGHT != 0) width = startWidth + dx
                    if (edges and EDGE_LEFT != 0) {
                        width = startWidth - dx
                        x = startX + dx
                    }
                    if (edges and EDGE_BOTTOM != 0) height = startHeight + dy
                    if (edges and EDGE_TOP != 0) {
                        height = startHeight - dy
                        y = startY + dy
                    }

                    // The opposite side must not move when the minimum is reached
                    if (width < minWidth) {
                        if (edges and EDGE_LEFT != 0) x -= minWidth - width
                        width = minWidth
                    }
                    if (height < minHeight) {
                        if (edges and EDGE_TOP != 0) y -= minHeight - height
                        height = minHeight
                    }

                    width = width.coerceAtMost(metrics.widthPixels)
                    height = height.coerceAtMost(metrics.heightPixels)
                    x = x.coerceAtLeast(0)
                    y = y.coerceAtLeast(0)

                    params.width = width
                    params.height = height
                    params.x = x
                    params.y = y

                    val view = panelView ?: return@setOnTouchListener true

                    runCatching { windowManager.updateViewLayout(view, params) }
                        .onFailure { throwable ->
                            Timber.w(throwable, "Failed to resize the floating panel")
                        }

                    true
                }

                MotionEvent.ACTION_UP -> {
                    rememberPanelBounds(params)
                    true
                }

                else -> true
            }
        }
    }

    private fun prefs() = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)

    // ----------------------------------------------------------------- look of the panel

    /**
     * Puts the panel's look on a freshly inflated view: the opacity from the preference, the
     * day/night colours of the system and the log text size of the main list.
     *
     * Everything here is a couple of property writes on views that already exist - nothing is
     * re-inflated and the panel keeps its size and position.
     */
    private fun applyAppearance(view: View) {
        view.alpha = panelOpacity()

        applyTheme(view)

        panelText?.setTextSize(TypedValue.COMPLEX_UNIT_SP, currentTextSizeSp)
    }

    /**
     * Opacity of the whole panel, clamped to [MIN_ALPHA]..[MAX_ALPHA].
     *
     * The preference lives in the same file as the bounds (`overlay_panel`): a float 0.3..1.0 is
     * what this writes and reads; an int is read as a percentage (30..100), so a SeekBar
     * preference can use it without the panel silently falling back to the default. Nothing
     * writes the key yet, so an untouched install keeps [DEFAULT_ALPHA].
     */
    private fun panelOpacity(): Float {
        val stored = runCatching { prefs().getFloat(KEY_ALPHA, DEFAULT_ALPHA) }.getOrNull()

        if (stored != null) return stored.coerceIn(MIN_ALPHA, MAX_ALPHA)

        // Stored as an int (a percentage) rather than falling back to the default
        val percent = runCatching { prefs().getInt(KEY_ALPHA, DEFAULT_PERCENT) }
            .getOrDefault(DEFAULT_PERCENT)

        return (percent / 100f).coerceIn(MIN_ALPHA, MAX_ALPHA)
    }

    /**
     * Day or night, following the system.
     *
     * The layout carries the night colours (the panel was designed dark, the backgrounds are
     * hardcoded hex there); on a light system the three surfaces are repainted so the text stays
     * readable. The buttons keep their accent colours - they are readable on both.
     */
    private fun applyTheme(view: View) {
        val night = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

        runCatching {
            view.setBackgroundColor(if (night) COLOR_NIGHT_BACKGROUND else COLOR_DAY_BACKGROUND)

            view.findViewById<View>(R.id.panelHeader)?.setBackgroundColor(
                if (night) COLOR_NIGHT_HEADER else COLOR_DAY_HEADER,
            )

            view.findViewById<TextView>(R.id.panelTitle)?.setTextColor(
                if (night) COLOR_NIGHT_TITLE else COLOR_DAY_TITLE,
            )

            panelText?.setTextColor(if (night) COLOR_NIGHT_TEXT else COLOR_DAY_TEXT)
        }.onFailure { throwable -> Timber.w(throwable, "Failed to theme the floating panel") }
    }

    /**
     * Follows the log text size of the main list, so a user who enlarged the log text does not
     * have to read a 10sp panel (and the other way round). There is no switch of its own.
     *
     * A changed size invalidates the frame: what fits the panel is a different number of lines
     * now, and the text on screen was laid out with the old size.
     */
    private fun applyTextSize(sizeSp: Int) {
        val clamped = sizeSp.coerceIn(MIN_TEXT_SIZE_SP, MAX_TEXT_SIZE_SP)

        if (clamped.toFloat() == currentTextSizeSp) return

        currentTextSizeSp = clamped.toFloat()

        val text = panelText ?: return

        text.setTextSize(TypedValue.COMPLEX_UNIT_SP, clamped.toFloat())

        appliedText = null
        lastRenderedLines = null

        lastLines?.let { lines -> safelyRenderNow(lines) }
    }

    private fun startFollowingTextSize() {
        textSizeJob?.cancel()

        textSizeJob = lifecycleScope.launch {
            val flow = runCatching { getLogsTextSizeFlowUseCase() }.getOrNull() ?: return@launch

            flow.catch { throwable -> Timber.w(throwable, "Floating panel: lost the log text size") }
                .collect { size -> applyTextSize(size) }
        }
    }

    /** Restores the last position and size, clamped to the current screen. */
    private fun restorePanelBounds(params: WindowManager.LayoutParams) {
        val metrics = resources.displayMetrics
        val savedX = prefs().getInt(KEY_X, params.x)
        val savedY = prefs().getInt(KEY_Y, params.y)
        val savedWidth = prefs().getInt(KEY_W, params.width)
        val savedHeight = prefs().getInt(KEY_H, params.height)

        val width = savedWidth.coerceIn(dp(MIN_WIDTH_DP), metrics.widthPixels)
        val height = savedHeight.coerceIn(dp(MIN_HEIGHT_DP), metrics.heightPixels)

        params.width = width
        params.height = height
        params.x = savedX.coerceIn(dp(MIN_VISIBLE_DP) - width, metrics.widthPixels - dp(MIN_VISIBLE_DP))
        params.y = savedY.coerceIn(0, metrics.heightPixels - dp(MIN_VISIBLE_DP))
    }

    private fun rememberPanelBounds(params: WindowManager.LayoutParams) {
        runCatching {
            prefs().edit()
                .putInt(KEY_X, params.x)
                .putInt(KEY_Y, params.y)
                .putInt(KEY_W, params.width)
                .putInt(KEY_H, params.height)
                .apply()
        }
    }

    private fun startCollecting() {
        collectJob?.cancel()

        collectJob = lifecycleScope.launch {
            // Paint what is already buffered immediately. The panel used to stay empty until
            // the next update tick, which took as long as the configured interval - and never
            // filled at all when logging was paused at that moment, which read as "the
            // floating window is blank".
            try {
                getLogsSnapshotUseCase()
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (throwable: Throwable) {
                Timber.w(throwable, "Reading the initial floating log snapshot failed")
                null
            }?.let { snapshot -> safelyRender(snapshot) }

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
            lastRenderedLines = null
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

        // The user scrolled up to read an earlier line: the panel text is left exactly where it
        // was (rebuilding the tail window would shift the lines under the finger as the buffer
        // evicts/appends) and only the unread counter moves; tapping the chip jumps back.
        if (!followTail) {
            // A cleared buffer restarts ids from 0: a shrinking tail id means the anchor
            // belongs to the previous session and would give a bogus unread count.
            val tailId = lines.lastOrNull()?.id ?: -1L

            if (lastPaintedTailId > 0L && tailId >= 0L && tailId < lastPaintedTailId) {
                lastPaintedTailId = tailId
                unreadLines = 0
                updateNewLogsButton()
                return
            }

            val unread = countLinesAfter(lines, lastPaintedTailId)

            if (unread != unreadLines) {
                unreadLines = unread
                updateNewLogsButton()
            }

            return
        }

        // The buffer hands out the same immutable snapshot while nothing arrived: repainting
        // it would rebuild hundreds of rows for an identical frame
        if (lines === lastRenderedLines) return

        val text = panelText ?: return

        lastRenderedLines = lines

        // Only what fits the panel is rendered: a 60k-row buffer rebuilt into one string per
        // tick would burn the UI thread for no visible benefit, and even the old 300-row tail
        // was several screens of text to measure and lay out every 120 ms
        val capacity = visibleLineCount(text)
        val tail = if (lines.size > capacity) {
            lines.subList(lines.size - capacity, lines.size)
        } else {
            lines
        }

        val builder = renderBuilder.apply { setLength(0) }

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

        val rendered = builder.toString()

        // Only touch the TextView when the panel would actually show something else: assigning
        // the same text still runs the whole text layout, and this runs every 120 ms
        if (rendered != appliedText) {
            appliedText = rendered
            text.text = rendered
        }

        if (followTail) {
            lastPaintedTailId = tail.lastOrNull()?.id ?: lastPaintedTailId

            if (unreadLines >= 0) {
                unreadLines = -1
                updateNewLogsButton()
            }

            panelScroll?.post {
                runCatching { panelScroll?.fullScroll(View.FOCUS_DOWN) }
            }
        }
    }

    /** Lines of [lines] whose id is newer than [anchorId] (ids ascend with buffer order). */
    private fun countLinesAfter(lines: List<LogLine>, anchorId: Long): Int {
        if (anchorId < 0L || lines.isEmpty()) return 0

        var low = 0
        var high = lines.size

        while (low < high) {
            val middle = (low + high) ushr 1

            if (lines[middle].id <= anchorId) low = middle + 1 else high = middle
        }

        return lines.size - low
    }

    /** "Jump to the newest line": resumes following and repaints at the tail immediately. */
    private fun jumpToTail() {
        followTail = true
        unreadLines = -1
        lastRenderedLines = null
        updateNewLogsButton()

        lastLines?.let { lines -> safelyRenderNow(lines) }
    }

    private fun updateNewLogsButton() {
        val button = newLogsButton ?: return
        val count = unreadLines

        if (count < 0) {
            if (button.visibility != View.GONE) button.visibility = View.GONE
            return
        }

        button.text = getString(Strings.new_logs_chip, count)
        if (button.visibility != View.VISIBLE) button.visibility = View.VISIBLE
    }

    /** How many rows fit the current panel height, with slack for a partially visible one. */
    private fun visibleLineCount(text: TextView): Int {
        val height = panelScroll?.height ?: 0
        val lineHeight = text.lineHeight

        if (height <= 0 || lineHeight <= 0) return DEFAULT_VISIBLE_LINES

        return (height / lineHeight + 2).coerceIn(MIN_VISIBLE_LINES, MAX_LINES)
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()
}
