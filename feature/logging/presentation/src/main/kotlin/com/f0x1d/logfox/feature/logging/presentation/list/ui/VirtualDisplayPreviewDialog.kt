package com.f0x1d.logfox.feature.logging.presentation.list.ui

import android.app.Dialog
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.view.GestureDetector
import android.view.MotionEvent
import android.os.Bundle
import android.os.SystemClock
import android.util.TypedValue
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.widget.NestedScrollView
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.lifecycleScope
import com.f0x1d.logfox.feature.logging.api.domain.PlayVirtualDisplayRecordingUseCase
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayAction
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayRecorder
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayScript
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayUseCase
import com.f0x1d.logfox.feature.strings.Strings
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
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

    private lateinit var imageView: ImageView
    private lateinit var statusView: TextView

    private var captureJob: Job? = null

    /** Size of the last captured frame, i.e. the display's own pixel size. */
    private var frameWidth = 0
    private var frameHeight = 0

    private var lastTouch: Pair<Float, Float> = -1f to -1f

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
                    statusView.text = getString(Strings.virtual_display_preview_failed)
                }
            }
        }

        imageView.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> lastTouch = event.x to event.y
                MotionEvent.ACTION_UP -> lastTouch = event.x to event.y
            }

            gestureDetector?.onTouchEvent(event)

            // false: the click listener above still receives the gesture
            false
        }

        root.addView(statusView)
        root.addView(imageView)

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
                statusView.text = getString(Strings.virtual_display_actions_failed, 0)

                return
            }

            lifecycleScope.launch {
                val ok = runCatching { virtualDisplayUseCase.perform(steps) }.getOrDefault(false)

                if (isAdded) {
                    statusView.text = getString(
                        if (ok) Strings.virtual_display_actions_done else Strings.virtual_display_actions_failed,
                        steps.size,
                    )
                }
            }
        }

        val runActions = Button(context).apply {
            text = context.getString(Strings.virtual_display_actions_run)
            setOnClickListener {
                runScript(VirtualDisplayScript.parse(actionsInput.text.toString()))
            }
        }

        val launchButton = Button(context).apply {
            text = context.getString(Strings.virtual_display_launch_run)
            setOnClickListener {
                val component = launchInput.text.toString().trim()

                if (component.isNotEmpty()) {
                    runScript(listOf(VirtualDisplayAction.Start(component)))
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
                        statusView.text = getString(Strings.virtual_display_record_empty)
                    } else {
                        statusView.text = getString(
                            Strings.virtual_display_record_saved,
                            recording.actions.size,
                        )
                    }
                } else {
                    recorder.start()

                    statusView.text = getString(Strings.virtual_display_record_started)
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
                    statusView.text = getString(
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
                        statusView.text = getString(Strings.virtual_display_record_none)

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

        val recordingRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        recordingRow.addView(recordButton, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        recordingRow.addView(replayButton, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        root.addView(recordingRow)
        root.addView(actionsInput)
        root.addView(runActions)
        root.addView(launchInput)
        root.addView(launchButton)

        // The dialog holds a frame, a status line, recording controls, a script editor, a
        // launch field and the buttons: on a short screen (or with a large font) that does not
        // fit, and a clipped dialog has no way to reach the rest of the controls
        val scroll = NestedScrollView(context).apply {
            addView(
                root,
                ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
            )
        }

        return MaterialAlertDialogBuilder(context)
            .setTitle(Strings.virtual_display)
            .setView(scroll)
            .setNegativeButton(Strings.virtual_display_stop) { _, _ ->
                // Stopping the display also ends a recording in progress: its steps belong to
                // a display that no longer exists
                runCatching { recorder.cancel() }

                lifecycleScope.launch {
                    runCatching { virtualDisplayUseCase.stop() }

                    if (isAdded) {
                        Toast.makeText(requireContext(), Strings.virtual_display_stopped, Toast.LENGTH_SHORT)
                            .show()
                    }
                }
            }
            // A host that died leaves the dialog open with nothing to preview: restarting
            // from here beats closing it and hunting the menu entry again
            .setNeutralButton(Strings.virtual_display_restart) { _, _ ->
                lifecycleScope.launch {
                    runCatching { virtualDisplayUseCase.stop() }

                    when (val result = runCatching { virtualDisplayUseCase.start() }.getOrNull()) {
                        is VirtualDisplayUseCase.Result.Ready -> if (isAdded) {
                            statusView.text = getString(Strings.virtual_display_started, result.displayId)
                        }

                        else -> if (isAdded) {
                            statusView.text = getString(Strings.virtual_display_not_running)
                        }
                    }
                }
            }
            .setPositiveButton(Strings.close) { _, _ -> dismissAllowingStateLoss() }
            .create()
    }

    override fun onStart() {
        super.onStart()

        captureJob?.cancel()
        captureJob = lifecycleScope.launch {
            while (isActive) {
                val frame = runCatching { virtualDisplayUseCase.capturePreview() }.getOrNull()
                val bitmap = frame?.let { bytes ->
                    runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) }.getOrNull()
                }

                if (bitmap != null) {
                    frameWidth = bitmap.width
                    frameHeight = bitmap.height
                    imageView.setImageBitmap(bitmap)
                    statusView.text = getString(Strings.virtual_display_preview_live, bitmap.width, bitmap.height)
                } else {
                    // Say which half failed: "capture failed" while the display is gone reads
                    // like a capture bug, and the fix is to start the display again. The last
                    // line of the host log is appended so a failure can be reported without
                    // pulling logs first (throttled: the tail is a privileged call).
                    val running = runCatching { virtualDisplayUseCase.runningDisplayId() }.getOrNull() != null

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
                    }

                    val base = getString(
                        if (running) Strings.virtual_display_preview_failed
                        else Strings.virtual_display_not_running,
                    )

                    statusView.text = if (lastHostLog.isEmpty()) base else "$base · $lastHostLog"
                }

                delay(CAPTURE_INTERVAL_MS)
            }
        }
    }

    override fun onStop() {
        captureJob?.cancel()
        captureJob = null

        super.onStop()
    }

    override fun onDestroyView() {
        // Drop the last frame: a 720x1280 bitmap is a few MB and the dialog is gone
        imageView.setImageDrawable(null)

        super.onDestroyView()
    }

    /** View coordinates to display pixels; (-1, -1) when the frame is not drawn yet. */
    private fun toDisplayPoint(viewX: Float, viewY: Float): IntArray {
        val width = frameWidth
        val height = frameHeight

        if (width <= 0 || height <= 0) return intArrayOf(-1, -1)

        val point = floatArrayOf(viewX, viewY)
        val inverse = Matrix()

        if (!imageView.imageMatrix.invert(inverse)) return intArrayOf(-1, -1)

        inverse.mapPoints(point)

        return intArrayOf(
            point[0].toInt().coerceIn(0, width - 1),
            point[1].toInt().coerceIn(0, height - 1),
        )
    }

    private companion object {
        const val CAPTURE_INTERVAL_MS = 1_000L

        /** The host log is a privileged call: one tail every few seconds while failing is plenty. */
        const val HOST_LOG_INTERVAL_MS = 3_000L
    }
}
