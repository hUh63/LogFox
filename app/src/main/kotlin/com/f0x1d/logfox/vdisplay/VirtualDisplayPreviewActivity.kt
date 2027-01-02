package com.f0x1d.logfox.vdisplay

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.os.SystemClock
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.f0x1d.logfox.R
import com.f0x1d.logfox.core.context.toast
import com.f0x1d.logfox.databinding.ActivityVirtualDisplayPreviewBinding
import com.f0x1d.logfox.databinding.ItemVirtualDisplayAppBinding
import com.f0x1d.logfox.feature.logging.api.domain.PlayVirtualDisplayRecordingUseCase
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayAction
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayApp
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayFilter
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayLogRecorder
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayLogRecordingState
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayRecordStart
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayRecorder
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayRecording
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayScript
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayUseCase
import com.f0x1d.logfox.feature.logging.api.domain.parseVirtualDisplayGeometry
import com.f0x1d.logfox.feature.strings.Strings
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs
import javax.inject.Inject

/**
 * Full-screen page for the hidden virtual display.
 *
 * Replaces the old all-in-one dialog (whose scrollable wall of buttons was hard to use): the
 * page shows the live preview on top with a compact key/app/fullscreen toolbar, and the list of
 * launchable apps below it, the way a remote-screen app is laid out. Less frequent actions
 * (log window, recording, script, view size, stop) live in the toolbar overflow.
 */
@AndroidEntryPoint
class VirtualDisplayPreviewActivity : AppCompatActivity() {

    @Inject
    lateinit var virtualDisplayUseCase: VirtualDisplayUseCase

    @Inject
    lateinit var recorder: VirtualDisplayRecorder

    @Inject
    lateinit var playRecordingUseCase: PlayVirtualDisplayRecordingUseCase

    @Inject
    lateinit var logRecorder: VirtualDisplayLogRecorder

    private lateinit var binding: ActivityVirtualDisplayPreviewBinding

    private var captureJob: Job? = null

    /**
     * True while [startDisplay] is waiting for the use case.
     *
     * The placeholder button stayed enabled, so a double tap started two displays: the second
     * `start()` waited for the lifecycle lock (10-15 s) and then reused or replaced the display
     * the first one had just deployed, while both coroutines reported their own result.
     */
    private var starting = false

    /** Guards [decodeBuffers]/[decodeBufferIndex] against a second decode running at the same time. */
    private val decodeLock = Any()

    /** Cached SharedPreferences: [prefs] is called on every layout pass of the size dialogs. */
    private var cachedPrefs: android.content.SharedPreferences? = null

    /** True while the host FIFO stream is actively delivering frames. */
    @Volatile
    private var streamActive = false

    /**
     * True while a stream is open but its first frame has not arrived yet.
     *
     * [refreshNow] treats a stream without frames as "not streaming" and restarts the capture
     * loop; while the host was still opening the FIFO / decoding the first frame, every action
     * (each tap, key or script calls refreshNow) cancelled that stream and paid the first-frame
     * wait again, so rapid actions kept the preview on "Capturing..." indefinitely.
     */
    @Volatile
    private var streamConnecting = false

    /**
     * The host could not stream (legacy jar or a stream that produced no frame). Remembered
     * while polling is running so that every refreshNow() (each tap/key/script) does not start a
     * new 2.5 s first-frame wait before falling back to polling.
     *
     * Cleared when the polling window ends, so one missed first frame does not degrade the
     * preview to per-frame captures for the whole session.
     */
    private var streamUnsupported = false

    /**
     * How long the next polling run lasts before the stream is tried again.
     *
     * Doubles after every failed stream up to [STREAM_MAX_RETRY_MS]: a host that can never
     * stream (the bundled legacy jar) otherwise paid its 2.5 s first-frame timeout over and
     * over. Reset to [STREAM_RETRY_MS] on a streamed frame and on every display (re)start, since
     * a new host may be a different jar.
     */
    private var streamRetryDelayMs = STREAM_RETRY_MS

    /**
     * Delay before reopening a stream that delivered frames and then ended.
     *
     * A stream that died right after its first frame (FIFO drop, host restarting) used to be
     * reopened every 800 ms: a privileged `sh` process + FIFO close/open every second. The
     * delay doubles while the deaths are immediate and resets after a healthy run.
     */
    private var streamRestartDelayMs = STREAM_RESTART_DELAY_MS

    /** Consecutive stream frames whose decode returned null; reset on a decoded frame. */
    private var consecutiveDecodeFailures = 0

    /**
     * Whether the display is known to be running.
     *
     * Three states rather than a boolean that started as `true`: before the first probe the
     * page assumed the display was up, so a tap during the 250 ms confirmation window of a
     * display that was already stopped took the refresh branch instead of starting it.
     */
    @Volatile
    private var displayState = DISPLAY_UNKNOWN

    /**
     * Bumped by [onDisplayStarted], [onDisplayStopped] and [onDestroy]. Every async lifecycle
     * operation (sync, start, stop, geometry refresh) captures the generation at launch and
     * re-checks it after each suspension, so a stop can never be undone by a probe or start
     * that was already in flight and brings the capture stream back to life.
     */
    @Volatile
    private var sessionGeneration = 0

    /** Bumped by every [startDisplay] so a cancelled start's finally cannot reset a newer start's UI. */
    @Volatile
    private var startGeneration = 0

    /** Dialogs currently shown by this page, dismissed when it is destroyed. */
    private val openDialogs = ArrayList<androidx.appcompat.app.AlertDialog>()

    /** Shows [builder]'s dialog and tracks it until it is dismissed. */
    private fun showDialog(builder: MaterialAlertDialogBuilder) {
        val dialog = builder.show()

        openDialogs.add(dialog)
        dialog.setOnDismissListener { openDialogs.remove(dialog) }
    }

    private var syncJob: Job? = null
    private var startJob: Job? = null
    private var stopJob: Job? = null
    private var restartJob: Job? = null
    private var geometryJob: Job? = null

    private fun isSessionCurrent(generation: Int): Boolean =
        generation == sessionGeneration && !isFinishing && !isDestroyed

    /** True only while the display is known to be running. */
    private val displayRunning: Boolean
        get() = displayState == DISPLAY_RUNNING

    private var hasFrame = false
    /**
     * Status line cache keyed on primitive fields instead of a freshly built string: the frame
     * path runs 30-60 times a second and `"$displayId|$w|$h|$fps|$rec"` allocated a short-lived
     * string (plus the boxing of the ints) on every frame only to compare it with the previous.
     */
    private var statusKeyValid = false
    private var lastStatusDisplayId = -1
    private var lastStatusWidth = 0
    private var lastStatusHeight = 0
    private var lastStatusFps = 0
    private var lastStatusRecording = false

    /** When the first frame of the current display session arrived (geometry grace fallback). */
    private var firstFrameAt = 0L

    private var frameWidth = 0
    private var frameHeight = 0
    private val decodeBuffers = arrayOfNulls<Bitmap>(2)
    private var decodeBufferIndex = 0

    /**
     * Set in [onDestroy]: a decode that was in flight on a background thread must not put a
     * freshly decoded bitmap back into [decodeBuffers] after the activity already recycled them
     * (the bitmap would never be recycled nor shown - one leaked multi-MB frame per late decode).
     */
    @Volatile
    private var destroyed = false
    /** Replaced buffers waiting to be recycled on the main thread (see decodePreview). */
    private val staleDecodeBitmaps = ArrayList<Bitmap>()

    /** Reused by [decodePreview]: it decoded every frame three times, allocating Options each time. */
    private val boundsOptions = BitmapFactory.Options()
    private val decodeOptions = BitmapFactory.Options()
    private val decodeFallbackOptions = BitmapFactory.Options()

    private var fpsWindowStart = 0L
    private var fpsFrames = 0
    private var currentFps = 0

    private var cachedDisplayId: Int? = null
    private var lastGeometryRefreshAt = 0L

    /**
     * Bytes of the frame last decoded and shown. The screencap fallback caches its screenshot
     * for a second while the polling loop asks every 200 ms, so the very same array came back
     * ~4 times in a row - and was decoded (two BitmapFactory passes) and redrawn each time.
     */
    private var lastDecodedFrame: ByteArray? = null

    /**
     * Monotonic ticket taken before decoding a frame. Overlapping jobs (an old capture loop
     * unwinding while a new one starts, or a forced refresh racing the stream) used to reach
     * `setImageBitmap` out of decode order: the slower earlier decode overwrote the newer frame,
     * flickering the preview backwards. `displayFrame` drops any ticket <= the last one shown.
     */
    private val frameSequence = java.util.concurrent.atomic.AtomicLong(0L)

    @Volatile
    private var lastDisplayedSequence = 0L
    private var displayWidth = 0
    private var displayHeight = 0

    private var lastTouch: Pair<Float, Float> = -1f to -1f

    /**
     * When [lastTouch] was captured. The click listener fires for reasons other than a touch
     * (accessibility performClick, a keyboard/trackball click), and those used the *previous*
     * touch position: a stray click tapped wherever the user had touched last.
     */
    private var lastTouchAt = 0L

    /** Set when the last gesture became a drag/fling, so the click that follows is not a tap. */
    private var suppressNextClick = false
    private var dragStart: Pair<Float, Float> = -1f to -1f
    private var dragStartAt = 0L
    private var dragHandledByFling = false
    private var gestureDetector: GestureDetector? = null

    /**
     * Pinch zoom of the preview. The ImageView is scaled/translated around its centre (a view
     * transform only, the streamed frame is untouched) and [toDisplayPoint] inverts it before
     * the fitCenter mapping, so taps and swipes still land where the zoomed image shows.
     */
    private var zoomScale = 1f
    private var zoomPanX = 0f
    private var zoomPanY = 0f
    private var scaleDetector: ScaleGestureDetector? = null

    /** True while a pinch is in progress. */
    private var pinching = false

    /** Set once a pinch changed the zoom during the current gesture, so its lift is not a tap. */
    private var scaledDuringGesture = false

    private var fullscreen = false

