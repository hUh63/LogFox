package com.f0x1d.logfox.feature.logging.presentation.list.ui

import android.app.Dialog
import android.graphics.BitmapFactory
import android.os.Bundle
import android.util.TypedValue
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.lifecycleScope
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

    private lateinit var imageView: ImageView
    private lateinit var statusView: TextView

    private var captureJob: Job? = null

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

        root.addView(statusView)
        root.addView(imageView)

        return MaterialAlertDialogBuilder(context)
            .setTitle(Strings.virtual_display)
            .setView(root)
            .setNegativeButton(Strings.virtual_display_stop) { _, _ ->
                lifecycleScope.launch {
                    runCatching { virtualDisplayUseCase.stop() }

                    if (isAdded) {
                        Toast.makeText(requireContext(), Strings.virtual_display_stopped, Toast.LENGTH_SHORT)
                            .show()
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
                    imageView.setImageBitmap(bitmap)
                    statusView.text = getString(Strings.virtual_display_preview_live, bitmap.width, bitmap.height)
                } else {
                    statusView.text = getString(Strings.virtual_display_preview_failed)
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

    private companion object {
        const val CAPTURE_INTERVAL_MS = 1_000L
    }
}
