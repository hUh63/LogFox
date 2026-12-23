package com.f0x1d.logfox.feature.logging.presentation.dmesg.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.f0x1d.logfox.core.copy.copyText
import com.f0x1d.logfox.core.tea.BaseStoreFragment
import com.f0x1d.logfox.core.ui.view.setupBackButtonForNavController
import com.f0x1d.logfox.feature.logging.api.model.LogLevel
import com.f0x1d.logfox.feature.logging.presentation.R
import com.f0x1d.logfox.feature.logging.presentation.databinding.FragmentDmesgBinding
import com.f0x1d.logfox.feature.logging.presentation.dmesg.DmesgCommand
import com.f0x1d.logfox.feature.logging.presentation.dmesg.DmesgSideEffect
import com.f0x1d.logfox.feature.logging.presentation.dmesg.DmesgState
import com.f0x1d.logfox.feature.logging.presentation.dmesg.DmesgViewModel
import com.f0x1d.logfox.feature.logging.presentation.dmesg.DmesgViewState
import com.f0x1d.logfox.feature.strings.Strings
import dagger.hilt.android.AndroidEntryPoint
import dev.chrisbanes.insetter.applyInsetter
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Kernel ring buffer (dmesg) viewer.
 *
 * A one-shot read rather than a live stream: the kernel buffer is a snapshot anyway, and
 * polling it needs root on every tick - hence the opt-in "auto refresh" instead of a hot loop.
 */
@AndroidEntryPoint
internal class DmesgFragment :
    BaseStoreFragment<
        FragmentDmesgBinding,
        DmesgViewState,
        DmesgState,
        DmesgCommand,
        DmesgSideEffect,
        DmesgViewModel,
        >() {

    override val viewModel by viewModels<DmesgViewModel>()

    private var fullText: String? = null

    private var autoRefreshJob: Job? = null

    /** The button that was last rendered as "on", to avoid touching every button on each frame */
    private var renderedLevels: Set<LogLevel>? = null

    /**
     * The truncated text last handed to the TextView.
     *
     * Comparing against `dmesgText.text.toString()` copied the whole page (up to a million
     * chars) on the main thread just to decide that nothing had changed - every refresh, every
     * 30 s auto-refresh included.
     */
    private var renderedPreview: String? = null

    private companion object {
        // One TextView holding several megabytes is measured and laid out on the main thread
        const val MAX_PREVIEW_CHARS = 1_000_000

        const val AUTO_REFRESH_INTERVAL_MS = 30_000L
    }

    private fun levelButtons() = listOf(
        binding.levelV to LogLevel.VERBOSE,
        binding.levelD to LogLevel.DEBUG,
        binding.levelI to LogLevel.INFO,
        binding.levelW to LogLevel.WARNING,
        binding.levelE to LogLevel.ERROR,
        binding.levelF to LogLevel.FATAL,
    )

    override fun inflateBinding(inflater: LayoutInflater, container: ViewGroup?) =
        FragmentDmesgBinding.inflate(inflater, container, false)

    override fun FragmentDmesgBinding.onViewCreated(view: View, savedInstanceState: Bundle?) {
        // The TextView is new, so its text is empty even when renderedPreview still holds
        // the string applied to the previous view; without this reset the equality check in
        // render() skipped the first frame and the recreated page stayed blank.
        renderedPreview = null
        renderedLevels = null

        scrollView.applyInsetter {
            type(navigationBars = true) {
                padding(vertical = true)
            }
        }

        toolbar.setupBackButtonForNavController()
        toolbar.inflateMenu(R.menu.dmesg_menu)
        toolbar.setOnMenuItemClickListener { item ->
            if (item.itemId == R.id.auto_refresh_item) {
                send(DmesgCommand.ToggleAutoRefresh)
                true
            } else {
                false
            }
        }

        refreshButton.setOnClickListener {
            send(DmesgCommand.Refresh)
        }

        copyButton.setOnClickListener {
            val text = fullText ?: return@setOnClickListener
            val ctx = context ?: return@setOnClickListener

            ctx.copyText(text)
        }

        levelButtons().forEach { (button, level) ->
            button.setOnClickListener { send(DmesgCommand.ToggleLevel(level)) }
        }
    }

    override fun render(state: DmesgViewState) {
        fullText = state.text

        binding.progress.isVisible = state.loading
        binding.refreshButton.isEnabled = !state.loading

        binding.errorText.isVisible = state.error != null
        binding.errorText.text = state.error

        binding.countText.text = getString(Strings.lines_count, state.totalLines)

        renderLevels(state.levels)
        renderAutoRefresh(state.autoRefresh)

        val text = state.text

        if (text == null) {
            // Either nothing was read yet, or the level filter emptied the page
            if (!state.loading && state.error == null && state.levels.isNotEmpty()) {
                binding.dmesgText.setText(Strings.dmesg_no_matches)
            } else {
                binding.dmesgText.text = null
            }

            // The next non-null text must be applied even if it equals the one rendered before
            // this empty state
            renderedPreview = null

            return
        }

        val preview = if (text.length > MAX_PREVIEW_CHARS) {
            text.take(MAX_PREVIEW_CHARS) + "\n" +
                getString(Strings.preview_truncated, MAX_PREVIEW_CHARS)
        } else {
            text
        }

        // Re-setting an identical multi-megabyte string on every state change was re-measuring
        // the whole page and dropping the user's text selection
        if (renderedPreview != preview) {
            renderedPreview = preview
            binding.dmesgText.text = preview
        }
    }

    private fun renderLevels(levels: Set<LogLevel>) {
        if (renderedLevels == levels) return

        renderedLevels = levels

        levelButtons().forEach { (button, level) ->
            // No filter = everything shown, so every button reads as "on"
            val active = levels.isEmpty() || level in levels

            button.alpha = if (active) 1f else 0.35f
            button.isEnabled = true
        }
    }

    private fun renderAutoRefresh(enabled: Boolean) {
        binding.toolbar.menu.findItem(R.id.auto_refresh_item)?.isChecked = enabled

        if (enabled) {
            if (autoRefreshJob?.isActive == true) return

            autoRefreshJob = viewLifecycleOwner.lifecycleScope.launch {
                // A screen in the back stack (STOPPED) kept running dmesg every few seconds:
                // repeatOnLifecycle suspends the loop until the view is started again
                repeatOnLifecycle(Lifecycle.State.STARTED) {
                    while (isActive) {
                        delay(AUTO_REFRESH_INTERVAL_MS)
                        send(DmesgCommand.Refresh)
                    }
                }
            }
        } else {
            autoRefreshJob?.cancel()
            autoRefreshJob = null
        }
    }

    override fun handleSideEffect(sideEffect: DmesgSideEffect) {
        // Business logic only - handled by EffectHandler
    }

    override fun onDestroyView() {
        // Both fields describe views that are about to be destroyed. Without the reset a
        // recreated view (rotation, theme change) hit the "already rendered" short circuit and
        // the level chips silently lost their dimmed state / the dmesg page stayed blank.
        renderedLevels = null
        renderedPreview = null
        fullText = null

        autoRefreshJob?.cancel()
        autoRefreshJob = null

        super.onDestroyView()
    }
}