    private var allApps: List<VirtualDisplayApp> = emptyList()
    private val shownApps = ArrayList<VirtualDisplayApp>()
    private val appIcons = HashMap<String, Drawable?>()
    private val iconRequests = HashSet<String>()
    private lateinit var appsAdapter: AppsAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        binding = ActivityVirtualDisplayPreviewBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // targetSdk 36 draws edge-to-edge: without this the app list and input row sit under
        // the gesture navigation bar
        ViewCompat.setOnApplyWindowInsetsListener(binding.bottomPanel) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.updatePadding(bottom = bars.bottom)
            insets
        }

        binding.toolbar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }
        binding.toolbar.setOnMenuItemClickListener { item -> onMenuItem(item.itemId) }

        restorePreviewSize()
        setupPreview()
        setupActions()
        setupApps()
        restoreState(savedInstanceState)
        updateMenuLabels()

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                logRecorder.state.collect {
                    updateMenuLabels()
                    statusKeyValid = false
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()

        loadApps()
        syncDisplayState()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)

        outState.putBoolean(KEY_FULLSCREEN, fullscreen)
        outState.putString(KEY_QUERY, binding.appSearch.text?.toString().orEmpty())
    }

    /**
     * Reconciles the page with the use case on every start: the display can be started or
     * stopped from the MCP side or the Logs menu while this page sits in the background, and
     * without this the page kept saying "not running" (or kept a capture loop that never
     * produced a frame) until it was reopened from scratch.
     */
    private fun syncDisplayState() {
        syncJob?.cancel()
        val generation = sessionGeneration
        syncJob = lifecycleScope.launch {
            try {
                var displayId = withContext(Dispatchers.IO) {
                    safely { virtualDisplayUseCase.runningDisplayId() }.getOrNull()
                }

                if (!isSessionCurrent(generation)) return@launch

                // One failed probe (a Shizuku binder blip) is not proof that the display is gone:
                // confirm a null answer before flipping the page to "not running" and stopping capture
                if (displayId == null) {
                    delay(DISPLAY_STOP_CONFIRM_DELAY_MS)

                    if (!isSessionCurrent(generation)) return@launch

                    displayId = withContext(Dispatchers.IO) {
                        safely { virtualDisplayUseCase.runningDisplayId() }.getOrNull()
                    }
                }

                if (!isSessionCurrent(generation)) return@launch

                // The probe is asynchronous: the page may have gone to the background meanwhile,
                // and starting a capture loop there would keep streaming until the next start
                if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return@launch

                when {
                    // A confirmed "no display" must leave the page on "not running", also from the
                    // UNKNOWN state, so the placeholder button starts a new one
                    displayId == null -> if (displayState != DISPLAY_STOPPED) onDisplayStopped()

                    displayState != DISPLAY_RUNNING -> {
                        // `displayId` was just read from runningDisplayId() above (null takes the
                        // first branch); probing a third time right before onDisplayStarted() was
                        // another privileged round trip (up to two processes) for the same answer
                        if (!isSessionCurrent(generation)) return@launch

                        onDisplayStarted(displayId)
                    }

                    captureJob?.isActive != true -> startCaptureLoop()
                }
            } finally {
                if (generation == sessionGeneration) syncJob = null
            }
        }
    }

    private fun restoreState(state: Bundle?) {
        fullscreen = state?.getBoolean(KEY_FULLSCREEN, false) ?: false
        binding.bottomPanel.isVisible = !fullscreen

        state?.getString(KEY_QUERY)?.takeIf { it.isNotEmpty() }?.let { query ->
            binding.appSearch.setText(query)
            binding.appSearch.setSelection(query.length)
        }
    }

    /** Like runCatching, but lets coroutine cancellation propagate instead of swallowing it. */
    private suspend fun <T> safely(block: suspend () -> T): Result<T> = try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        Result.failure(e)
    }

    override fun onResume() {
        super.onResume()

        // The step recorder can be started/stopped from MCP while this page is in the background
        updateMenuLabels()
    }

    override fun onStop() {
        // Invalidate in-flight sync/geometry work before cancelling: a probe that was already
        // suspended must not finish after onStop and start a capture loop in background.
        //
        // startJob is deliberately NOT cancelled here: cancelling it reached
        // VirtualDisplayUseCase.start()'s CancellationException handler, which tore down the
        // host it had just spawned - merely backgrounding the page (Home, screen off) silently
        // lost a start the user had just requested and reported "not running" on return. The
        // job keeps running; sessionGeneration makes it skip the UI/capture update while
        // stopped, and onStart's syncDisplayState() picks the running display up again.
        sessionGeneration++
        syncJob?.cancel()
        restartJob?.cancel()
        geometryJob?.cancel()

        // Keep the reference: startCaptureLoop() joins the previous job so its stream cleanup
        // (rm vdisplay.stream over Shizuku) finishes before a new stream is opened. Nulling it
        // here let a quick stop/start race the cleanup and orphan two FIFO readers.
        captureJob?.cancel()
        streamActive = false
        streamConnecting = false

        super.onStop()
    }

    override fun onDestroy() {
        sessionGeneration++
        startGeneration++
        // A dialog is its own window: leaving one behind when the page is destroyed threw
        // WindowLeaked (the replay picker also kept the whole recordings list reachable)
        openDialogs.toList().forEach { dialog -> runCatching { dialog.dismiss() } }
        openDialogs.clear()
        syncJob?.cancel()
        startJob?.cancel()
        stopJob?.cancel()
        restartJob?.cancel()
        geometryJob?.cancel()

        // Cancelled explicitly instead of waiting for lifecycleScope to do it in onDestroy: the
        // capture loop's finally block removes the stream request file over Shizuku, and it has
        // to run before the next page opens its own stream (with a longer window than the
        // framework gives a destroyed scope)
        captureJob?.cancel()
        streamActive = false
        streamConnecting = false
        starting = false

        binding.previewImage.setImageDrawable(null)

        // Stop late decodes first; the lock below still waits for one already storing its bitmap,
        // so everything in the buffers at this point is recycled
        destroyed = true

        synchronized(decodeLock) {
            // The view no longer draws them: release the decoded frames now instead of leaving
            // two full-size bitmaps (several MB each) for the GC to find later.
            decodeBuffers.forEach { bitmap -> bitmap?.recycle() }
            decodeBuffers.fill(null)
            staleDecodeBitmaps.forEach { bitmap -> if (!bitmap.isRecycled) bitmap.recycle() }
            staleDecodeBitmaps.clear()
            decodeBufferIndex = 0
        }

        // The icon cache holds one Drawable per package for as long as the process lives and
        // this page is opened/closed repeatedly; pending requests must not outlive the adapter
        // that asked for them either
        appIcons.clear()
        iconRequests.clear()

        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)

        // The preview size is expressed in weights / dp: re-apply it after a rotation
        restorePreviewSize()

        // A zoomed view's pan limits depend on the view size: start a rotation at 1:1
        resetZoom()

        // Window insets were dispatched to the layout registered in onCreate; after a rotation
        // (or entering/leaving split-screen) ask for them again so the bottom panel keeps its
        // navigation bar padding
        androidx.core.view.ViewCompat.requestApplyInsets(binding.root)
    }

    // ---------------------------------------------------------------------------------------
    // Toolbar / menu
    // ---------------------------------------------------------------------------------------

    private fun onMenuItem(itemId: Int): Boolean = when (itemId) {
        R.id.action_restart -> {
            restartDisplay()
            true
        }

        R.id.action_refresh -> {
            refreshNow(force = true)
            true
        }

        R.id.action_more -> {
            showMoreMenu()
            true
        }

        R.id.action_log_window -> {
            toggleLogWindow()
            true
        }

        R.id.action_record_steps -> {
            toggleStepRecording()
            true
        }

        R.id.action_replay -> {
            showReplayPicker()
            true
        }

        R.id.action_record_logs -> {
            toggleLogRecording()
            true
        }

        R.id.action_script -> {
            showScriptDialog()
            true
        }

        R.id.action_open_component -> {
            showComponentDialog()
            true
        }

        R.id.action_view_size -> {
            showViewSizeDialog()
            true
        }

        R.id.action_stop -> {
            stopDisplay()
            true
        }

        else -> false
    }

    private data class MoreEntry(val id: Int, val title: String)

    /**
     * The entries of the «more» popup, with the same live titles the toolbar overflow used to
     * show (hide/show log window, record/stop recording, record/stop log recording).
     */
    private fun moreEntries(): List<MoreEntry> = listOf(
        MoreEntry(
            R.id.action_log_window,
            getString(
                if (virtualDisplayUseCase.isLogWindowVisible()) {
                    Strings.virtual_display_hide_log_window
                } else {
                    Strings.virtual_display_show_log_window
                },
            ),
        ),
        MoreEntry(
            R.id.action_record_steps,
            getString(
                if (recorder.isRecording()) Strings.virtual_display_record_stop
                else Strings.virtual_display_record_steps,
            ),
        ),
        MoreEntry(R.id.action_replay, getString(Strings.virtual_display_record_replay)),
        MoreEntry(
            R.id.action_record_logs,
            getString(
                if (logRecorder.state.value == VirtualDisplayLogRecordingState.RECORDING) {
                    Strings.virtual_display_log_record_stop
                } else {
                    Strings.virtual_display_log_record_start
                },
            ),
        ),
        MoreEntry(R.id.action_script, getString(Strings.virtual_display_script)),
        MoreEntry(R.id.action_open_component, getString(Strings.virtual_display_open_component)),
        MoreEntry(R.id.action_view_size, getString(Strings.virtual_display_view_size)),
        MoreEntry(R.id.action_stop, getString(Strings.virtual_display_stop)),
    )

    /**
     * A wrapping popup instead of the toolbar overflow: a `ListMenuItemView` is single-line, so
     * «Stop virtual display» / «Hide log window» were clipped on narrow screens and at larger
     * font scales. This one gets `maxLines=3` and the full width of the anchor.
     */
    private fun showMoreMenu() {
        val entries = moreEntries()
        val titles = entries.map { it.title }

        val popup = androidx.appcompat.widget.ListPopupWindow(this)

        popup.setAdapter(
            android.widget.ArrayAdapter(this, R.layout.item_vd_more_menu, R.id.vd_more_title, titles),
        )
        popup.anchorView = binding.toolbar
        popup.isModal = true
        popup.width = (resources.displayMetrics.widthPixels * 0.72f).toInt()
        popup.setOnItemClickListener { _, _, position, _ ->
            popup.dismiss()

            val entry = entries.getOrNull(position) ?: return@setOnItemClickListener

            onMenuItem(entry.id)
        }
        popup.show()
    }

    private fun updateMenuLabels() {
        val menu = binding.toolbar.menu

        menu.findItem(R.id.action_log_window)?.title = getString(
            if (virtualDisplayUseCase.isLogWindowVisible()) {
                Strings.virtual_display_hide_log_window
            } else {
                Strings.virtual_display_show_log_window
            },
        )

        menu.findItem(R.id.action_record_steps)?.title = getString(
            if (recorder.isRecording()) Strings.virtual_display_record_stop
            else Strings.virtual_display_record_steps,
        )

        menu.findItem(R.id.action_record_logs)?.title = getString(
            if (logRecorder.state.value == VirtualDisplayLogRecordingState.RECORDING) {
                Strings.virtual_display_log_record_stop
            } else {
                Strings.virtual_display_log_record_start
            },
        )
    }

    // ---------------------------------------------------------------------------------------
    // Preview: state, capture loop, gestures
    // ---------------------------------------------------------------------------------------

    private fun setupPreview() {
        binding.placeholderButton.setOnClickListener {
            when (displayState) {
                DISPLAY_RUNNING -> refreshNow(force = true)

                // Not probed yet: ask the use case instead of guessing. syncDisplayState()
                // resumes capture when the display is up and flips the placeholder to "not
                // running" when it is not, so the next tap starts it
                DISPLAY_UNKNOWN -> syncDisplayState()

                DISPLAY_STOPPING -> Unit

                else -> startDisplay()
            }
        }

        gestureDetector = GestureDetector(
            this,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onFling(
                    first: MotionEvent?,
                    second: MotionEvent,
                    velocityX: Float,
                    velocityY: Float,
                ): Boolean {
                    if (first == null) return false

                    val from = toDisplayPoint(first.x, first.y)
                    val to = toDisplayPoint(second.x, second.y)

                    // A fling that starts or ends in the letterbox band injects nothing: marking
                    // it handled anyway swallowed the tap that followed (the gesture neither
                    // scrolled nor clicked)
                    if (from[0] < 0 || to[0] < 0) return false

                    dragHandledByFling = true

                    lifecycleScope.launch {
                        safely {
                            virtualDisplayUseCase.swipe(from[0], from[1], to[0], to[1])
                        }.getOrDefault(false)
                    }

                    return true
                }
            },
        )

        scaleDetector = ScaleGestureDetector(
            this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                    pinching = true
                    scaledDuringGesture = true
                    dragStart = -1f to -1f
                    // A pinch is not a tap: the click that follows the last finger must not tap
                    suppressNextClick = true

                    return true
                }

                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    val view = binding.previewImage
                    val viewWidth = view.width.toFloat()
                    val viewHeight = view.height.toFloat()

                    if (viewWidth <= 0f || viewHeight <= 0f) return true

                    val oldScale = zoomScale
                    val newScale = (oldScale * detector.scaleFactor).coerceIn(MIN_ZOOM, MAX_ZOOM)
                    val ratio = newScale / oldScale

                    // Keep the point under the pinch focus fixed: the view transforms around its
                    // centre (scale then translation), so the focus stays put when
                    // pan' = focus - ratio * (focus - pan), focus relative to the view centre.
                    val focusX = detector.focusX - viewWidth / 2f
                    val focusY = detector.focusY - viewHeight / 2f

                    zoomPanX = focusX - ratio * (focusX - zoomPanX)
                    zoomPanY = focusY - ratio * (focusY - zoomPanY)
                    zoomScale = newScale

                    clampZoom(viewWidth, viewHeight)
                    applyZoom()

                    return true
                }

                override fun onScaleEnd(detector: ScaleGestureDetector) {
                    pinching = false
                }
            },
        )

        binding.previewImage.setOnClickListener {
            if (suppressNextClick) {
                suppressNextClick = false
                return@setOnClickListener
            }

            // A click without a touch right before it (accessibility performClick, key/trackball
            // click) must not tap: lastTouch would be a position the user touched seconds ago
            if (SystemClock.uptimeMillis() - lastTouchAt >= MAX_CLICK_AFTER_TOUCH_MS) {
                return@setOnClickListener
            }

            val x = lastTouch.first
            val y = lastTouch.second

            if (frameWidth <= 0 || frameHeight <= 0 || x < 0 || y < 0) return@setOnClickListener

            val point = toDisplayPoint(x, y)

            if (point[0] < 0 || point[1] < 0) return@setOnClickListener

            lifecycleScope.launch {
                safely { virtualDisplayUseCase.tap(point[0], point[1]) }
            }
        }

        binding.previewImage.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastTouch = event.x to event.y
                    lastTouchAt = SystemClock.uptimeMillis()
                    dragStart = event.x to event.y
                    dragStartAt = SystemClock.elapsedRealtime()
                    dragHandledByFling = false
                    suppressNextClick = false
                    scaledDuringGesture = false
                    pinching = false
                }

                // A second finger means a pinch: drop the drag tracking so lifting the fingers
                // does not inject a tap, a swipe or a long press
                MotionEvent.ACTION_POINTER_DOWN -> {
                    dragStart = -1f to -1f
                    suppressNextClick = true
                }
            }

            // The scale detector sees every event (it needs both pointers of the gesture); the
            // drag/fling detector only sees a single-finger gesture that is not a pinch
            scaleDetector?.onTouchEvent(event)

            if (event.pointerCount <= 1 && !scaledDuringGesture) {
                gestureDetector?.onTouchEvent(event)
            }

            when (event.actionMasked) {
                MotionEvent.ACTION_UP -> {
                    lastTouch = event.x to event.y
                    // performClick() runs right after this event: the click listener checks
                    // this stamp to tell a real tap from an accessibility/keyboard click
                    lastTouchAt = SystemClock.uptimeMillis()

                    val start = dragStart
                    dragStart = -1f to -1f

                    // A slow drag used to do nothing (neither a click nor a fling): scrolling
                    // inside an app on the display needs exactly this path
                    var dragged = dragHandledByFling

                    if (!dragHandledByFling && !scaledDuringGesture && start.first >= 0f) {
                        val dx = event.x - start.first
                        val dy = event.y - start.second
                        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop

                        if (abs(dx) > touchSlop || abs(dy) > touchSlop) {
                            // The touch listener returns false so View.onTouchEvent still runs
                            // performClick(): without this a slow drag also tapped the start point
                            dragged = true

                            val from = toDisplayPoint(start.first, start.second)
                            val to = toDisplayPoint(event.x, event.y)

                            if (from[0] >= 0 && to[0] >= 0) {
                                val duration = (SystemClock.elapsedRealtime() - dragStartAt)
                                    .coerceIn(50L, 2_000L)
                                    .toInt()

                                lifecycleScope.launch {
                                    safely {
                                        virtualDisplayUseCase.swipe(
                                            from[0],
                                            from[1],
                                            to[0],
                                            to[1],
                                            duration,
                                        )
                                    }
                                }
                            }
                        } else if (SystemClock.elapsedRealtime() - dragStartAt >= LONG_PRESS_MS) {
                            // A finger that stayed put is a long press (context menu, selection):
                            // it used to do nothing at all. A stationary swipe with the press
                            // duration is how long-press is injected on a virtual display.
                            dragged = true

                            val point = toDisplayPoint(event.x, event.y)

                            if (point[0] >= 0 && point[1] >= 0) {
                                val duration = (SystemClock.elapsedRealtime() - dragStartAt)
                                    .coerceIn(LONG_PRESS_MS, 3_000L)
                                    .toInt()

                                lifecycleScope.launch {
                                    safely {
                                        virtualDisplayUseCase.swipe(
                                            point[0],
                                            point[1],
                                            point[0],
                                            point[1],
                                            duration,
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // OR: ACTION_POINTER_DOWN may already have suppressed the click (a quick
                    // two-finger tap that never reaches onScaleBegin leaves both flags false, and
                    // overwriting dropped the suppression -> an accidental tap was injected)
                    suppressNextClick = suppressNextClick || dragged || scaledDuringGesture
                }

                MotionEvent.ACTION_CANCEL -> {
                    dragStart = -1f to -1f
                    suppressNextClick = false
                    scaledDuringGesture = false
                    pinching = false
                }
            }

            false
        }
    }

    private fun toDisplayPoint(viewX: Float, viewY: Float): IntArray {
        val width = frameWidth
        val height = frameHeight

        if (width <= 0 || height <= 0) return intArrayOf(-1, -1)

        // previewImage uses scaleType="fitCenter": the frame is scaled by the smaller ratio and
        // centred. ImageView.imageMatrix is the *user* matrix (identity unless setImageMatrix was
        // called), not the draw matrix fitCenter applies, so inverting it was a no-op: taps landed
        // on the wrong point and the right/bottom band beyond the frame width was dropped.
        val viewWidth = binding.previewImage.width.toFloat()
        val viewHeight = binding.previewImage.height.toFloat()

        if (viewWidth <= 0f || viewHeight <= 0f) return intArrayOf(-1, -1)

        // The pinch-zoom only scales and translates the view itself (scaleX/scaleY/translationX/Y
        // in applyZoom), and ViewGroup.dispatchTransformedTouchEvent already applies the inverse
        // of that transform to every MotionEvent before it reaches this view's onTouchListener.
        // So event.x/event.y here are in the *untransformed* layout coordinates: undoing the zoom
        // again (as this did) applied the inverse twice and taps/drags at zoom > 1 landed away
        // from where the user pointed (a tap at the right edge moved ~27% of the width to the left).
        val scale = minOf(viewWidth / width, viewHeight / height)
        val offsetX = (viewWidth - width * scale) / 2f
        val offsetY = (viewHeight - height * scale) / 2f

        val frameX = (viewX - offsetX) / scale
        val frameY = (viewY - offsetY) / scale

        if (frameX < 0f || frameY < 0f || frameX > width || frameY > height) return intArrayOf(-1, -1)

        var targetWidth = displayWidth
        var targetHeight = displayHeight

        // Without the real geometry a frame pixel cannot be mapped to a display pixel: the
        // frame is at most 720 px wide while the display is usually 1080x2400, so using the
        // frame size injected taps at ~2/3 of the intended position. Wait for the state probe
        // (started on the first frame) instead of injecting a wrong click.
        //
        // A host that never reports a geometry (the bundled legacy jar: fixed 720x1280, the
        // frame is the whole display) would leave that probe empty forever and every tap was
        // dropped silently. After a short grace the frame geometry is used instead.
        if (targetWidth <= 0 || targetHeight <= 0) {
            scheduleGeometryRefresh()

            val graceOver = firstFrameAt > 0L &&
                SystemClock.elapsedRealtime() - firstFrameAt >= GEOMETRY_FALLBACK_GRACE_MS

            if (!graceOver) return intArrayOf(-1, -1)

            targetWidth = width
            targetHeight = height
        }

        return intArrayOf(
            (frameX * targetWidth / width).toInt().coerceIn(0, targetWidth - 1),
            (frameY * targetHeight / height).toInt().coerceIn(0, targetHeight - 1),
        )
    }

    private fun clampZoom(viewWidth: Float, viewHeight: Float) {
        if (zoomScale <= MIN_ZOOM) {
            zoomScale = MIN_ZOOM
            zoomPanX = 0f
            zoomPanY = 0f
            return
        }

        // Keep the scaled image covering the view: the pan may not pull an edge inside
        val maxPanX = viewWidth * (zoomScale - 1f) / 2f
        val maxPanY = viewHeight * (zoomScale - 1f) / 2f

        zoomPanX = zoomPanX.coerceIn(-maxPanX, maxPanX)
        zoomPanY = zoomPanY.coerceIn(-maxPanY, maxPanY)
    }

    private fun applyZoom() {
        binding.previewImage.apply {
            scaleX = zoomScale
            scaleY = zoomScale
            translationX = zoomPanX
            translationY = zoomPanY
        }
    }

    /** Back to 1:1: the frame fills the fitCenter rect again. */
    private fun resetZoom() {
        pinching = false
        scaledDuringGesture = false

        if (zoomScale == MIN_ZOOM && zoomPanX == 0f && zoomPanY == 0f) return

        zoomScale = MIN_ZOOM
        zoomPanX = 0f
        zoomPanY = 0f
        applyZoom()
    }

    private fun startCaptureLoop() {
        val previous = captureJob
        previous?.cancel()

        // A loop started while the activity is STOPPED (e.g. a replay finishing after Home)
        // kept a Shizuku shell + FIFO reader + decoder running in the background. Keep the
        // reference to the cancelled job: clearing it made the next start skip previous.join()
        // and race the old stream cleanup (which deleted the new stream request file)
        if (!displayRunning) return
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return

        captureJob = lifecycleScope.launch {
            // Wait for the old loop's stream cleanup first: its finally block removes the
            // stream request file, and doing that after the new stream wrote it made the host
            // stop streaming, which permanently degraded live preview to slow per-frame polling.
            // Bounded: a cleanup stuck on a dead Shizuku/ADB binder (the process was in the
            // background, the link went away) used to block this join forever, so coming back
            // from Home left the preview frozen until the activity was recreated.
            if (previous != null) {
                val joined = withTimeoutOrNull(STREAM_CLEANUP_JOIN_TIMEOUT_MS) { previous.join() }

                if (joined == null) {
                    android.util.Log.w(
                        "VdPreview",
                        "Previous capture loop did not finish within $STREAM_CLEANUP_JOIN_TIMEOUT_MS ms",
                    )
                }
            }

            var allowStream = !streamUnsupported

            while (isActive && displayRunning) {
                if (allowStream) {
                    var streamedFrames = 0
                    var displayedFrames = 0
                    streamActive = false
                    streamConnecting = true
                    val streamStartedAt = SystemClock.elapsedRealtime()
                    var lastDisplayedAt = streamStartedAt

                    try {
                        kotlinx.coroutines.coroutineScope {
                            // A stream that keeps delivering bytes nobody can turn into a picture
                            // (corrupt/undecodable frames, decoder wedged) looks alive to every
                            // byte-based check: the preview then stays on its last frame forever
                            // and only a manual refresh or an activity restart recovered it. This
                            // watchdog restarts the stream (and reconnects) once frames have been
                            // arriving but none was displayed for STREAM_STALL_TIMEOUT_MS.
                            val stallWatchdog = launch {
                                while (isActive) {
                                    delay(STREAM_STALL_CHECK_MS)

                                    if (SystemClock.elapsedRealtime() - lastDisplayedAt > STREAM_STALL_TIMEOUT_MS) {
                                        android.util.Log.w(
                                            "VdPreview",
                                            "stream stalled: $streamedFrames frame(s) received, $displayedFrames displayed",
                                        )
                                        throw IllegalStateException("virtual display stream stalled")
                                    }
                                }
                            }

                            try {
                                // The decoder is slower than the host on a busy screen: keep only the
                                // newest frame instead of letting a 64-frame backlog build up
                                virtualDisplayUseCase.previewStream(STREAM_WIDTH).conflate().collect { frame ->
                                    streamedFrames++
                                    streamActive = true

                                    if (onStreamFrame(frame)) {
                                        displayedFrames++
                                        lastDisplayedAt = SystemClock.elapsedRealtime()
                                    }
                                }
                            } finally {
                                stallWatchdog.cancel()
                            }
                        }
                    } catch (cancellation: CancellationException) {
                        throw cancellation
                    } catch (throwable: Throwable) {
                        // Host ended the stream (display gone, FIFO closed, decode error): fall
                        // through to the retry / polling path below. Previously runCatching also
                        // swallowed CancellationException here.
                        android.util.Log.w("VdPreview", "virtual display stream ended", throwable)
                    }

                    streamConnecting = false
                    streamActive = false

                    if (!isActive || !displayRunning) break

                    if (streamedFrames > 0) {
                        streamUnsupported = false
                        streamRetryDelayMs = STREAM_RETRY_MS

                        if (SystemClock.elapsedRealtime() - streamStartedAt >= STREAM_HEALTHY_MS) {
                            streamRestartDelayMs = STREAM_RESTART_DELAY_MS
                        }

                        delay(streamRestartDelayMs)
                        streamRestartDelayMs =
                            (streamRestartDelayMs * 2).coerceAtMost(STREAM_MAX_RESTART_DELAY_MS)
                        continue
                    }

                    // No frame at all: the host does not stream here. Do not pay the first-frame
                    // timeout again on the next loop restart (every action calls refreshNow).
                    streamUnsupported = true
                    allowStream = false
                }

                // Polling is a fallback, not a life sentence: retry the live stream after a
                // bounded window, so one missed first frame (busy host, Shizuku blip) does not
                // keep the page on slow per-frame captures for the whole session. The window
                // backs off, because a host that cannot stream at all (the bundled legacy jar)
                // pays a 2.5 s first-frame timeout every time it is asked.
                val retryStreamAt = SystemClock.elapsedRealtime() + streamRetryDelayMs

                while (isActive && displayRunning && SystemClock.elapsedRealtime() < retryStreamAt) {
                    val startedAt = SystemClock.elapsedRealtime()
                    val shown = captureOnce()
                    val elapsed = SystemClock.elapsedRealtime() - startedAt

                    if (shown) {
                        delay((LIVE_INTERVAL_MS - elapsed).coerceAtLeast(0L))
                    } else {
                        delay(CAPTURE_FAIL_RETRY_MS)
                    }
                }

                // The window is over: allow the stream again (the flag used to be permanent, so
                // one missed first frame degraded the preview to polling for the whole session)
                // and grow the next window
                streamUnsupported = false
                streamRetryDelayMs = (streamRetryDelayMs * 2).coerceAtMost(STREAM_MAX_RETRY_MS)
                allowStream = true
            }
        }
    }

    private fun refreshNow(force: Boolean) {
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        if (displayState == DISPLAY_STOPPING) return

        // While the live stream delivers frames an action's effect arrives on its own; the
        // polling fallback restarts the loop.
        if (!streamActive) {
            // A stream still waiting for its first frame counts as live unless the caller
            // forced a refresh: see streamConnecting
            if (streamConnecting && !force) return

            startCaptureLoop()
            return
        }

        // A forced refresh (menu / placeholder button) means "show the current screen now":
        // with a live stream running this used to be a no-op, so a wedged stream left the
        // refresh button doing nothing. Restarting cancels the stream and joins its cleanup.
        if (force) startCaptureLoop()
    }

    /**
     * Decodes and shows one streamed frame; false when the frame could not be decoded.
     *
     * A null decode used to `return` silently: the frame was consumed, the screen did not move,
     * the byte-level liveness checks still saw traffic and nothing ever reconnected. After
     * [MAX_DECODE_FAILURES] consecutive failures the stream is failed on purpose so the capture
     * loop reconnects (a fresh host writer + fresh decoder usually recovers the picture) and the
     * failure is logged.
     */
    private suspend fun onStreamFrame(frame: ByteArray): Boolean {
        if (isFinishing || isDestroyed) return false

        val sequence = frameSequence.incrementAndGet()
        val bitmap = withContext(Dispatchers.Default) { decodePreview(frame) }

        if (bitmap == null) {
            consecutiveDecodeFailures++

            android.util.Log.w(
                "VdPreview",
                "stream frame could not be decoded (${frame.size} B, failure $consecutiveDecodeFailures)",
            )

            if (consecutiveDecodeFailures >= MAX_DECODE_FAILURES) {
                consecutiveDecodeFailures = 0
                throw IllegalStateException("stream frames are not decodable")
            }

            return false
        }

        consecutiveDecodeFailures = 0
        displayFrame(bitmap, sequence)
        return true
    }

    private suspend fun captureOnce(): Boolean {
        if (!displayRunning || isFinishing || isDestroyed) return false

        val frame = safely { virtualDisplayUseCase.capturePreview() }.getOrNull()

        // Same array instance = the cached screenshot of the previous capture, i.e. the same
        // pixels: nothing to decode and nothing to redraw.
        if (frame != null && frame === lastDecodedFrame) return true

        val sequence = frameSequence.incrementAndGet()
        val bitmap = frame?.let { bytes ->
            withContext(Dispatchers.Default) { decodePreview(bytes) }
        }

        if (bitmap != null) {
            if (displayFrame(bitmap, sequence)) lastDecodedFrame = frame
            return true
        }

        // Distinguish "display is gone" from "one frame failed": a stopped display must not
        // keep the page saying "Capturing..." forever (which is exactly what the old dialog did).
        // A failed probe is not "gone" either - confirm before stopping the capture loop.
        val displayId = safely { virtualDisplayUseCase.runningDisplayId() }.getOrNull()

        if (displayId == null) {
            delay(DISPLAY_STOP_CONFIRM_DELAY_MS)

            if (!displayRunning || isFinishing || isDestroyed) return false

            val confirmed = safely { virtualDisplayUseCase.runningDisplayId() }.getOrNull()

            if (confirmed == null) {
                onDisplayStopped(fromLoop = true)
                return false
            }

            cachedDisplayId = confirmed
        } else {
            cachedDisplayId = displayId
        }

        if (!hasFrame) {
            statusKeyValid = false
            binding.statusText.text = getString(Strings.virtual_display_preview_failed)
        }

        return false
    }

    private suspend fun displayFrame(bitmap: Bitmap, sequence: Long): Boolean {
        // A frame decoded on Dispatchers.Default can arrive after onDestroy already released the
        // decode buffers: handing a recycled bitmap to the ImageView would crash on the next draw.
        if (isFinishing || isDestroyed || bitmap.isRecycled) return false
        if (sequence <= lastDisplayedSequence) return false
        lastDisplayedSequence = sequence

        frameWidth = bitmap.width
        frameHeight = bitmap.height
        hasFrame = true

        binding.placeholderBox.isVisible = false
        binding.previewImage.isVisible = true
        binding.previewImage.setImageBitmap(bitmap)
        recycleStaleBitmaps()

        val now = SystemClock.elapsedRealtime()

        if (firstFrameAt == 0L) firstFrameAt = now

        // Geometry/display-id probing needs two privileged calls; running them synchronously on
        // the main thread blocked the preview stream and caused FIFO back-pressure frame drops.
        // Refresh them in a background job and display only the local cache here.
        //
        // Probed once per display session and then only while a value is still unknown: the old
        // check re-probed every 750 ms for the whole session (two privileged processes each
        // time, ~160 binder round trips per minute) although both values only change on
        // start/stop, which reset `lastGeometryRefreshAt`.
        if (lastGeometryRefreshAt == 0L ||
            cachedDisplayId == null ||
            displayWidth <= 0 ||
            displayHeight <= 0
        ) {
            lastGeometryRefreshAt = now
            scheduleGeometryRefresh()
        }

        val displayId = cachedDisplayId

        if (fpsWindowStart == 0L) fpsWindowStart = now
        fpsFrames++

        if (now - fpsWindowStart >= FPS_WINDOW_MS) {
            currentFps = (fpsFrames * 1000L / (now - fpsWindowStart)).toInt()
            fpsFrames = 0
            fpsWindowStart = now
        }

        val shownWidth = displayWidth.takeIf { it > 0 } ?: bitmap.width
        val shownHeight = displayHeight.takeIf { it > 0 } ?: bitmap.height
        val logRecording = logRecorder.state.value == VirtualDisplayLogRecordingState.RECORDING
        // displayId is null while the display is still being probed: -1 is the sentinel
        val shownDisplayId = displayId ?: -1

        if (!statusKeyValid ||
            lastStatusDisplayId != shownDisplayId ||
            lastStatusWidth != shownWidth ||
            lastStatusHeight != shownHeight ||
            lastStatusFps != currentFps ||
            lastStatusRecording != logRecording
        ) {
            statusKeyValid = true
            lastStatusDisplayId = shownDisplayId
            lastStatusWidth = shownWidth
            lastStatusHeight = shownHeight
            lastStatusFps = currentFps
            lastStatusRecording = logRecording

            val fpsSuffix = if (currentFps > 0) " · $currentFps fps" else ""
            val recSuffix = if (logRecording) " · ● REC" else ""

            binding.statusText.text = (if (displayId != null) {
                getString(
                    Strings.virtual_display_preview_live_display,
                    shownWidth,
                    shownHeight,
                    displayId,
                )
            } else {
                getString(Strings.virtual_display_preview_live, shownWidth, shownHeight)
            }) + fpsSuffix + recSuffix
        }

        return true
    }

    /**
     * Refreshes the cached display id and geometry from one `state()` snapshot on IO, at most
     * once per [GEOMETRY_REFRESH_MS] and never overlapping. The frame path reads only these
     * local cached values, so a slow privileged query cannot stall the preview stream.
     */
    private fun scheduleGeometryRefresh() {
        if (geometryJob?.isActive == true) return

        val generation = sessionGeneration
        geometryJob = lifecycleScope.launch {
            val snapshot = withContext(Dispatchers.IO) {
                safely { virtualDisplayUseCase.state() }.getOrNull()
            }

            if (!isSessionCurrent(generation)) return@launch

            cachedDisplayId = snapshot?.displayId
            snapshot?.geometry?.let { parseVirtualDisplayGeometry(it) }?.let { (width, height) ->
                displayWidth = width
                displayHeight = height
            }
            updateResolutionText()
            statusKeyValid = false
        }
    }

    /** Recycles buffers replaced by a later decode; only called on the main thread. */
    private fun recycleStaleBitmaps() {
        val stale = synchronized(decodeLock) {
            if (staleDecodeBitmaps.isEmpty()) return
            val copy = ArrayList(staleDecodeBitmaps)
            staleDecodeBitmaps.clear()
            copy
        }
        val shown = (binding.previewImage.drawable as? BitmapDrawable)?.bitmap

        stale.forEach { bitmap ->
            if (bitmap !== shown && !bitmap.isRecycled) bitmap.recycle()
        }
    }

    private fun updateResolutionText() {
        binding.resolutionText.text = if (displayWidth > 0 && displayHeight > 0) {
            getString(Strings.virtual_display_resolution, displayWidth, displayHeight)
        } else {
            ""
        }
    }

    private fun decodePreview(bytes: ByteArray): Bitmap? = synchronized(decodeLock) {
        // An in-flight decode may finish after onDestroy: recycling plus a late store would
        // either resurrect a buffer (leak) or write into a recycled bitmap (crash)
        if (destroyed) return@synchronized null

        runCatching {
            // The three Options instances are fields reused across frames: every field the
            // decodes read is reset explicitly, so a previous frame's inBitmap/sample cannot leak
            boundsOptions.inJustDecodeBounds = true
            boundsOptions.inSampleSize = 1
            boundsOptions.inBitmap = null
            boundsOptions.inMutable = false
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, boundsOptions)
            val bounds = boundsOptions

            var sample = 1
            while (bounds.outWidth / (sample * 2) >= MAX_PREVIEW_WIDTH) sample *= 2

            val targetWidth = (bounds.outWidth / sample).coerceAtLeast(1)
            val targetHeight = (bounds.outHeight / sample).coerceAtLeast(1)

            val slot = decodeBufferIndex
            val buffer = decodeBuffers[slot]

            decodeOptions.inJustDecodeBounds = false
            decodeOptions.inSampleSize = sample
            decodeOptions.inBitmap = null
            decodeOptions.inMutable = false

            if (buffer != null &&
                !buffer.isRecycled &&
                buffer.width == targetWidth &&
                buffer.height == targetHeight &&
                buffer.config == Bitmap.Config.ARGB_8888
            ) {
                decodeOptions.inMutable = true
                decodeOptions.inBitmap = buffer
            }

            val decoded = runCatching {
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOptions)
            }.getOrNull() ?: run {
                decodeFallbackOptions.inJustDecodeBounds = false
                decodeFallbackOptions.inSampleSize = sample
                decodeFallbackOptions.inBitmap = null
                decodeFallbackOptions.inMutable = false

                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeFallbackOptions)
            }

            if (decoded != null && decoded.config == Bitmap.Config.ARGB_8888) {
                val replaced = decodeBuffers[slot]
                decodeBuffers[slot] = decoded
                decodeBufferIndex = 1 - slot

                // A geometry change (or a decode that could not reuse inBitmap) returns a new
                // bitmap: queue the slot's old one for recycling. It must NOT be recycled (or
                // the ImageView's drawable read) here - decodePreview runs on Dispatchers.Default
                // and that raced setImageBitmap() on the main thread, occasionally recycling the
                // bitmap that had just been displayed.
                if (replaced != null && replaced !== decoded) staleDecodeBitmaps.add(replaced)
            }

            decoded
        }.getOrNull()
    }

    // ---------------------------------------------------------------------------------------
    // Display lifecycle
    // ---------------------------------------------------------------------------------------

    private fun startDisplay() {
        // A stop in progress owns the lifecycle lock; starting now would race its teardown.
        if (starting || displayState == DISPLAY_STOPPING) return

        val myStartGen = ++startGeneration
        starting = true
        binding.placeholderButton.isEnabled = false
        binding.statusText.text = getString(Strings.virtual_display_starting)

        val generation = sessionGeneration
        startJob?.cancel()
        startJob = lifecycleScope.launch {
            try {
                val filter = safely { virtualDisplayUseCase.currentFilter() }
                    .getOrDefault(VirtualDisplayFilter.NONE)

                if (!isSessionCurrent(generation)) return@launch

                when (val result = safely { virtualDisplayUseCase.start(filter) }.getOrNull()) {
                    is VirtualDisplayUseCase.Result.Ready -> {
                        // The result already carries the display id start() verified and cached;
                        // asking runningDisplayId() again right away was one more privileged probe
                        // (up to two processes) for an answer that was just handed over
                        if (!isSessionCurrent(generation)) return@launch

                        onDisplayStarted(result.displayId)
                    }

                    is VirtualDisplayUseCase.Result.Failed -> {
                        if (!isSessionCurrent(generation)) return@launch
                        restoreNotRunningStatus()
                        toast(getString(Strings.virtual_display_failed, result.message))
                    }

                    is VirtualDisplayUseCase.Result.ShizukuUnavailable -> {
                        if (!isSessionCurrent(generation)) return@launch
                        restoreNotRunningStatus()
                        toast(getString(Strings.virtual_display_shizuku_unavailable))
                    }

                    null -> {
                        if (!isSessionCurrent(generation)) return@launch
                        restoreNotRunningStatus()
                        toast(getString(Strings.virtual_display_failed, "unknown"))
                    }
                }
            } finally {
                // Only the latest start job may reset the button: an older job cancelled by a
                // stop or a newer start runs its finally after NonCancellable cleanup, and must
                // not clear the newer job's "starting" state.
                if (myStartGen == startGeneration) {
                    starting = false
                    binding.placeholderButton.isEnabled = true
                    if (startJob?.isActive != true) startJob = null
                }
            }
        }
    }

    /** A failed start must not leave the status line on "Starting..." forever. */
    private fun restoreNotRunningStatus() {
        if (!displayRunning) {
            binding.statusText.text = getString(Strings.virtual_display_not_running)
        }
    }

    private fun onDisplayStarted(displayId: Int) {
        sessionGeneration++
        geometryJob?.cancel()
        displayState = DISPLAY_RUNNING
        cachedDisplayId = displayId
        streamUnsupported = false
        // A (re)started display is a new host process: it may be the adaptive jar, so do not
        // keep the backoff a previous, non-streaming host earned
        streamRetryDelayMs = STREAM_RETRY_MS
        streamRestartDelayMs = STREAM_RESTART_DELAY_MS
        displayWidth = 0
        displayHeight = 0
        // A new display session has no frame yet: a stale frame size from the previous session
        // mapped taps/clicks against the wrong geometry until the first decode arrived
        frameWidth = 0
        frameHeight = 0
        firstFrameAt = 0L
        lastDecodedFrame = null
        resetZoom()
        binding.placeholderButton.isEnabled = true
        hasFrame = false
        lastGeometryRefreshAt = 0L
        statusKeyValid = false
        binding.statusText.text = getString(Strings.virtual_display_preview_loading)
        showPlaceholder(
            text = getString(Strings.virtual_display_preview_placeholder),
            buttonText = getString(Strings.virtual_display_preview_refresh),
        )

        // Starting/restarting takes seconds (jar deploy + host boot): the page can go to the
        // background meanwhile, and there will be no further onStop to cancel a loop started
        // here. onStart -> syncDisplayState resumes capture when the page comes back.
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) startCaptureLoop()
    }

    private fun onDisplayStopped(fromLoop: Boolean = false) {
        sessionGeneration++
        // Cancel before dropping the handles: otherwise an in-flight start/sync keeps running
        // with no reference to cancel it, and can bring the display back after this stop.
        startJob?.cancel()
        syncJob?.cancel()
        syncJob = null
        startJob = null
        stopJob = null
        geometryJob?.cancel()
        displayState = DISPLAY_STOPPED
        // A restart that was invalidated by a generation change returned before resetting
        // `starting`; leaving it true made every later Start tap a no-op
        starting = false
        restartJob = null
        streamActive = false
        streamConnecting = false
        streamUnsupported = false
        streamRetryDelayMs = STREAM_RETRY_MS
        streamRestartDelayMs = STREAM_RESTART_DELAY_MS
        binding.placeholderButton.isEnabled = true

        if (!fromLoop) {
            // Cancelled only; the reference stays so a later startCaptureLoop() can join its
            // stream cleanup before opening the next stream
            captureJob?.cancel()
        }

        hasFrame = false
        firstFrameAt = 0L
        cachedDisplayId = null
        lastDecodedFrame = null
        displayWidth = 0
        displayHeight = 0
        frameWidth = 0
        frameHeight = 0
        lastGeometryRefreshAt = 0L
        statusKeyValid = false
        resetZoom()

        binding.previewImage.setImageDrawable(null)
        binding.statusText.text = getString(Strings.virtual_display_not_running)
        binding.resolutionText.text = ""
        showPlaceholder(
            text = getString(Strings.virtual_display_not_running),
            buttonText = getString(Strings.virtual_display_preview_start),
        )
    }

    private fun showPlaceholder(text: String, buttonText: String) {
        binding.placeholderText.text = text
        binding.placeholderButton.text = buttonText
        binding.placeholderBox.isVisible = true
        binding.previewImage.isVisible = false
    }

    private fun stopDisplay() {
        binding.statusText.text = getString(Strings.virtual_display_stopping)

        // Enter a non-RUNNING state before any suspension so a tap on the placeholder,
        // Refresh or a key action while the stop is in flight cannot call startCaptureLoop()
        // and re-open the stream that is being torn down.
        displayState = DISPLAY_STOPPING
        binding.placeholderButton.isEnabled = false

        // Bump the generation and cancel in-flight sync/start jobs FIRST: a probe or start that
        // was already suspended must not call onDisplayStarted() and restart the capture stream
        // after this stop.
        sessionGeneration++
        syncJob?.cancel()
        startJob?.cancel()
        startGeneration++
        geometryJob?.cancel()
        starting = false

        // An in-progress step recording belongs to this display session (restartDisplay does
        // the same): leaving it open kept the recorder in RECORDING after the display was gone,
        // so taps on the next session were appended to the orphaned recording.
        runCatching { recorder.cancel() }

        captureJob?.cancel()
        streamActive = false
        streamConnecting = false

        val generation = sessionGeneration
        stopJob?.cancel()
        stopJob = lifecycleScope.launch {
            try {
                // stop() reports how it ended: a stop that could not take the lifecycle lock in time
                // used to return silently, so the page said "stopped" for a display a start was still
                // creating
                val result = safely { virtualDisplayUseCase.stop() }.getOrNull()

                if (!isSessionCurrent(generation)) return@launch

                val stillRunning = withContext(Dispatchers.IO) {
                    safely { virtualDisplayUseCase.runningDisplayId() }.getOrNull()
                }

                if (!isSessionCurrent(generation)) return@launch

                // Only report "not running" when the stop succeeded (or handed off) AND the
                // host is actually gone. A TimedOut stop or an unconfirmed teardown must keep
                // the running state so the user can retry stopping instead of being lied to.
                val confirmedStopped = result != VirtualDisplayUseCase.StopResult.TimedOut &&
                    stillRunning == null

                if (confirmedStopped) {
                    onDisplayStopped()
                    toast(
                        getString(
                            when (result) {
                                VirtualDisplayUseCase.StopResult.HandedOff ->
                                    Strings.virtual_display_stop_handed_off

                                else -> Strings.virtual_display_stopped
                            },
                        ),
                    )
                } else {
                    displayState = DISPLAY_RUNNING
                    statusKeyValid = false
                    binding.statusText.text = getString(Strings.virtual_display_stop_timed_out)
                    toast(getString(Strings.virtual_display_stop_timed_out))
                    if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) startCaptureLoop()
                }
            } finally {
                if (generation == sessionGeneration) {
                    stopJob = null
                    if (!starting) binding.placeholderButton.isEnabled = true
                }
            }
        }
    }

    private fun restartDisplay() {
        // Already restarting/stopping: two restarts in a row ran stop+deploy+start twice each,
        // 20-30 s of privileged work for one visible button
        if (displayState == DISPLAY_STOPPING) return

        binding.statusText.text = getString(Strings.virtual_display_restarting)

        // Same state as stopDisplay: while restart is suspended in stop()+start() a refresh or
        // placeholder tap used to call startCaptureLoop(), notice no running display and call
        // onDisplayStopped(), whose sessionGeneration++ invalidated the restart result - the
        // page stayed on "not running" although the new display had just come up
        displayState = DISPLAY_STOPPING
        starting = true
        sessionGeneration++
        syncJob?.cancel()
        startJob?.cancel()
        startGeneration++
        geometryJob?.cancel()
        binding.placeholderButton.isEnabled = false
        runCatching { recorder.cancel() }

        captureJob?.cancel()
        streamActive = false
        streamConnecting = false

        val generation = sessionGeneration
        val myStartGeneration = startGeneration
        restartJob?.cancel()
        restartJob = lifecycleScope.launch {
            try {
                when (val result = safely { virtualDisplayUseCase.restart() }.getOrNull()) {
                    is VirtualDisplayUseCase.Result.Ready -> {
                        // A newer capture/stop owns the state once the generation moved on
                        if (!isSessionCurrent(generation)) return@launch
                        starting = false
                        onDisplayStarted(result.displayId)
                    }

                    is VirtualDisplayUseCase.Result.Failed -> {
                        if (!isSessionCurrent(generation)) return@launch
                        starting = false
                        onDisplayStopped()
                        toast(getString(Strings.virtual_display_failed, result.message))
                    }

                    is VirtualDisplayUseCase.Result.ShizukuUnavailable -> {
                        if (!isSessionCurrent(generation)) return@launch
                        starting = false
                        onDisplayStopped()
                        toast(getString(Strings.virtual_display_shizuku_unavailable))
                    }

                    null -> {
                        if (!isSessionCurrent(generation)) return@launch
                        starting = false
                        onDisplayStopped()
                        toast(getString(Strings.virtual_display_failed, "unknown"))
                    }
                }
            } finally {
                // Same rule as startDisplay(): only the latest restart resets the flag; an
                // invalidated/cancelled restart must not leave `starting` true - that made the
                // Start button dead until a rotation
                if (myStartGeneration == startGeneration) {
                    starting = false
                    restartJob = null
                    if (displayState != DISPLAY_STOPPING &&
                        lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
                    ) {
                        binding.placeholderButton.isEnabled = true
                    }
                }
            }
        }
    }

    // ---------------------------------------------------------------------------------------
    // Quick actions: keys, apps, fullscreen, text
    // ---------------------------------------------------------------------------------------

    private fun setupActions() {
        binding.buttonBackKey.setOnClickListener { sendKey("BACK") }
        binding.buttonHomeKey.setOnClickListener { sendKey("HOME") }
        binding.buttonRecentsKey.setOnClickListener { sendKey("APP_SWITCH") }

        binding.buttonApps.setOnClickListener {
            if (fullscreen) toggleFullscreen()

            binding.appSearch.requestFocus()
        }

        binding.buttonFullscreen.setOnClickListener { toggleFullscreen() }

        binding.textSend.setOnClickListener { sendTextInput() }

        binding.textInput.imeOptions = EditorInfo.IME_ACTION_SEND
        binding.textInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_DONE) {
                sendTextInput()
                true
            } else {
                false
            }
        }
    }

    private fun sendTextInput() {
        val text = binding.textInput.text.toString()

        if (text.isNotEmpty()) {
            runScript(listOf(VirtualDisplayAction.Text(text)))
            binding.textInput.setText("")
        }
    }

    private fun toggleFullscreen() {
        fullscreen = !fullscreen
        binding.bottomPanel.isVisible = !fullscreen
    }

    private fun sendKey(key: String) {
        if (displayState == DISPLAY_STOPPING) return

        lifecycleScope.launch {
            val ok = safely {
                virtualDisplayUseCase.perform(listOf(VirtualDisplayAction.Key(key)))
            }.getOrDefault(false)

            if (ok) {
                refreshNow(force = false)
            } else {
                toast(getString(Strings.virtual_display_actions_failed, 1))
            }
        }
    }

    private fun runScript(steps: List<VirtualDisplayAction>) {
        if (steps.isEmpty()) {
            toast(getString(Strings.virtual_display_actions_failed, 0))
            return
        }

        lifecycleScope.launch {
            val ok = safely { virtualDisplayUseCase.perform(steps) }.getOrDefault(false)

            toast(
                getString(
                    if (ok) Strings.virtual_display_actions_done
                    else Strings.virtual_display_actions_failed,
                    steps.size,
                ),
            )

            if (ok) refreshNow(force = false)
        }
    }

    // ---------------------------------------------------------------------------------------
    // App list
    // ---------------------------------------------------------------------------------------

    private fun setupApps() {
        appsAdapter = AppsAdapter()
        binding.appList.layoutManager = LinearLayoutManager(this)
        // Rows rebind when an asynchronously loaded icon arrives; item animations would
        // cross-fade a single row and flash the list while scrolling
        binding.appList.itemAnimator = null
        binding.appList.adapter = appsAdapter

        binding.appSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit

            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit

            override fun afterTextChanged(s: Editable?) = filterApps()
        })
    }

    /** When the app list was last loaded from the privileged terminal. */
    private var appsLoadedAt = 0L

    private fun loadApps() {
        // onStart runs on every return to the page (unlock, app switch, MCP focus change) and
        // each run walks the package manager over a Shizuku shell and re-filters a few hundred
        // rows. An unchanged list is not re-rendered, and a fresh one is reused for a minute.
        if (allApps.isNotEmpty() && SystemClock.elapsedRealtime() - appsLoadedAt < APPS_TTL_MS) return

        lifecycleScope.launch {
            val apps = withContext(Dispatchers.IO) {
                safely { virtualDisplayUseCase.launchableApps() }.getOrDefault(emptyList())
            }

            if (isFinishing || isDestroyed) return@launch

            if (apps == allApps) return@launch

            allApps = apps
            appsLoadedAt = SystemClock.elapsedRealtime()
            filterApps()
        }
    }

    private fun filterApps() {
        val query = binding.appSearch.text?.toString()?.trim().orEmpty()

        shownApps.clear()

        if (query.isEmpty()) {
            shownApps.addAll(allApps)
        } else {
            // contains(ignoreCase = true) avoids allocating a lowercase copy of every label on
            // every keystroke while filtering a few hundred apps
            allApps.forEach { app ->
                if (app.label.contains(query, ignoreCase = true) ||
                    app.packageName.contains(query, ignoreCase = true)
                ) {
                    shownApps.add(app)
                }
            }
        }

        updateAppsHint(query.isNotEmpty())
        if (::appsAdapter.isInitialized) appsAdapter.notifyDataSetChanged()
    }

    private fun updateAppsHint(filtered: Boolean) {
        binding.appsHint.text = getString(
            when {
                allApps.isEmpty() -> Strings.virtual_display_apps_empty
                filtered && shownApps.isEmpty() -> Strings.virtual_display_apps_no_match
                else -> Strings.virtual_display_apps_list_hint
            },
        )
    }

    private fun launchApp(app: VirtualDisplayApp) {
        lifecycleScope.launch {
            val ok = safely {
                virtualDisplayUseCase.perform(listOf(VirtualDisplayAction.Start(app.component)))
            }.getOrDefault(false)

            toast(
                getString(
                    if (ok) Strings.virtual_display_app_launched
                    else Strings.virtual_display_app_launch_failed,
                    app.label,
                ),
            )

            if (ok) refreshNow(force = false)
        }
    }

    private inner class AppsAdapter : RecyclerView.Adapter<AppsAdapter.Holder>() {

        inner class Holder(val itemBinding: ItemVirtualDisplayAppBinding) :
            RecyclerView.ViewHolder(itemBinding.root)

        override fun getItemCount(): Int = shownApps.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val inflater = android.view.LayoutInflater.from(parent.context)
            return Holder(ItemVirtualDisplayAppBinding.inflate(inflater, parent, false))
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val app = shownApps[position]

            holder.itemBinding.appLabel.text = app.label
            holder.itemBinding.appPackage.text = app.packageName

            val packageName = app.packageName
            val cached = appIcons[packageName]

            if (cached != null || appIcons.containsKey(packageName)) {
                holder.itemBinding.appIcon.setImageDrawable(cached)
            } else {
                // Loading icons synchronously here called PackageManager on the main thread for
                // every row that scrolled in (hundreds of ms of jank on a cold list)
                holder.itemBinding.appIcon.setImageDrawable(null)
                requestAppIcon(packageName)
            }

            holder.itemBinding.root.setOnClickListener { launchApp(app) }
        }
    }

    /** Resolves one package icon off the main thread, then refreshes its row if still shown. */
    private fun requestAppIcon(packageName: String) {
        if (!iconRequests.add(packageName)) return

        lifecycleScope.launch {
            val icon = withContext(Dispatchers.IO) {
                runCatching { packageManager.getApplicationIcon(packageName) }.getOrNull()
            }

            appIcons[packageName] = icon
            iconRequests.remove(packageName)

            if (isFinishing || isDestroyed || !::appsAdapter.isInitialized) return@launch

            val position = shownApps.indexOfFirst { it.packageName == packageName }

            if (position >= 0) appsAdapter.notifyItemChanged(position)
        }
    }

    // ---------------------------------------------------------------------------------------
    // Overflow actions: log window, step recording, replay, log recording, script, component
    // ---------------------------------------------------------------------------------------

    private fun toggleLogWindow() {
        lifecycleScope.launch {
            // Real state, not the process-local flag: after a restart the flag says "hidden"
            // while the window is still on the display, and toggling then launched a second one
            val hide = safely { virtualDisplayUseCase.logWindowOnDisplay() }.getOrDefault(false)

            val ok = if (hide) {
                safely { virtualDisplayUseCase.closeLogWindow() }.getOrDefault(false)
            } else {
                val filter = safely { virtualDisplayUseCase.currentFilter() }
                    .getOrDefault(VirtualDisplayFilter.NONE)
                safely { virtualDisplayUseCase.launchLogWindow(filter) }.getOrDefault(false)
            }

            toast(
                getString(
                    when {
                        !ok -> Strings.virtual_display_log_window_failed
                        hide -> Strings.virtual_display_log_window_hidden
                        else -> Strings.virtual_display_log_window_shown
                    },
                ),
            )

            updateMenuLabels()
        }
    }

    private fun toggleStepRecording() {
        lifecycleScope.launch {
            val message = withContext(Dispatchers.IO) {
                if (recorder.isRecording()) {
                    val recording = runCatching { recorder.stop() }.getOrNull()

                    if (recording != null) {
                        getString(Strings.virtual_display_record_saved, recording.actions.size)
                    } else if (recorder.lastWriteFailed) {
                        getString(Strings.virtual_display_record_write_failed)
                    } else {
                        getString(Strings.virtual_display_record_empty)
                    }
                } else {
                    when (recorder.start(null)) {
                        VirtualDisplayRecordStart.STARTED ->
                            getString(Strings.virtual_display_record_started)

                        // Recording is already active elsewhere (MCP / another screen): say so
                        // instead of claiming a recording this page did not start
                        VirtualDisplayRecordStart.ALREADY_RECORDING ->
                            getString(Strings.virtual_display_record_busy)

                        // A replay holds capture suspended, so every step of this recording would
                        // have been dropped while the toast said "recording started". Saying it
                        // cannot be started now is the only honest answer.
                        VirtualDisplayRecordStart.PLAYBACK_RUNNING ->
                            getString(Strings.virtual_display_record_playback_busy)
                    }
                }
            }

            toast(message)
            updateMenuLabels()
        }
    }

    private fun showReplayPicker() {
        lifecycleScope.launch {
            // Recordings live in a JSON file: read it off the main thread
            val recordings = withContext(Dispatchers.IO) {
                runCatching { recorder.list() }.getOrDefault(emptyList())
            }

            if (isFinishing || isDestroyed) return@launch

            if (recordings.isEmpty()) {
                toast(getString(Strings.virtual_display_record_none))
                return@launch
            }

            val labels = recordings.map { "${it.name} · ${it.actions.size}" }.toTypedArray()

            showDialog(
                MaterialAlertDialogBuilder(this@VirtualDisplayPreviewActivity)
                    .setTitle(Strings.virtual_display_record_replay)
                    .setItems(labels) { _, which -> playRecording(recordings[which]) }
                    .setNegativeButton(android.R.string.cancel, null),
            )
        }
    }

    private fun playRecording(recording: VirtualDisplayRecording) {
        lifecycleScope.launch {
            val played = safely {
                withContext(Dispatchers.IO) { playRecordingUseCase(recording.id) }
            }.getOrDefault(false)

            toast(
                getString(
                    if (played) Strings.virtual_display_record_played
                    else Strings.virtual_display_record_replay_failed,
                    recording.actions.size,
                ),
            )

            if (played) refreshNow(force = false)
        }
    }

    private fun toggleLogRecording() {
        lifecycleScope.launch {
            if (logRecorder.state.value == VirtualDisplayLogRecordingState.RECORDING) {
                val recording = safely { logRecorder.stop() }.getOrNull()
                // A session that died because its file could not be written returns null as well:
                // reporting "no active log recording" there hid a storage error behind a message
                // that sounds like the user simply had nothing to record
                val writeError = logRecorder.lastWriteError

                toast(
                    when {
                        // A failed final flush wins over a partial recording object
                        writeError != null ->
                            getString(Strings.virtual_display_log_record_write_failed) +
                                (recording?.let { " (${it.lines} lines saved)" }.orEmpty())

                        recording != null ->
                            getString(Strings.virtual_display_log_record_saved, recording.title)

                        else -> getString(Strings.virtual_display_log_record_empty)
                    },
                )
            } else {
                val filter = safely { virtualDisplayUseCase.currentFilter() }
                    .getOrDefault(VirtualDisplayFilter.NONE)
                val ok = safely { logRecorder.start(filter) }.getOrDefault(false)

                toast(
                    getString(
                        if (ok) Strings.virtual_display_log_record_started
                        else Strings.virtual_display_log_record_error,
                    ),
                )
            }

            updateMenuLabels()
        }
    }

    private fun showScriptDialog() {
        val input = EditText(this).apply {
            hint = getString(Strings.virtual_display_actions_hint)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            isSingleLine = false
            maxLines = 6
            setText("tap 540 1200\nkey BACK")
        }

        val padding = (20 * resources.displayMetrics.density).toInt()
        val container = FrameLayout(this).apply {
            setPadding(padding, padding / 2, padding, 0)
            addView(input)
        }

        showDialog(
            MaterialAlertDialogBuilder(this)
                .setTitle(Strings.virtual_display_script)
                .setView(container)
                .setPositiveButton(Strings.virtual_display_actions_run) { _, _ ->
                    runScript(VirtualDisplayScript.parse(input.text.toString()))
                }
                .setNeutralButton(Strings.virtual_display_record_save) { _, _ ->
                    val steps = VirtualDisplayScript.parse(input.text.toString())
    
                    lifecycleScope.launch {
                        val saved = if (steps.isEmpty()) {
                            null
                        } else {
                            withContext(Dispatchers.IO) {
                                runCatching { recorder.save(null, steps) }.getOrNull()
                            }
                        }
    
                        toast(
                            if (saved != null) {
                                getString(Strings.virtual_display_record_saved, saved.actions.size)
                            } else {
                                getString(Strings.virtual_display_record_empty)
                            },
                        )
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
        )
    }

    private fun showComponentDialog() {
        val input = EditText(this).apply {
            hint = getString(Strings.virtual_display_launch_hint)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            isSingleLine = true
        }

        val padding = (20 * resources.displayMetrics.density).toInt()
        val container = FrameLayout(this).apply {
            setPadding(padding, padding / 2, padding, 0)
            addView(input)
        }

        showDialog(
            MaterialAlertDialogBuilder(this)
                .setTitle(Strings.virtual_display_open_component)
                .setView(container)
                .setPositiveButton(Strings.virtual_display_launch_run) { _, _ ->
                    val component = input.text.toString().trim()
    
                    if (component.isNotEmpty()) {
                        runScript(listOf(VirtualDisplayAction.Start(component)))
                    } else {
                        toast(getString(Strings.virtual_display_launch_hint))
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
        )
    }

    // ---------------------------------------------------------------------------------------
    // Preview size
    // ---------------------------------------------------------------------------------------

    /**
     * The activity's preferences, resolved once.
     *
     * `getSharedPreferences` goes through the ContextImpl cache on every call; the size dialogs
     * and `restorePreviewSize` (called from `onCreate` and on every rotation) asked for it again
     * and again. The instance is a process-wide singleton inside the framework, so caching it for
     * the activity's lifetime cannot go stale.
     */
    private fun prefs(): android.content.SharedPreferences =
        cachedPrefs ?: getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).also { cachedPrefs = it }

    private fun restorePreviewSize() {
        val p = prefs()
        applyPreviewSize(p.getString(PREF_VIEW_MODE, MODE_ADAPTIVE) ?: MODE_ADAPTIVE, p.getInt(PREF_VIEW_HEIGHT_DP, 0))
    }

    private fun savePreviewSize(mode: String, dp: Int) {
        prefs().edit()
            .putString(PREF_VIEW_MODE, mode)
            .putInt(PREF_VIEW_HEIGHT_DP, dp)
            .apply()
    }

    private fun applyPreviewSize(mode: String, dp: Int) {
        val previewLp = binding.previewContainer.layoutParams as LinearLayout.LayoutParams
        val panelLp = binding.bottomPanel.layoutParams as LinearLayout.LayoutParams

        when (mode) {
            MODE_SMALL -> {
                previewLp.height = 0
                previewLp.weight = 0.65f
                panelLp.height = 0
                panelLp.weight = 1f
            }

            MODE_LARGE -> {
                previewLp.height = 0
                previewLp.weight = 1.8f
                panelLp.height = 0
                panelLp.weight = 1f
            }

            MODE_CUSTOM -> {
                // Never taller than what leaves room for the input panel: 4000 dp used to
                // squeeze the bottom panel (input + app list) to zero height
                val maxPx = (resources.displayMetrics.heightPixels * MAX_CUSTOM_HEIGHT_FRACTION).toInt()
                val px = (dp * resources.displayMetrics.density).toInt().coerceAtMost(maxPx)

                if (dp > 0 && px > 0) {
                    previewLp.height = px
                    previewLp.weight = 0f
                    panelLp.height = 0
                    panelLp.weight = 1f
                } else {
                    previewLp.height = 0
                    previewLp.weight = 1f
                    panelLp.height = 0
                    panelLp.weight = 1f
                }
            }

            else -> {
                previewLp.height = 0
                previewLp.weight = 1f
                panelLp.height = 0
                panelLp.weight = 1f
            }
        }

        binding.previewContainer.layoutParams = previewLp
        binding.bottomPanel.layoutParams = panelLp
    }

    private fun showViewSizeDialog() {
        val options = arrayOf(
            getString(Strings.virtual_display_view_smaller),
            getString(Strings.virtual_display_view_reset),
            getString(Strings.virtual_display_view_larger),
            getString(Strings.virtual_display_view_custom),
        )

        showDialog(
            MaterialAlertDialogBuilder(this)
                .setTitle(Strings.virtual_display_view_size)
                .setItems(options) { _, which ->
                    when (which) {
                        0 -> {
                            applyPreviewSize(MODE_SMALL, 0)
                            savePreviewSize(MODE_SMALL, 0)
                        }
    
                        1 -> {
                            applyPreviewSize(MODE_ADAPTIVE, 0)
                            savePreviewSize(MODE_ADAPTIVE, 0)
                        }
    
                        2 -> {
                            applyPreviewSize(MODE_LARGE, 0)
                            savePreviewSize(MODE_LARGE, 0)
                        }
    
                        else -> promptCustomHeight()
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
        )
    }

    private fun promptCustomHeight() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = getString(Strings.virtual_display_view_custom_hint)
        }

        val padding = (20 * resources.displayMetrics.density).toInt()
        val container = FrameLayout(this).apply {
            setPadding(padding, padding / 2, padding, 0)
            addView(input)
        }

        showDialog(
            MaterialAlertDialogBuilder(this)
                .setTitle(Strings.virtual_display_view_size)
                .setView(container)
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    val dp = input.text.toString().trim().toIntOrNull()
    
                    if (dp == null || dp <= 0) {
                        applyPreviewSize(MODE_ADAPTIVE, 0)
                        savePreviewSize(MODE_ADAPTIVE, 0)
                        toast(getString(Strings.virtual_display_view_auto_message))
                    } else {
                        val maxDp = (
                            resources.displayMetrics.heightPixels / resources.displayMetrics.density *
                                MAX_CUSTOM_HEIGHT_FRACTION
                            ).toInt().coerceAtLeast(MIN_VIEW_HEIGHT_DP)
                        val clamped = dp.coerceIn(MIN_VIEW_HEIGHT_DP, minOf(MAX_VIEW_HEIGHT_DP, maxDp))
                        applyPreviewSize(MODE_CUSTOM, clamped)
                        savePreviewSize(MODE_CUSTOM, clamped)
                        toast(getString(Strings.virtual_display_view_height, clamped))
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
        )
    }

    private companion object {
        const val LIVE_INTERVAL_MS = 200L

        /** How long a loaded app list is reused before the next onStart reloads it. */
        const val APPS_TTL_MS = 60_000L

        /** Grace before a failed display probe is taken as "the display stopped". */
        const val DISPLAY_STOP_CONFIRM_DELAY_MS = 250L
        const val CAPTURE_FAIL_RETRY_MS = 1_500L
        const val STREAM_RESTART_DELAY_MS = 800L

        /** A stream that stayed alive this long counts as healthy and resets the restart delay. */
        const val STREAM_HEALTHY_MS = 10_000L

        /** Ceiling of the restart delay after a stream keeps dying right after its first frame. */
        const val STREAM_MAX_RESTART_DELAY_MS = 3_000L

        /** How often the capture loop checks that streamed frames are still being displayed. */
        const val STREAM_STALL_CHECK_MS = 1_000L

        /** Frames arriving but none displayed for this long means the stream is wedged. */
        const val STREAM_STALL_TIMEOUT_MS = 5_000L

        /** How long a new capture loop waits for the previous one to clean up its stream. */
        const val STREAM_CLEANUP_JOIN_TIMEOUT_MS = 3_000L

        /** Consecutive undecodable frames that fail the stream so the loop reconnects. */
        const val MAX_DECODE_FAILURES = 3

        /** Press duration from which a stationary touch is injected as a long press. */
        const val LONG_PRESS_MS = 450L

        /** How long polling runs before the live stream is attempted again. */
        const val STREAM_RETRY_MS = 15_000L

        /**
         * Ceiling of the stream retry backoff: a host that never streams is retried every 5
         * minutes instead of every 15 s, and without ever costing the session its live preview
         * for good.
         */
        const val STREAM_MAX_RETRY_MS = 300_000L

        // displayState values: "not probed yet" is neither running nor stopped
        const val DISPLAY_UNKNOWN = 0
        const val DISPLAY_RUNNING = 1
        const val DISPLAY_STOPPED = 2
        const val DISPLAY_STOPPING = 3

        /**
         * A click recorded later than this after the last touch did not come from that touch
         * (accessibility performClick, keyboard/trackball click): lastTouch is stale then.
         */
        const val MAX_CLICK_AFTER_TOUCH_MS = 300L

        const val STREAM_WIDTH = 720
        const val MAX_PREVIEW_WIDTH = 1080
        const val GEOMETRY_REFRESH_MS = 750L

        /** How long taps wait for the geometry probe before falling back to the frame size. */
        const val GEOMETRY_FALLBACK_GRACE_MS = 1_500L
        const val FPS_WINDOW_MS = 1_000L

        const val PREFS_NAME = "vdisplay_preview"
        const val KEY_FULLSCREEN = "fullscreen"
        const val KEY_QUERY = "app_query"
        const val PREF_VIEW_MODE = "view_mode"
        const val PREF_VIEW_HEIGHT_DP = "view_height_dp"
        const val MODE_ADAPTIVE = "adaptive"
        const val MODE_SMALL = "small"
        const val MODE_LARGE = "large"
        const val MODE_CUSTOM = "custom"
        const val MIN_VIEW_HEIGHT_DP = 80
        const val MAX_VIEW_HEIGHT_DP = 4000

        /** Custom preview height may use at most this share of the screen height. */
        const val MAX_CUSTOM_HEIGHT_FRACTION = 0.8f

        /** Pinch zoom limits of the preview (1 = fitCenter, 4x = a quarter of the frame visible). */
        const val MIN_ZOOM = 1f
        const val MAX_ZOOM = 4f
    }
}
