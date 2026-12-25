package com.f0x1d.logfox.uiinspect

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.view.LayoutInflater
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.f0x1d.logfox.core.context.toast
import com.f0x1d.logfox.databinding.ActivityUiInspectBinding
import com.f0x1d.logfox.databinding.DialogUiNodeDetailsBinding
import com.f0x1d.logfox.feature.strings.Strings
import com.f0x1d.logfox.feature.terminals.api.domain.GetSelectedTerminalUseCase
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

/**
 * Layout inspector: dumps the current screen with `uiautomator` (through the terminal the user
 * selected - Root / Shizuku / ADB) and shows the resulting node tree.
 *
 * There is no accessibility service and no manifest permission behind this: the dump is one
 * shell command run over the backend that already exists for the log collection, so the screen
 * only has to be watched by an app that can already read logs.
 */
@AndroidEntryPoint
class UiInspectActivity : AppCompatActivity() {

    private companion object {
        const val KEY_QUERY = "query"
    }

    @Inject
    lateinit var getSelectedTerminalUseCase: GetSelectedTerminalUseCase

    private lateinit var binding: ActivityUiInspectBinding
    private lateinit var adapter: UiNodeAdapter
    private lateinit var runner: UiDumpRunner

    private var snapshot: UiSnapshot? = null

    private var dumpJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        binding = ActivityUiInspectBinding.inflate(layoutInflater)
        setContentView(binding.root)

        runner = UiDumpRunner(getSelectedTerminalUseCase)

        adapter = UiNodeAdapter(::showDetails)
        binding.uiInspectList.layoutManager = LinearLayoutManager(this)
        binding.uiInspectList.adapter = adapter

        // targetSdk 36 draws edge-to-edge: the last node would sit under the gesture bar
        ViewCompat.setOnApplyWindowInsetsListener(binding.uiInspectList) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.updatePadding(bottom = bars.bottom)
            insets
        }

        binding.uiInspectToolbar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }
        binding.uiInspectDumpButton.setOnClickListener { dump(interactive = true) }

        binding.uiInspectSearch.setText(savedInstanceState?.getString(KEY_QUERY).orEmpty())
        binding.uiInspectSearch.doAfterTextChanged { applyFilter() }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)

        outState.putString(KEY_QUERY, binding.uiInspectSearch.text?.toString().orEmpty())
    }

    /** Runs one dump off the main thread (the terminal call blocks a worker for seconds). */
    private fun dump(interactive: Boolean) {
        // uiautomator only runs one instance at a time; a second tap must not queue behind it
        if (dumpJob?.isActive == true) return

        binding.uiInspectDumpButton.isEnabled = false
        binding.uiInspectStatus.text = getString(Strings.ui_inspect_status_dumping)

        dumpJob = lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { runner.dump(interactive = interactive) }

            if (isFinishing || isDestroyed) return@launch

            binding.uiInspectDumpButton.isEnabled = true

            when (result) {
                is UiDumpRunner.Result.Success -> {
                    snapshot = result.snapshot

                    applyFilter()
                }

                is UiDumpRunner.Result.Error -> {
                    binding.uiInspectStatus.text = describe(result)
                }
            }
        }
    }

    /** Applies the filter box to the last snapshot and updates the adapter + the status line. */
    private fun applyFilter() {
        val current = snapshot ?: return

        val query = binding.uiInspectSearch.text?.toString().orEmpty().trim()

        val shown = if (query.isEmpty()) {
            current.nodes
        } else {
            current.nodes.filter { UiSelector.matchesQuery(it, query) }
        }

        adapter.submit(shown)

        binding.uiInspectStatus.text = if (query.isEmpty()) {
            getString(Strings.ui_inspect_status_count, shown.size, current.rotation)
        } else {
            getString(Strings.ui_inspect_status_filtered, shown.size, current.nodes.size)
        }
    }

    /** The localized explanation plus what the terminal actually printed. */
    private fun describe(error: UiDumpRunner.Result.Error): CharSequence {
        val localized = getString(
            when (error.failure) {
                UiDumpRunner.Failure.DefaultTerminal -> Strings.ui_inspect_error_default_terminal

                UiDumpRunner.Failure.Unavailable -> Strings.ui_inspect_error_unavailable

                UiDumpRunner.Failure.IdleState -> Strings.ui_inspect_error_idle

                UiDumpRunner.Failure.NoRootNode -> Strings.ui_inspect_error_no_root

                UiDumpRunner.Failure.Timeout -> Strings.ui_inspect_error_timeout

                UiDumpRunner.Failure.Failed -> Strings.ui_inspect_error_failed
            },
        )

        val detail = error.message.trim()

        return if (detail.isEmpty()) localized else "$localized\n$detail"
    }

    /** Every attribute of the node, its XPath and the matching `input tap`, all copyable. */
    private fun showDetails(node: UiNode) {
        val nodes = snapshot?.nodes.orEmpty()

        val details = UiSelector.details(node, nodes)

        val dialogBinding = DialogUiNodeDetailsBinding.inflate(LayoutInflater.from(this))
        dialogBinding.nodeDetailsText.text = details

        MaterialAlertDialogBuilder(this)
            .setTitle(UiSelector.describe(node))
            .setView(dialogBinding.root)
            .setPositiveButton(Strings.close, null)
            .show()

        dialogBinding.nodeDetailsCopyXpath.setOnClickListener {
            copy(UiSelector.xpath(node, nodes))
        }

        dialogBinding.nodeDetailsCopyTap.setOnClickListener {
            copy(UiSelector.tapCommand(node))
        }

        dialogBinding.nodeDetailsCopyAll.setOnClickListener {
            copy(details)
        }
    }

    /**
     * core.copy's `copyText` is not on the app module's classpath, and the payloads here are a
     * few hundred characters of XPath / attributes, so no clipboard cap is needed.
     */
    private fun copy(text: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager

        val copied = clipboard != null && runCatching {
            clipboard.setPrimaryClip(ClipData.newPlainText("LogFox", text))
        }.isSuccess

        if (copied) {
            toast(Strings.copied)
        } else {
            toast(getString(Strings.error, text.take(80)))
        }
    }
}
