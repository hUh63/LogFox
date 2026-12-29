package com.f0x1d.logfox.feature.preferences.presentation.service.ui

import android.content.Context
import android.content.DialogInterface
import android.view.LayoutInflater
import android.widget.Button
import android.widget.RadioButton
import android.widget.RadioGroup
import androidx.core.view.isVisible
import com.f0x1d.logfox.core.context.toast
import com.f0x1d.logfox.feature.logging.api.domain.SetLogcatBufferSizeUseCase
import com.f0x1d.logfox.feature.logging.api.exception.LogcatBufferException
import com.f0x1d.logfox.feature.logging.api.exception.LogcatBufferFailure
import com.f0x1d.logfox.feature.preferences.presentation.R
import com.f0x1d.logfox.feature.preferences.presentation.databinding.DialogLogcatBufferBinding
import com.f0x1d.logfox.feature.strings.Strings
import com.google.android.material.color.MaterialColors
import androidx.appcompat.app.AlertDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.radiobutton.MaterialRadioButton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * In-app logcat ring-buffer editor.
 *
 * Replaces the old single-choice list that only offered 4 sizes and reported a raw shell error
 * when the selected terminal had no rights: here the sizes read from `logcat -g` are shown, the
 * common presets and a free KiB value can be applied, the dialog stays open through the
 * read/apply round trip, and a permission failure is explained instead of shown as
 * «did not stick (main: 256 KiB)».
 */
