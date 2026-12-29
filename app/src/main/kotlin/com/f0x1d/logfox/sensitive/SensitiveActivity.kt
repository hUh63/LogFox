package com.f0x1d.logfox.sensitive

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.f0x1d.logfox.core.context.toast
import com.f0x1d.logfox.databinding.ActivitySensitiveBinding
import com.f0x1d.logfox.feature.strings.Strings
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * «Credentials and algorithms»: everything [SensitiveDetector] recognised in the log the app is
 * already collecting, newest first, filterable by family.
 *
 * The screen owns no state beyond the chip: every row comes from [SensitiveEventStore], so
 * leaving and re-entering (or rotating) shows the same list instead of an empty one. Tapping a
 * row opens a detail sheet with the full (capped at 4 KB) value, the note, the source tag and
 * the original line, each of them copyable - which is the whole point of the panel: get the
 * token out of the log without hunting for the line in the list.
 *
 * Security: the values are shown and copied, never stored. Nothing is written to a file, a
 * database or logcat, and a JWT is decoded - not verified - purely to name its algorithm.
 */
@AndroidEntryPoint
class SensitiveActivity : AppCompatActivity() {

    @Inject
    lateinit var store: SensitiveEventStore

    private lateinit var binding: ActivitySensitiveBinding

    private val adapter = SensitiveEventAdapter(::showDetail)

    /** null = the «All» chip. */
    private var selectedGroup: SensitiveGroup? = null

