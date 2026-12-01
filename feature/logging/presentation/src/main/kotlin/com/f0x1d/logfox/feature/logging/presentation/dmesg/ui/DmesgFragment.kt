package com.f0x1d.logfox.feature.logging.presentation.dmesg.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.fragment.app.viewModels
import com.f0x1d.logfox.core.copy.copyText
import com.f0x1d.logfox.core.tea.BaseStoreFragment
import com.f0x1d.logfox.core.ui.view.setupBackButtonForNavController
import com.f0x1d.logfox.feature.logging.presentation.databinding.FragmentDmesgBinding
import com.f0x1d.logfox.feature.logging.presentation.dmesg.DmesgCommand
import com.f0x1d.logfox.feature.logging.presentation.dmesg.DmesgSideEffect
import com.f0x1d.logfox.feature.logging.presentation.dmesg.DmesgState
import com.f0x1d.logfox.feature.logging.presentation.dmesg.DmesgViewModel
import com.f0x1d.logfox.feature.logging.presentation.dmesg.DmesgViewState
import com.f0x1d.logfox.feature.strings.Strings
import dagger.hilt.android.AndroidEntryPoint
import dev.chrisbanes.insetter.applyInsetter

/**
 * Kernel ring buffer (dmesg) viewer.
 *
 * A one-shot read rather than a live stream: the kernel buffer is a snapshot anyway, and
 * polling it would need root on every tick. "Refresh" re-reads it through the selected
 * terminal (root / Shizuku).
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

    private companion object {
        // One TextView holding several megabytes is measured and laid out on the main thread
        const val MAX_PREVIEW_CHARS = 1_000_000
    }

    override fun inflateBinding(inflater: LayoutInflater, container: ViewGroup?) =
        FragmentDmesgBinding.inflate(inflater, container, false)

    override fun FragmentDmesgBinding.onViewCreated(view: View, savedInstanceState: Bundle?) {
        scrollView.applyInsetter {
            type(navigationBars = true) {
                padding(vertical = true)
            }
        }

        toolbar.setupBackButtonForNavController()

        refreshButton.setOnClickListener {
            send(DmesgCommand.Refresh)
        }

        copyButton.setOnClickListener {
            val text = fullText ?: return@setOnClickListener
            val ctx = context ?: return@setOnClickListener

            ctx.copyText(text)
        }
    }

    override fun render(state: DmesgViewState) {
        fullText = state.text

        binding.progress.isVisible = state.loading
        binding.refreshButton.isEnabled = !state.loading

        binding.errorText.isVisible = state.error != null
        binding.errorText.text = state.error

        val text = state.text ?: return

        val preview = if (text.length > MAX_PREVIEW_CHARS) {
            text.take(MAX_PREVIEW_CHARS) + "\n" +
                getString(Strings.preview_truncated, MAX_PREVIEW_CHARS)
        } else {
            text
        }

        // Re-setting an identical multi-megabyte string on every state change was re-measuring
        // the whole page and dropping the user's text selection
        if (binding.dmesgText.text?.toString() != preview) {
            binding.dmesgText.text = preview
        }
    }

    override fun handleSideEffect(sideEffect: DmesgSideEffect) {
        // Business logic only - handled by EffectHandler
    }
}