internal class LogcatBufferDialog(
    private val context: Context,
    private val scope: CoroutineScope,
    private val getSizes: suspend () -> Result<Map<String, Int>>,
    private val setSize: suspend (List<String>, Int) -> Result<Map<String, Int>>,
    private val onOpenWirelessAdb: () -> Unit,
    private val onSizesChanged: (Map<String, Int>) -> Unit,
) {

    private val binding = DialogLogcatBufferBinding.inflate(LayoutInflater.from(context))

    private var dialog: AlertDialog? = null
    private var readJob: Job? = null
    private var applyJob: Job? = null
    private var preselected = false
    private var customSelected = false

    fun dismiss() {
        dialog?.dismiss()
        dialog = null
    }

    fun show() {
        if (dialog?.isShowing == true) return

        buildOptions()

        val created = MaterialAlertDialogBuilder(context)
            .setTitle(Strings.logcat_buffer_size)
            .setView(binding.root)
            .setNeutralButton(Strings.adb_wireless_setup, null)
            .setNegativeButton(Strings.close, null)
            .setPositiveButton(Strings.logcat_buffer_apply, null)
            .create()

        created.setOnShowListener {
            val positive = created.getButton(DialogInterface.BUTTON_POSITIVE)
            val neutral = created.getButton(DialogInterface.BUTTON_NEUTRAL)

            neutral.setOnClickListener { onOpenWirelessAdb() }
            positive.setOnClickListener { apply(positive) }

            binding.dialogLogcatRefresh.setOnClickListener { startRead() }

            // Any edit in the custom box clears its validation error
            binding.dialogLogcatCustomInput.setOnFocusChangeListener { _, _ ->
                binding.dialogLogcatCustomBox.error = null
            }

            startRead()
        }

        created.setOnDismissListener {
            if (dialog === created) dialog = null
        }

        dialog = created
        created.show()
    }

    private fun buildOptions() {
        val group: RadioGroup = binding.dialogLogcatPresets
        group.removeAllViews()

        PRESETS_KIB.forEach { size ->
            val button = MaterialRadioButton(context).apply {
                id = android.view.View.generateViewId()
                text = formatSize(size)
                tag = size
            }
            group.addView(button)
        }

        val custom = MaterialRadioButton(context).apply {
            id = android.view.View.generateViewId()
            text = context.getString(Strings.logcat_buffer_custom)
            tag = CUSTOM_TAG
        }
        group.addView(custom)

        // Default selection: 4 MiB; replaced by the current size as soon as `logcat -g` answers
        (PRESETS_KIB.indexOf(4 * 1024).takeIf { it >= 0 }?.let { group.getChildAt(it) } as? RadioButton)
            ?.isChecked = true
        selectedSizeKiB = 4 * 1024

        group.setOnCheckedChangeListener { _, checkedId -> onPresetChanged(checkedId) }
    }

    private fun onPresetChanged(checkedId: Int) {
        val group = binding.dialogLogcatPresets
        val checked = group.findViewById<RadioButton>(checkedId) ?: return
        val isCustom = checked.tag == CUSTOM_TAG
        customSelected = isCustom
        binding.dialogLogcatCustomBox.isVisible = isCustom
        binding.dialogLogcatCustomBox.error = null
        if (isCustom) {
            binding.dialogLogcatCustomInput.requestFocus()
        } else {
            selectedSizeKiB = checked.tag as? Int
        }
    }

    /**
     * Un-checks the 4 MiB placeholder until a read has answered.
     *
     * Keeping it checked next to a "current size unknown" message let a user who only wanted to
     * look at the sizes press Apply and silently resize the device's ring buffer to 4 MiB.
     */
    private fun clearDefaultSelection() {
        val group = binding.dialogLogcatPresets

        group.setOnCheckedChangeListener(null)
        group.clearCheck()
        group.setOnCheckedChangeListener { _, checkedId -> onPresetChanged(checkedId) }

        selectedSizeKiB = null
        customSelected = false
        binding.dialogLogcatCustomBox.isVisible = false
    }

    private var selectedSizeKiB: Int? = null

    private fun startRead() {
        readJob?.cancel()
        binding.dialogLogcatRefresh.isEnabled = false
        binding.dialogLogcatCurrent.text = context.getString(Strings.logcat_buffer_reading)
        setStatus(null, error = false)

        readJob = scope.launch {
            val result = withContext(Dispatchers.IO) { getSizes() }
            if (dialog?.isShowing != true) return@launch

            binding.dialogLogcatRefresh.isEnabled = true

            result.fold(
                onSuccess = { sizes ->
                    binding.dialogLogcatCurrent.text =
                        context.getString(Strings.logcat_buffer_current, formatSizes(sizes))
                    // The first successful read selects the real size - also when it only
                    // arrived on a manual refresh after a failed first read (that path used to
                    // leave the placeholder selected while showing the real value)
                    if (!preselected) {
                        preselected = true
                        preselect(sizes)
                    }
                    onSizesChanged(sizes)
                },
                onFailure = { throwable ->
                    val reason = (throwable as? LogcatBufferException)?.reason
                    binding.dialogLogcatCurrent.text = context.getString(Strings.logcat_buffer_unknown)

                    val message = if (reason == LogcatBufferFailure.PERMISSION) {
                        context.getString(Strings.logcat_buffer_permission_message)
                    } else {
                        context.getString(Strings.logcat_buffer_read_failed, throwable.readableMessage())
                    }
                    setStatus(message, error = true)

                    if (!preselected) clearDefaultSelection()
                },
            )
        }
    }

    private fun preselect(sizes: Map<String, Int>) {
        val current = sizes["main"] ?: sizes.values.firstOrNull()
        if (current != null && PRESETS_KIB.contains(current)) {
            val group = binding.dialogLogcatPresets
            val index = PRESETS_KIB.indexOf(current)
            (group.getChildAt(index) as? RadioButton)?.isChecked = true
            return
        }

        // Current size is not one of the presets: open the custom field with it prefilled so
        // the user sees the real value instead of an unrelated preset.
        binding.dialogLogcatCustomInput.setText(current?.toString().orEmpty())
        (binding.dialogLogcatPresets.getChildAt(binding.dialogLogcatPresets.childCount - 1) as? RadioButton)
            ?.isChecked = true
    }

    private fun apply(positive: Button) {
        val sizeKiB: Int

        if (customSelected) {
            val text = binding.dialogLogcatCustomInput.text?.toString()?.trim().orEmpty()
            val parsed = text.toIntOrNull()

            if (parsed == null || parsed <= 0) {
                binding.dialogLogcatCustomBox.error = context.getString(Strings.logcat_buffer_invalid_size)
                return
            }

            binding.dialogLogcatCustomBox.error = null
            sizeKiB = parsed
        } else {
            val selected = selectedSizeKiB

            if (selected == null) {
                setStatus(context.getString(Strings.logcat_buffer_pick), error = true)
                return
            }

            sizeKiB = selected
        }

        applyJob?.cancel()
        positive.isEnabled = false
        binding.dialogLogcatRefresh.isEnabled = false
        setStatus(context.getString(Strings.logcat_buffer_applying, formatSize(sizeKiB)), error = false)

        applyJob = scope.launch {
            val result = withContext(Dispatchers.IO) {
                setSize(SetLogcatBufferSizeUseCase.DEFAULT_BUFFERS, sizeKiB)
            }

            if (dialog?.isShowing == true) {
                positive.isEnabled = true
                binding.dialogLogcatRefresh.isEnabled = true
            }

            result.fold(
                onSuccess = { actual ->
                    val formatted = formatSizes(actual)

                    if (dialog?.isShowing == true) {
                        binding.dialogLogcatCurrent.text =
                            context.getString(Strings.logcat_buffer_current, formatted)
                        setStatus(context.getString(Strings.logcat_buffer_applied, formatted), error = false)
                    }

                    onSizesChanged(actual)
                },
                onFailure = { throwable ->
                    val permission = (throwable as? LogcatBufferException)?.reason == LogcatBufferFailure.PERMISSION
                    val message = if (permission) {
                        context.getString(Strings.logcat_buffer_permission_message)
                    } else {
                        context.getString(Strings.logcat_buffer_size_set_failed, throwable.readableMessage())
                    }

                    if (dialog?.isShowing == true) {
                        setStatus(message, error = true)
                    } else {
                        context.toast(message)
                    }
                },
            )
        }
    }

    private fun setStatus(text: String?, error: Boolean) {
        binding.dialogLogcatStatus.isVisible = !text.isNullOrEmpty()
        binding.dialogLogcatStatus.text = text.orEmpty()
        binding.dialogLogcatStatus.setTextColor(
            MaterialColors.getColor(
                binding.root,
                if (error) androidx.appcompat.R.attr.colorError
                else com.google.android.material.R.attr.colorOnSurfaceVariant,
                0xFF888888.toInt(),
            ),
        )
    }

    private fun formatSizes(sizes: Map<String, Int>): String {
        if (sizes.isEmpty()) return context.getString(Strings.logcat_buffer_unknown)

        return sizes.entries.joinToString("\n") { (name, sizeKiB) -> "$name: ${formatSize(sizeKiB)}" }
    }

    private fun Throwable.readableMessage(): String =
        message?.takeIf { it.isNotBlank() } ?: javaClass.simpleName

    companion object {
        private const val CUSTOM_TAG = -1

        /** Sizes offered as one-tap choices, in KiB. */
        private val PRESETS_KIB = listOf(256, 1024, 2048, 4096, 8192, 16384, 65536)

        fun formatSize(sizeKiB: Int): String =
            if (sizeKiB >= 1024 && sizeKiB % 1024 == 0) "${sizeKiB / 1024} MiB" else "$sizeKiB KiB"
    }
}