    private var lastEvents: List<SensitiveEvent> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        binding = ActivitySensitiveBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // targetSdk 36 draws edge-to-edge: the last row would sit under the gesture bar
        ViewCompat.setOnApplyWindowInsetsListener(binding.sensList) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.updatePadding(bottom = bars.bottom)
            insets
        }

        // The chip group restores its own checked chip across a re-creation (rotation, night
        // mode), but this field is a plain Activity field: without restoring it too the chip
        // said "JWT" while the list showed everything, and tapping the already-checked All chip
        // did nothing (the fix LinksActivity already carries)
        val restoredGroup = savedInstanceState?.getString(KEY_GROUP)?.let { name ->
            SensitiveGroup.entries.firstOrNull { it.name == name }
        }
        selectedGroup = restoredGroup

        binding.sensToolbar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }

        binding.sensList.layoutManager = LinearLayoutManager(this)
        binding.sensList.adapter = adapter

        binding.sensClear.setOnClickListener { store.clear() }
        binding.sensLimit.setOnClickListener { showLimitDialog() }

        binding.sensFilterGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            val checked = checkedIds.firstOrNull()

            selectedGroup = when (checked) {
                binding.sensChipJwt.id -> SensitiveGroup.JWT
                binding.sensChipSecret.id -> SensitiveGroup.SECRET
                binding.sensChipHash.id -> SensitiveGroup.HASH
                binding.sensChipAlgorithm.id -> SensitiveGroup.ALGORITHM
                else -> null
            }

            render()
        }

        if (restoredGroup != null) {
            val chip = when (restoredGroup) {
                SensitiveGroup.JWT -> binding.sensChipJwt
                SensitiveGroup.SECRET -> binding.sensChipSecret
                SensitiveGroup.HASH -> binding.sensChipHash
                SensitiveGroup.ALGORITHM -> binding.sensChipAlgorithm
            }

            chip.isChecked = true
        }

        // No logcat of its own: this starts following the buffer the app already collects.
        // Idempotent, so a second visit changes nothing
        store.start()

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    store.events.collect { events ->
                        lastEvents = events

                        render()
                    }
                }
            }
        }
    }

    private fun render() {
        val group = selectedGroup
        val shown = if (group == null) lastEvents else lastEvents.filter { it.kind.group == group }

        // Newest first, like the DNS and HTTP captures
        adapter.submitList(shown.asReversed().toList())

        binding.sensEmpty.isVisible = shown.isEmpty()

        binding.sensStats.text = getString(Strings.sensitive_stats, lastEvents.size, shown.size)
    }

    private fun showDetail(event: SensitiveEvent) {
        val source = buildString {
            append(event.sourceTag)

            event.packageName?.takeIf { it.isNotEmpty() }?.let { packageName ->
                append(" · ").append(packageName)
            }
        }

        val body = buildString {
            append(getString(Strings.sensitive_detail_value))
                .append(": ")
                .append(event.value)

            if (event.truncated) {
                append(' ').append(getString(Strings.sensitive_truncated))
            }

            append("\n\n")

            append(getString(Strings.sensitive_detail_desc)).append(": ").append(event.description)
            append("\n\n")
            append(getString(Strings.sensitive_detail_source)).append(": ").append(source)
            append("\n\n")
            append(getString(Strings.sensitive_detail_line)).append(":\n").append(event.rawLine)

            // The store keeps a preview of the line, not the line: saying so is the difference
            // between a copy that is complete and one that silently is not
            if (event.rawLineTruncated) {
                append('\n').append(
                    getString(Strings.sensitive_line_preview, SENSITIVE_MAX_RAW_LINE_CHARS),
                )
            }
        }

        MaterialAlertDialogBuilder(this)
            .setTitle(event.kind.labelRes)
            .setMessage(body)
            .setNeutralButton(Strings.sensitive_copy_value) { _, _ -> copy(event.value) }
            .setNegativeButton(Strings.sensitive_copy_line) { _, _ -> copy(event.rawLine) }
            .setPositiveButton(Strings.close, null)
            .show()
    }

    private fun copy(text: String) {
        // A 4 KB value is far below the binder transaction limit, but the clipboard is a system
        // service: a refusal must not crash the screen - and must not claim "copied" either
        // (this panel exists to get the token out of the log, a false success misleads)
        val copied = runCatching {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                ?: return@runCatching false

            val clip = ClipData.newPlainText("LogFox", text)

            // A credential copied out of the panel must not show up in the system clipboard
            // preview toast or be synced by the clipboard service: Android 13+ lets an app mark
            // the clip as sensitive
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                runCatching {
                    val extras = android.os.PersistableBundle()
                    extras.putBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE, true)
                    clip.description.extras = extras
                }
            }

            clipboard.setPrimaryClip(clip)
            true
        }.getOrDefault(false)

        toast(
            if (copied) {
                getString(Strings.sensitive_copied)
            } else {
                getString(Strings.error, "clipboard")
            },
        )
    }

    /** Cap chooser: unlimited (default) or a fixed number of events. */
    private fun showLimitDialog() {
        val presets = intArrayOf(0, 500, 1000, 2000, 5000, 10000)
        val labels = Array(presets.size + 1) { index ->
            if (index < presets.size) {
                if (presets[index] == 0) {
                    getString(Strings.sensitive_limit_unlimited)
                } else {
                    presets[index].toString()
                }
            } else {
                getString(Strings.sensitive_limit_custom)
            }
        }

        MaterialAlertDialogBuilder(this)
            .setTitle(Strings.sensitive_limit_title)
            .setItems(labels) { _, which ->
                if (which < presets.size) {
                    store.setMaxEvents(presets[which])
                } else {
                    showCustomLimitDialog()
                }
            }
            .setNegativeButton(Strings.close, null)
            .show()
    }

    private fun showCustomLimitDialog() {
        val input = android.widget.EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            hint = getString(Strings.sensitive_limit_custom_hint)
            setSingleLine(true)
            store.maxEvents().takeIf { it > 0 }?.let { setText(it.toString()) }
        }

        MaterialAlertDialogBuilder(this)
            .setTitle(Strings.sensitive_limit_custom)
            .setView(input)
            .setNegativeButton(Strings.close, null)
            .setPositiveButton(Strings.sensitive_limit_apply) { _, _ ->
                val value = input.text?.toString()?.trim()?.toIntOrNull()
                store.setMaxEvents(value?.coerceAtLeast(0) ?: 0)
            }
            .show()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)

        outState.putString(KEY_GROUP, selectedGroup?.name)
    }

    private companion object {
        /** [selectedGroup] across a re-created activity (see onCreate). */
        private const val KEY_GROUP = "logfox_sensitive_group"
    }
}
