package com.f0x1d.logfox.feature.logging.presentation.search.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import androidx.core.view.isVisible
import androidx.fragment.app.viewModels
import com.f0x1d.logfox.core.tea.BaseStoreBottomSheetFragment
import com.f0x1d.logfox.feature.logging.presentation.databinding.SheetSearchBinding
import com.f0x1d.logfox.feature.logging.presentation.search.SearchLogsCommand
import com.f0x1d.logfox.feature.logging.presentation.search.SearchLogsSideEffect
import com.f0x1d.logfox.feature.logging.presentation.search.SearchLogsState
import com.f0x1d.logfox.feature.logging.presentation.search.SearchLogsViewModel
import com.f0x1d.logfox.feature.logging.presentation.search.SearchLogsViewState
import dagger.hilt.android.AndroidEntryPoint

@AndroidEntryPoint
internal class SearchLogsBottomSheetFragment :
    BaseStoreBottomSheetFragment<
        SheetSearchBinding,
        SearchLogsViewState,
        SearchLogsState,
        SearchLogsCommand,
        SearchLogsSideEffect,
        SearchLogsViewModel,
        >() {

    /** Last query pushed into the field; null means "not applied yet". */
    private var lastRenderedQuery: String? = null
    private var queryApplied = false


    override val viewModel by viewModels<SearchLogsViewModel>()

    override fun inflateBinding(inflater: LayoutInflater, container: ViewGroup?) = SheetSearchBinding.inflate(inflater, container, false)

    override fun SheetSearchBinding.onViewCreated(view: View, savedInstanceState: Bundle?) {
        clearSearchButton.setOnClickListener {
            search(null)
        }

        searchButton.setOnClickListener {
            search(queryText.text?.toString())
        }
        queryText.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                search(queryText.text?.toString())
                true
            } else {
                false
            }
        }

        caseSensitiveCheckbox.setOnClickListener {
            send(SearchLogsCommand.ToggleCaseSensitive)
        }

        queryText.requestFocus()
    }

    override fun render(state: SearchLogsViewState) {
        // Only mirror the saved query when it actually changed. The state query stays null
        // until the user submits, so comparing the field against it on every render wiped
        // whatever was being typed as soon as any other state changed (toggling the case
        // sensitivity checkbox was enough).
        if (!queryApplied || state.query != lastRenderedQuery) {
            val current = binding.queryText.text?.toString()

            if (current != state.query) {
                binding.queryText.setText(state.query)
                binding.queryText.setSelection(binding.queryText.text?.length ?: 0)
            }

            lastRenderedQuery = state.query
            queryApplied = true
        }

        binding.clearSearchButton.isVisible = state.query != null
        binding.caseSensitiveCheckbox.isChecked = state.caseSensitive
    }

    override fun handleSideEffect(sideEffect: SearchLogsSideEffect) {
        when (sideEffect) {
            is SearchLogsSideEffect.Dismiss -> dismiss()

            // Business logic side effects - handled by EffectHandler
            else -> Unit
        }
    }

    private fun search(text: String?) {
        if (text?.isEmpty() == true) return

        send(SearchLogsCommand.UpdateQuery(text))
    }
}
