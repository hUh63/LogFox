package com.f0x1d.logfox.feature.logging.presentation.list.ui

import android.app.Dialog
import android.content.res.Configuration
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.text.Editable
import android.text.TextWatcher
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.os.Bundle
import android.os.SystemClock
import android.util.TypedValue
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.core.widget.NestedScrollView
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.f0x1d.logfox.feature.logging.api.domain.PlayVirtualDisplayRecordingUseCase
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayAction
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayFilter
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayLogRecorder
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayLogRecordingState
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayRecorder
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayScript
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayUseCase
import com.f0x1d.logfox.feature.logging.api.domain.parseVirtualDisplayGeometry
import com.f0x1d.logfox.feature.strings.Strings
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import javax.inject.Inject

/**
 * Shows what is on the virtual display.
 *
 * A virtual display is invisible by construction, so the only way to use one from the phone is
 * to capture it: one frame per second, cheap enough to leave open while checking that the log
 * window is really following the current filter.
 */
@AndroidEntryPoint
class VirtualDisplayPreviewDialog : DialogFragment() {

    @Inject
    lateinit var virtualDisplayUseCase: VirtualDisplayUseCase

    @Inject
    lateinit var recorder: VirtualDisplayRecorder

    @Inject
    lateinit var playRecordingUseCase: PlayVirtualDisplayRecordingUseCase

    @Inject
    lateinit var logRecorder: VirtualDisplayLogRecorder

    private lateinit var imageView: ImageView
    private lateinit var statusView: TextView

    /**
     * Feedback for buttons (run steps, replay, record, stop, restart). Kept apart from
     * [statusView]: the capture loop overwrites the status line every second, which used to
     * wipe the result of a tap or a script before the user could read it - "Run steps" looked
     * like it did nothing even when it worked.
     */
    private lateinit var messageView: TextView

    private var captureJob: Job? = null

    /** True while the host FIFO stream is actively delivering frames (polling fallback is off). */
    @Volatile
    private var streamActive = false

    /** Signature of the last status line: rebuilding identical text at 30+ fps allocated per frame. */
    private var lastStatusSignature = ""

    /** Last text put on the status line: setText with the same text still re-lays out. */
    private var lastStatusText: String? = null

    /** Size of the last captured frame (the host JPEG is downscaled, e.g. 720 px wide). */
    private var frameWidth = 0
    private var frameHeight = 0

    /** Two reusable decode targets (ping-pong) so a live stream allocates no bitmap per frame. */
    private val decodeBuffers = arrayOfNulls<android.graphics.Bitmap>(2)
    private var decodeBufferIndex = 0

    /** Live frame rate over a one-second window, shown in the status line. */
    private var fpsWindowStart = 0L
    private var fpsFrames = 0
    private var currentFps = 0

    /**
     * Display id / geometry are privileged lookups; at stream frame rates they do not need to
     * run on every frame - once per window is plenty for a status line and tap mapping.
     */
    private var cachedDisplayId: Int? = null
    private var lastGeometryRefreshAt = 0L

    /**
     * The running display's own pixel size (`WxH@DPI` state geometry). The frame is a downscaled
     * thumbnail, so tapping has to scale frame pixels up to these before `input -d` runs -
     * without this a tap landed at roughly half the intended coordinates.
     */
    private var displayWidth = 0
    private var displayHeight = 0

    private lateinit var logWindowButton: Button

    private lateinit var logRecordButton: Button

    /** Last label applied to [logWindowButton]: setText re-lays out even for identical text. */
    private var lastLogWindowLabel: CharSequence? = null

    /** Last window visibility reflected by [logWindowButton], so a frame does not rebuild its text. */
    private var lastLogWindowVisible = true

    /**
     * User's absolute preview height in dp; 0 means the screen-adaptive default. A custom size
     * is an absolute height (not a ratio), persisted across dialog opens.
     */
    private var customHeightDp = 0

    private var lastTouch: Pair<Float, Float> = -1f to -1f

    /** Slow drag: like onFling, a drag across the frame becomes a swipe on the display. */
    private var dragStart: Pair<Float, Float> = -1f to -1f
    private var dragStartAt = 0L
    private var dragHandledByFling = false

    private var gestureDetector: GestureDetector? = null

    /** Last host-log line, refreshed at most every few seconds while capturing fails. */
    private var lastHostLogAt = 0L
    private var lastHostLog: String = ""

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val context = requireContext()
        val padding = (16 * resources.displayMetrics.density).toInt()

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding / 2, padding, 0)
        }

        statusView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            text = context.getString(Strings.virtual_display_preview_loading)
        }

        imageView = ImageView(context).apply {
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER

            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }

        // The preview is sized from the phone screen itself (portrait / landscape), not from a
        // fixed 45 % cap: it fills the dialog width and as much height as the screen allows;
        // a custom size chosen with the view buttons is restored on top of the adaptive base
        restoreCustomHeight()
        applyAdaptivePreviewHeight()

        gestureDetector = GestureDetector(
            context,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onFling(
                    first: MotionEvent?,
                    second: MotionEvent,
                    velocityX: Float,
                    velocityY: Float,
                ): Boolean {
                    if (first == null) return false

                    dragHandledByFling = true

                    val from = toDisplayPoint(first.x, first.y)
                    val to = toDisplayPoint(second.x, second.y)

                    if (from[0] < 0 || to[0] < 0) return false

                    lifecycleScope.launch {
                        runCatching {
                            virtualDisplayUseCase.swipe(from[0], from[1], to[0], to[1])
                        }.getOrDefault(false)
                    }

                    return true
                }
            },
        )

        // A tap on the frame is a tap on the display: the inverse image matrix turns the touch
        // point into frame pixels, which are display pixels, and the host injects it
        imageView.setOnClickListener { _ ->
            val x = lastTouch.first
            val y = lastTouch.second
            val width = frameWidth
            val height = frameHeight

            if (width <= 0 || height <= 0 || x < 0 || y < 0) return@setOnClickListener

            val point = toDisplayPoint(x, y)

            if (point[0] < 0 || point[1] < 0) return@setOnClickListener

            val displayX = point[0]
            val displayY = point[1]

            lifecycleScope.launch {
                val ok = runCatching { virtualDisplayUseCase.tap(displayX, displayY) }.getOrDefault(false)

                if (!ok && isAdded) {
                    setStatusText(getString(Strings.virtual_display_preview_failed))
                } else if (isAdded) {
                    refreshPreviewNow()
                }
            }
        }

        imageView.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastTouch = event.x to event.y
                    dragStart = event.x to event.y
                    dragStartAt = SystemClock.elapsedRealtime()
                    dragHandledByFling = false
                }
            }

            // The detector first: a fling is recognised inside ACTION_UP processing, and its
            // flag decides whether the slow-drag path below must stay out of the way
            gestureDetector?.onTouchEvent(event)

            when (event.actionMasked) {
                MotionEvent.ACTION_UP -> {
                    lastTouch = event.x to event.y

                    val start = dragStart
                    dragStart = -1f to -1f

                    // A slow drag used to do nothing at all (neither a click nor a fling):
                    // scrolling a list inside an app on the display needs exactly this path
                    if (!dragHandledByFling && start.first >= 0f) {
                        val dx = event.x - start.first
                        val dy = event.y - start.second
                        val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

                        if (abs(dx) > touchSlop || abs(dy) > touchSlop) {
                            val from = toDisplayPoint(start.first, start.second)
                            val to = toDisplayPoint(event.x, event.y)

                            if (from[0] >= 0 && to[0] >= 0) {
                                val duration = (SystemClock.elapsedRealtime() - dragStartAt)
                                    .coerceIn(50L, 2_000L)
                                    .toInt()

                                lifecycleScope.launch {
                                    runCatching {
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
                        }
                    }
                }

                MotionEvent.ACTION_CANCEL -> {
                    dragStart = -1f to -1f
                }
            }

            // false: the click listener above still receives the gesture
            false
        }

        messageView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        }

        root.addView(statusView)
        root.addView(imageView)
        root.addView(messageView)

        // Driving the display without it ever being on screen: a script of steps runs in one
        // privileged call, and any activity can be put on the display. Both are the same code
        // path the MCP tool uses, so what a user types here and what an agent sends behave
        // identically.
        val actionsInput = EditText(context).apply {
            hint = context.getString(Strings.virtual_display_actions_hint)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            isSingleLine = false
            maxLines = 4
            setText("tap 540 1200\nkey BACK")
        }

        val launchInput = EditText(context).apply {
            hint = context.getString(Strings.virtual_display_launch_hint)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            isSingleLine = true
        }

        fun runScript(steps: List<VirtualDisplayAction>) {
            if (steps.isEmpty()) {
                messageView.text = getString(Strings.virtual_display_actions_failed, 0)

                return
            }

            lifecycleScope.launch {
                val ok = runCatching { virtualDisplayUseCase.perform(steps) }.getOrDefault(false)

                if (isAdded) {
                    messageView.text = getString(
                        if (ok) Strings.virtual_display_actions_done else Strings.virtual_display_actions_failed,
                        steps.size,
                    )

                    if (ok) refreshPreviewNow()
                }
            }
        }

        val runActions = Button(context).apply {
            text = context.getString(Strings.virtual_display_actions_run)
            setOnClickListener {
                runScript(VirtualDisplayScript.parse(actionsInput.text.toString()))
            }
        }

        // The script editor is a way to author a sequence by hand; saving it stores the same
        // kind of recording a finger recording produces, so it can be replayed from the list
        // and by MCP later without retyping
        val saveScriptButton = Button(context).apply {
            text = context.getString(Strings.virtual_display_record_save)
            setOnClickListener {
                val steps = VirtualDisplayScript.parse(actionsInput.text.toString())
                val saved = if (steps.isEmpty()) null else recorder.save(null, steps)

                messageView.text = if (saved == null) {
                    getString(Strings.virtual_display_record_empty)
                } else {
                    getString(Strings.virtual_display_record_saved, saved.actions.size)
                }
            }
        }

        val launchButton = Button(context).apply {
            text = context.getString(Strings.virtual_display_launch_run)
            setOnClickListener {
                val component = launchInput.text.toString().trim()

                if (component.isNotEmpty()) {
                    runScript(listOf(VirtualDisplayAction.Start(component)))
                } else {
                    messageView.text = context.getString(Strings.virtual_display_launch_hint)
                }
            }
        }

        // Recording turns "I did it once with my fingers" into something repeatable: the taps
        // above are captured as they happen and replayed later, or handed to an agent
        val recordButton = Button(context).apply {
            text = context.getString(
                if (recorder.isRecording()) Strings.virtual_display_record_stop
                else Strings.virtual_display_record_start,
            )

            setOnClickListener {
                if (recorder.isRecording()) {
                    val recording = recorder.stop()

                    if (recording == null) {
                        messageView.text = getString(Strings.virtual_display_record_empty)
                    } else {
                        messageView.text = getString(
                            Strings.virtual_display_record_saved,
                            recording.actions.size,
                        )
                    }
                } else {
                    recorder.start()

                    messageView.text = getString(Strings.virtual_display_record_started)
                }

                // The label says what the next tap does
                text = context.getString(
                    if (recorder.isRecording()) Strings.virtual_display_record_stop
                    else Strings.virtual_display_record_start,
                )
            }
        }

        fun playRecording(id: String, steps: Int) {
            lifecycleScope.launch {
                val played = runCatching { playRecordingUseCase(id) }.getOrDefault(false)

                if (isAdded) {
                    messageView.text = getString(
                        if (played) Strings.virtual_display_record_played
                        else Strings.virtual_display_record_replay_failed,
                        steps,
                    )
                }
            }
        }

        val replayButton = Button(context).apply {
            text = context.getString(Strings.virtual_display_record_replay)

            setOnClickListener {
                val recordings = recorder.list()

                when {
                    recordings.isEmpty() ->
                        messageView.text = getString(Strings.virtual_display_record_none)

                    recordings.size == 1 -> playRecording(recordings[0].id, recordings[0].actions.size)

                    else -> {
                        // More than one stored sequence: choose instead of always replaying the
                        // newest, which made earlier recordings unreachable from the phone
                        val labels = recordings
                            .map { recording -> "${recording.name} · ${recording.actions.size}" }
                            .toTypedArray()

                        MaterialAlertDialogBuilder(context)
                            .setTitle(Strings.virtual_display_record_replay)
                            .setItems(labels) { _, which ->
                                val recording = recordings[which]

                                playRecording(recording.id, recording.actions.size)
                            }
                            .show()
                    }
                }
            }
        }

        // Virtual display's own log recording: start/stop writing the lines that pass the
        // display filter (levels + query + enabled user filters) to its own recording file,
        // independent of the app's global recording session
        logRecordButton = Button(context).apply {
            text = logRecordButtonText()

            setOnClickListener {
                lifecycleScope.launch {
                    val active = isLogRecordingActive()
                    var failed = false
                    var savedTitle: String? = null

                    if (active) {
                        val result = runCatching { logRecorder.stop() }
                        failed = result.isFailure
                        savedTitle = result.getOrNull()?.title
                    } else {
                        val filter = runCatching { virtualDisplayUseCase.currentFilter() }
                            .getOrDefault(VirtualDisplayFilter.NONE)
                        failed = !runCatching { logRecorder.start(filter) }.getOrDefault(false)
                    }

                    if (isAdded) {
                        messageView.text = when {
                            failed -> getString(Strings.virtual_display_log_record_error)
                            !active -> getString(Strings.virtual_display_log_record_started)
                            savedTitle != null -> getString(Strings.virtual_display_log_record_saved, savedTitle)
                            else -> getString(Strings.virtual_display_log_record_empty)
                        }

                        refreshLogRecordLabel()
                    }
                }
            }
        }

        val recordingRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        recordingRow.addView(recordButton, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        recordingRow.addView(replayButton, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        recordingRow.addView(logRecordButton, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        // View size: adaptive by default; + / - and the custom entry set an absolute height in
        // dp (not a ratio), persisted across dialog opens
        val viewRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }

        fun currentHeightDp(): Int = if (customHeightDp > 0) {
            customHeightDp
        } else {
            (imageView.maxHeight / resources.displayMetrics.density).toInt()
        }

        fun showHeightMessage() {
            messageView.text = if (customHeightDp > 0) {
                getString(Strings.virtual_display_view_height, customHeightDp)
            } else {
                getString(Strings.virtual_display_view_auto_message)
            }
        }

        val smallerButton = Button(context).apply {
            text = context.getString(Strings.virtual_display_view_smaller)
            setOnClickListener {
                setCustomHeightDp(currentHeightDp() - VIEW_HEIGHT_STEP_DP)
                showHeightMessage()
            }
        }

        val resetViewButton = Button(context).apply {
            text = context.getString(Strings.virtual_display_view_reset)
            setOnClickListener {
                setCustomHeightDp(0)
                showHeightMessage()
            }
        }

        val largerButton = Button(context).apply {
            text = context.getString(Strings.virtual_display_view_larger)
            setOnClickListener {
                setCustomHeightDp(currentHeightDp() + VIEW_HEIGHT_STEP_DP)
                showHeightMessage()
            }
        }

        val customViewButton = Button(context).apply {
            text = context.getString(Strings.virtual_display_view_custom)
            setOnClickListener {
                val input = EditText(context).apply {
                    inputType = android.text.InputType.TYPE_CLASS_NUMBER
                    hint = context.getString(Strings.virtual_display_view_custom_hint)
                    setText(currentHeightDp().toString())
                    selectAll()
                }

                MaterialAlertDialogBuilder(context)
                    .setTitle(Strings.virtual_display_view_custom)
                    .setMessage(Strings.virtual_display_view_custom_hint)
                    .setView(input)
                    .setPositiveButton(android.R.string.ok) { _, _ ->
                        val dp = input.text.toString().trim().toIntOrNull()

                        setCustomHeightDp(if (dp == null || dp <= 0) 0 else dp)
                        showHeightMessage()
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
        }

        viewRow.addView(smallerButton, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        viewRow.addView(resetViewButton, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        viewRow.addView(largerButton, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        viewRow.addView(customViewButton, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        root.addView(viewRow)
        root.addView(recordingRow)
        root.addView(actionsInput)
        root.addView(runActions)
        root.addView(saveScriptButton)
        root.addView(launchInput)
        root.addView(launchButton)

        // Apps running on the display stay on the display: launching one here and tapping the
        // live frame drives it entirely through the hidden display, so the phone keeps showing
        // whatever was open on it while the app runs (and is operated) in the background
        val appsRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }

        val openAppButton = Button(context).apply {
            text = context.getString(Strings.virtual_display_apps_open)
            setOnClickListener { showAppPicker() }
        }

        val backButton = Button(context).apply {
            text = context.getString(Strings.virtual_display_key_back)
            setOnClickListener {
                lifecycleScope.launch {
                    runCatching {
                        virtualDisplayUseCase.perform(listOf(VirtualDisplayAction.Key("BACK")))
                    }
                }
            }
        }

        appsRow.addView(openAppButton, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        appsRow.addView(backButton, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(appsRow)

        // Type into whatever has focus on the display (search fields, chat boxes, ...)
        val typeRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }

        val typeInput = EditText(context).apply {
            hint = context.getString(Strings.virtual_display_type_hint)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            isSingleLine = true
        }

        val typeButton = Button(context).apply {
            text = context.getString(Strings.virtual_display_type_send)
            setOnClickListener {
                val text = typeInput.text.toString()

                if (text.isNotEmpty()) {
                    runScript(listOf(VirtualDisplayAction.Text(text)))
                    typeInput.setText("")
                }
            }
        }

        typeRow.addView(typeInput, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        typeRow.addView(typeButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(typeRow)

        // Management actions live inside the scroll view instead of the dialog's button row.
        // Three buttons (Close / Stop / Restart) next to each other in that row were clipped on
        // a phone screen - their text did not fit, and the dialog has no way to scroll a button
        // bar. Full-width buttons in the content are always readable.
        root.addView(
            Button(context).apply {
                text = context.getString(Strings.virtual_display_restart)
                setOnClickListener {
                    messageView.text = context.getString(Strings.virtual_display_restarting)

                    lifecycleScope.launch {
                        runCatching { recorder.cancel() }

                        // restart() stops the display itself: calling stop() here first ran the
                        // whole stop sequence twice and made a restart take seconds longer
                        when (val result = runCatching { virtualDisplayUseCase.restart() }.getOrNull()) {
                            is VirtualDisplayUseCase.Result.Ready -> if (isAdded) {
                                // The live status line now names the display; a leftover
                                // "running on display N" next to "not running" is what confused
                                // the state after a restart
                                messageView.text = ""
                            }

                            is VirtualDisplayUseCase.Result.Failed -> if (isAdded) {
                                messageView.text = getString(Strings.virtual_display_failed, result.message)
                            }

                            else -> if (isAdded) {
                                messageView.text = getString(Strings.virtual_display_not_running)
                            }
                        }

                        if (isAdded) refreshPreviewNow()
                    }
                }
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )

        root.addView(
            Button(context).apply {
                text = context.getString(Strings.virtual_display_stop)
                setOnClickListener {
                    // Stopping the display also ends a recording in progress: its steps
                    // belong to a display that no longer exists
                    runCatching { recorder.cancel() }

                    messageView.text = context.getString(Strings.virtual_display_stopping)

                    lifecycleScope.launch {
                        runCatching { virtualDisplayUseCase.stop() }

                        if (isAdded) {
                            messageView.text = getString(Strings.virtual_display_stopped)
                            // Show the stopped state now instead of one capture interval later
                            refreshPreviewNow()
                        }
                    }
                }
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )

        // The display and the log window are independent: the window can be hidden and the
        // display stays up for scripts, launched apps and the preview, then brought back with
        // the filter it had. Toggling never restarts the display.
        logWindowButton = Button(context).apply {
            text = logWindowButtonText()
            lastLogWindowLabel = text
            lastLogWindowVisible = virtualDisplayUseCase.isLogWindowVisible()

            setOnClickListener {
                val hide = virtualDisplayUseCase.isLogWindowVisible()

                lifecycleScope.launch {
                    val ok = runCatching {
                        if (hide) virtualDisplayUseCase.closeLogWindow()
                        else virtualDisplayUseCase.launchLogWindow()
                    }.getOrDefault(false)

                    if (isAdded) {
                        messageView.text = getString(
                            when {
                                !ok -> Strings.virtual_display_log_window_failed
                                hide -> Strings.virtual_display_log_window_hidden
                                else -> Strings.virtual_display_log_window_shown
                            },
                        )
                        val label = logWindowButtonText()
                        lastLogWindowLabel = label
                        lastLogWindowVisible = virtualDisplayUseCase.isLogWindowVisible()
                        text = label

                        if (ok) refreshPreviewNow()
                    }
                }
            }
        }

        root.addView(
            logWindowButton,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )

        root.addView(
            Button(context).apply {
                text = context.getString(Strings.close)
                setOnClickListener { dismissAllowingStateLoss() }
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )

        // The dialog holds a frame, a status line, recording controls, a script editor, a
        // launch field and the buttons: on a short screen (or with a large font) that does not
        // fit, and a clipped dialog has no way to reach the rest of the controls
        val scroll = NestedScrollView(context).apply {
            addView(
                root,
                ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
            )
        }

        // Keep the log-record button in sync when the display's recording is started/stopped
        // elsewhere (MCP, or finalized because the display stopped). Registered once with the
        // view: onStart runs on every foreground return, and launching here again stacked one
        // more collector per resume.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                logRecorder.state.collect { refreshLogRecordLabel() }
            }
        }

        return MaterialAlertDialogBuilder(context)
            .setTitle(Strings.virtual_display)
            .setView(scroll)
            .create()
    }

    override fun onStart() {
        super.onStart()

        startCaptureLoop()
    }

    /**
     * Live loop. First tries the host stream (`previewStream`): one persistent shell reader on
     * the FIFO the host pushes JPEG frames into, so the frame rate follows the host's encoder
     * (tens of fps) instead of a shell round trip per frame. When the host does not stream
     * (legacy jar) or the stream ends, falls back to the per-frame request loop, which paces
     * itself against the measured capture cost.
     */
    private fun startCaptureLoop() {
        captureJob?.cancel()

        captureJob = lifecycleScope.launch {
            var allowStream = true

            while (isActive) {
                if (allowStream) {
                    var streamedFrames = 0
                    streamActive = false

                    runCatching {
                        virtualDisplayUseCase.previewStream(STREAM_WIDTH).collect { frame ->
                            streamedFrames++
                            streamActive = true
                            onStreamFrame(frame)
                        }
                    }

                    streamActive = false

                    if (!isActive) break

                    if (streamedFrames > 0) {
                        // The stream stopped after working (display restarted / host reloaded):
                        // reconnect shortly instead of dropping to slow polling
                        delay(STREAM_RESTART_DELAY_MS)
                        continue
                    }

                    // Nothing streamed: not supported by this host or nothing is running
                    allowStream = false
                }

                while (isActive) {
                    val startedAt = SystemClock.elapsedRealtime()
                    val shown = captureOnce()
                    val elapsed = SystemClock.elapsedRealtime() - startedAt

                    if (shown) {
                        delay((LIVE_INTERVAL_MS - elapsed).coerceAtLeast(0L))
                    } else {
                        delay(CAPTURE_FAIL_RETRY_MS)
                    }
                }
            }
        }
    }

    /** One pushed stream frame: decode off the main thread and show it. */
    private suspend fun onStreamFrame(frame: ByteArray) {
        if (view == null) return

        val bitmap = withContext(Dispatchers.Default) { decodePreview(frame) } ?: return

        displayFrame(bitmap)
    }

    /** Puts a decoded frame on screen and refreshes geometry + live status. */
    private suspend fun displayFrame(bitmap: android.graphics.Bitmap) {
        frameWidth = bitmap.width
        frameHeight = bitmap.height
        imageView.setImageBitmap(bitmap)

        val now = SystemClock.elapsedRealtime()

        if (lastGeometryRefreshAt == 0L || now - lastGeometryRefreshAt >= GEOMETRY_REFRESH_MS) {
            lastGeometryRefreshAt = now
            cachedDisplayId = runCatching { virtualDisplayUseCase.runningDisplayId() }.getOrNull()

            parseVirtualDisplayGeometry(
                runCatching { virtualDisplayUseCase.runningDisplaySize() }.getOrNull(),
            )?.let { (width, height) ->
                displayWidth = width
                displayHeight = height
            }
        }

        val displayId = cachedDisplayId

        // fps over a one-second window
        if (fpsWindowStart == 0L) fpsWindowStart = now
        fpsFrames++

        if (now - fpsWindowStart >= FPS_WINDOW_MS) {
            currentFps = (fpsFrames * 1000L / (now - fpsWindowStart)).toInt()
            fpsFrames = 0
            fpsWindowStart = now
        }

        // Report the display's own pixels when known: that is the coordinate space of
        // taps/swipes, the frame's downscaled size only describes the thumbnail
        val shownWidth = displayWidth.takeIf { it > 0 } ?: bitmap.width
        val shownHeight = displayHeight.takeIf { it > 0 } ?: bitmap.height
        val logRecording = isLogRecordingActive()
        val signature = "$displayId|$shownWidth|$shownHeight|$currentFps|$logRecording"

        if (signature != lastStatusSignature) {
            lastStatusSignature = signature
            val fpsSuffix = if (currentFps > 0) " · $currentFps fps" else ""
            val recSuffix = if (logRecording) " · ● REC" else ""

            setStatusText(
                (if (displayId != null) {
                    getString(
                        Strings.virtual_display_preview_live_display,
                        shownWidth,
                        shownHeight,
                        displayId,
                    )
                } else {
                    getString(Strings.virtual_display_preview_live, shownWidth, shownHeight)
                }) + fpsSuffix + recSuffix,
            )
        }

        val windowVisible = virtualDisplayUseCase.isLogWindowVisible()

        if (windowVisible != lastLogWindowVisible) {
            lastLogWindowVisible = windowVisible
            val windowLabel = logWindowButtonText()
            lastLogWindowLabel = windowLabel
            logWindowButton.text = windowLabel
        }
    }

    /**
     * Sizes the frame view: full dialog width, and either the screen-adaptive height (58 % of
     * the screen in portrait, 85 % in landscape) or the user's absolute height in dp. Rotation
     * / fold / split screen re-applies it.
     */
    private fun applyAdaptivePreviewHeight() {
        if (!::imageView.isInitialized) return

        val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val fraction = if (landscape) 0.85f else 0.58f
        val density = resources.displayMetrics.density
        val screenHeight = resources.displayMetrics.heightPixels
        val target = if (customHeightDp > 0) {
            customHeightDp * density
        } else {
            screenHeight * fraction
        }

        imageView.maxHeight = target
            .coerceIn(density * MIN_PREVIEW_HEIGHT_DP, screenHeight.toFloat())
            .toInt()
        imageView.requestLayout()
    }

    private fun viewsPrefs() = requireContext()
        .getSharedPreferences(PREFS_NAME, android.content.Context.MODE_PRIVATE)

    private fun restoreCustomHeight() {
        customHeightDp = runCatching { viewsPrefs().getInt(PREF_VIEW_HEIGHT_DP, 0) }
            .getOrDefault(0)
            .coerceAtLeast(0)
    }

    private fun setCustomHeightDp(dp: Int) {
        customHeightDp = if (dp <= 0) 0 else dp.coerceIn(MIN_PREVIEW_HEIGHT_DP.toInt(), MAX_CUSTOM_HEIGHT_DP)

        runCatching {
            viewsPrefs().edit().putInt(PREF_VIEW_HEIGHT_DP, customHeightDp).apply()
        }

        applyAdaptivePreviewHeight()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)

        applyAdaptivePreviewHeight()
    }

    /**
     * Lists installed launchable apps and starts the chosen one on the virtual display.
     *
     * The app starts in its own task on the hidden display (NEW_TASK | MULTIPLE_TASK), so an
     * instance already open on the phone is neither reused nor brought to front - the phone's
     * screen is not touched, and taps on the live frame keep going to the display only.
     */
    private fun showAppPicker() {
        val ctx = context ?: return
        messageView.text = ctx.getString(Strings.virtual_display_apps_loading)

        lifecycleScope.launch {
            val apps = withContext(Dispatchers.IO) {
                runCatching { virtualDisplayUseCase.launchableApps() }.getOrDefault(emptyList())
            }

            if (!isAdded) return@launch

            if (apps.isEmpty()) {
                messageView.text = getString(Strings.virtual_display_apps_empty)
                return@launch
            }

            messageView.text = ""

            val density = resources.displayMetrics.density
            val pm = ctx.packageManager
            val icons = HashMap<String, android.graphics.drawable.Drawable?>()
            var shown = apps

            val appAdapter = object : BaseAdapter() {
                override fun getCount(): Int = shown.size

                override fun getItem(position: Int): Any = shown[position]

                override fun getItemId(position: Int): Long = position.toLong()

                override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
                    val app = shown[position]

                    val row = convertView as? LinearLayout ?: LinearLayout(ctx).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        val hPad = (16 * density).toInt()
                        val vPad = (10 * density).toInt()
                        setPadding(hPad, vPad, hPad, vPad)

                        val icon = ImageView(ctx)
                        val iconSize = (28 * density).toInt()
                        addView(icon, LinearLayout.LayoutParams(iconSize, iconSize))

                        val label = TextView(ctx)
                        label.setPadding((12 * density).toInt(), 0, 0, 0)
                        addView(
                            label,
                            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
                        )
                    }

                    val iconView = row.getChildAt(0) as ImageView
                    val labelView = row.getChildAt(1) as TextView

                    val icon = icons.getOrPut(app.packageName) {
                        runCatching { pm.getApplicationIcon(app.packageName) }.getOrNull()
                    }
                    iconView.setImageDrawable(icon)
                    labelView.text = app.label

                    return row
                }
            }

            val searchInput = EditText(ctx).apply {
                hint = ctx.getString(Strings.virtual_display_apps_search_hint)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                isSingleLine = true
                val hPad = (16 * density).toInt()
                val vPad = (8 * density).toInt()
                setPadding(hPad, vPad, hPad, vPad)
            }

            val listView = ListView(ctx).apply {
                adapter = appAdapter
                dividerHeight = 0
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    (320 * density).toInt(),
                )
            }

            val container = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                addView(
                    searchInput,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
                )
                addView(listView)
            }

            val dialog = MaterialAlertDialogBuilder(ctx)
                .setTitle(Strings.virtual_display_apps_title)
                .setView(container)
                .setNegativeButton(android.R.string.cancel, null)
                .show()

            searchInput.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit

                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit

                override fun afterTextChanged(s: Editable?) {
                    val query = s?.toString()?.trim()?.lowercase().orEmpty()

                    shown = if (query.isEmpty()) {
                        apps
                    } else {
                        apps.filter { app ->
                            app.label.lowercase().contains(query) ||
                                app.packageName.lowercase().contains(query)
                        }
                    }

                    appAdapter.notifyDataSetChanged()
                }
            })

            listView.setOnItemClickListener { _, _, position, _ ->
                val app = shown.getOrNull(position) ?: return@setOnItemClickListener

                dialog.dismiss()

                lifecycleScope.launch {
                    val ok = runCatching {
                        virtualDisplayUseCase.perform(listOf(VirtualDisplayAction.Start(app.component)))
                    }.getOrDefault(false)

                    if (isAdded) {
                        messageView.text = if (ok) {
                            getString(Strings.virtual_display_app_launched, app.label)
                        } else {
                            getString(Strings.virtual_display_app_launch_failed, app.label)
                        }

                        if (ok) refreshPreviewNow()
                    }
                }
            }
        }
    }

    /** Restarts the loop so an action's result shows up right away instead of after a tick. */
    private fun refreshPreviewNow() {
        if (!isAdded || view == null) return

        // A restart/stop may have changed the display id or geometry: re-read on the next frame
        lastGeometryRefreshAt = 0L

        // While the live stream is delivering frames the effect of an action arrives on its
        // own. Restarting the loop would tear down the FIFO reader and the host's writer for
        // every tap, costing a full reattach; only the polling fallback needs an extra frame.
        if (!streamActive) startCaptureLoop()
    }

    /** One capture + status pass. Returns true when a frame was shown. */
    private suspend fun captureOnce(): Boolean {
        if (view == null) return false

        val frame = runCatching { virtualDisplayUseCase.capturePreview() }.getOrNull()

        // JPEG decode is ~10-30 ms per frame: doing it on the main thread every live frame
        // stalled the dialog's own input for that long
        val bitmap = frame?.let { bytes ->
            withContext(Dispatchers.Default) { decodePreview(bytes) }
        }

        if (bitmap != null) {
            displayFrame(bitmap)

            return true
        }

        // Say which half failed: "capture failed" while the display is gone reads like a
        // capture bug, and the fix is to start the display again. The last line of the host
        // log is appended so a failure can be reported without pulling logs first (throttled:
        // the tail is a privileged call).
        lastGeometryRefreshAt = 0L
        val displayId = runCatching { virtualDisplayUseCase.runningDisplayId() }.getOrNull()
        val running = displayId != null
        cachedDisplayId = displayId

        if (running) {
            val now = SystemClock.elapsedRealtime()

            if (now - lastHostLogAt >= HOST_LOG_INTERVAL_MS) {
                lastHostLogAt = now
                lastHostLog = runCatching { virtualDisplayUseCase.hostLogTail() }.getOrNull()
                    ?.lineSequence()
                    ?.lastOrNull { it.isNotBlank() }
                    ?.take(120)
                    .orEmpty()
            }
        } else {
            lastHostLog = ""

            // The last frame must not stay on screen next to "not running": it reads as if
            // the display were still alive
            imageView.setImageDrawable(null)
            frameWidth = 0
            frameHeight = 0
            displayWidth = 0
            displayHeight = 0
        }

        val base = getString(
            if (running) Strings.virtual_display_preview_failed
            else Strings.virtual_display_not_running,
        )

        setStatusText(if (lastHostLog.isEmpty()) base else "$base · $lastHostLog")

        return false
    }

    private fun setStatusText(text: String) {
        if (text == lastStatusText) return

        lastStatusText = text
        statusView.text = text
    }

    /**
     * Decodes a frame, downsampling only when the source is wider than the screen.
     *
     * Two decode targets are reused alternately via inBitmap: at tens of frames a second a
     * fresh 480x1080 bitmap per frame was tens of MB of garbage per second, and alternating
     * keeps the decoder from writing into the bitmap the ImageView is currently drawing.
     */
    private fun decodePreview(bytes: ByteArray): android.graphics.Bitmap? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)

        var sample = 1
        while (bounds.outWidth / (sample * 2) >= MAX_PREVIEW_WIDTH) sample *= 2

        val targetWidth = (bounds.outWidth / sample).coerceAtLeast(1)
        val targetHeight = (bounds.outHeight / sample).coerceAtLeast(1)

        val slot = decodeBufferIndex
        val buffer = decodeBuffers[slot]

        val options = BitmapFactory.Options().apply {
            inSampleSize = sample

            if (buffer != null &&
                !buffer.isRecycled &&
                buffer.width == targetWidth &&
                buffer.height == targetHeight &&
                buffer.config == android.graphics.Bitmap.Config.ARGB_8888
            ) {
                inMutable = true
                inBitmap = buffer
            }
        }

        val decoded = runCatching {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        }.getOrNull() ?: BitmapFactory.decodeByteArray(
            bytes,
            0,
            bytes.size,
            BitmapFactory.Options().apply { inSampleSize = sample },
        )

        if (decoded != null && decoded.config == android.graphics.Bitmap.Config.ARGB_8888) {
            decodeBuffers[slot] = decoded
            decodeBufferIndex = 1 - slot
        }

        decoded
    }.getOrNull()

    override fun onStop() {
        captureJob?.cancel()
        captureJob = null
        streamActive = false

        super.onStop()
    }

    override fun onDismiss(dialog: android.content.DialogInterface) {
        super.onDismiss(dialog)

        // The logs screen refreshes its menu title from this: stopping the display from here
        // used to leave "Virtual display N (tap to preview)" in the toolbar forever
        runCatching { parentFragmentManager.setFragmentResult(RESULT_CHANGED, Bundle()) }
    }

    override fun onDestroyView() {
        // Drop the frames: a 720x1280 bitmap is a few MB and the dialog is gone. The two
        // ping-pong decode buffers were kept forever until the fragment itself was collected.
        imageView.setImageDrawable(null)
        decodeBuffers.fill(null)
        lastStatusSignature = ""

        super.onDestroyView()
    }

    private fun logWindowButtonText(): CharSequence = getString(
        if (virtualDisplayUseCase.isLogWindowVisible()) Strings.virtual_display_hide_log_window
        else Strings.virtual_display_show_log_window,
    )

    private fun isLogRecordingActive(): Boolean =
        logRecorder.state.value == VirtualDisplayLogRecordingState.RECORDING

    private fun logRecordButtonText(): CharSequence = getString(
        if (isLogRecordingActive()) Strings.virtual_display_log_record_stop
        else Strings.virtual_display_log_record_start,
    )

    private fun refreshLogRecordLabel() {
        if (!::logRecordButton.isInitialized) return

        val label = logRecordButtonText()

        if (logRecordButton.text != label) {
            logRecordButton.text = label
            // The status line carries the same ● REC marker: rebuild it on the next frame
            lastStatusSignature = ""
        }
    }

    /**
     * View coordinates to display pixels; (-1, -1) when the frame is not drawn yet.
     *
     * The inverse image matrix lands in frame pixels, which are the thumbnail's pixels when the
     * host downscaled the frame; they are scaled onto the display geometry before injection.
     */
    private fun toDisplayPoint(viewX: Float, viewY: Float): IntArray {
        val width = frameWidth
        val height = frameHeight

        if (width <= 0 || height <= 0) return intArrayOf(-1, -1)

        val point = floatArrayOf(viewX, viewY)
        val inverse = Matrix()

        if (!imageView.imageMatrix.invert(inverse)) return intArrayOf(-1, -1)

        inverse.mapPoints(point)

        val frameX = point[0]
        val frameY = point[1]

        if (frameX < 0f || frameY < 0f || frameX > width || frameY > height) return intArrayOf(-1, -1)

        val targetWidth = displayWidth.takeIf { it > 0 } ?: width
        val targetHeight = displayHeight.takeIf { it > 0 } ?: height

        return intArrayOf(
            (frameX * targetWidth / width).toInt().coerceIn(0, targetWidth - 1),
            (frameY * targetHeight / height).toInt().coerceIn(0, targetHeight - 1),
        )
    }

    companion object {
        const val RESULT_CHANGED = "virtual_display_preview_changed"

        /** Target interval between live frames; the loop self-paces against capture cost. */
        const val LIVE_INTERVAL_MS = 200L
        const val CAPTURE_FAIL_RETRY_MS = 1_500L

        const val PREFS_NAME = "vdisplay_preview"
        const val PREF_VIEW_HEIGHT_DP = "view_height_dp"
        const val VIEW_HEIGHT_STEP_DP = 40
        const val MIN_PREVIEW_HEIGHT_DP = 80f
        const val MAX_CUSTOM_HEIGHT_DP = 4000

        const val FPS_WINDOW_MS = 1_000L
        const val GEOMETRY_REFRESH_MS = 750L

        /** Width asked from the host for streamed frames. */
        const val STREAM_WIDTH = 480
        const val STREAM_RESTART_DELAY_MS = 800L
        const val MAX_PREVIEW_WIDTH = 1080

        /** The host log is a privileged call: one tail every few seconds while failing is plenty. */
        const val HOST_LOG_INTERVAL_MS = 3_000L
    }
}
