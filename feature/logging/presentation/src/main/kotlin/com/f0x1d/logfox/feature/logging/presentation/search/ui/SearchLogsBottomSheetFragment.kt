package com.f0x1d.logfox.feature.logging.presentation.search.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import androidx.core.view.isVisible
import androidx.fragment.app.viewModels
import com.f0x1d.logfox.core.tea.BaseStoreBottomSheetFragment
import com.f0x1d.logfox.feature.logging.api.model.LogSearchMode
import com.f0x1d.logfox.feature.logging.presentation.R
import com.f0x1d.logfox.feature.logging.presentation.databinding.SheetSearchBinding
import com.f0x1d.logfox.feature.logging.presentation.search.SearchLogsCommand
import com.f0x1d.logfox.feature.logging.presentation.search.SearchLogsSideEffect
import com.f0x1d.logfox.feature.logging.presentation.search.SearchLogsState
import com.f0x1d.logfox.feature.logging.presentation.search.SearchLogsViewModel
import com.f0x1d.logfox.feature.logging.presentation.search.SearchLogsViewState
import com.f0x1d.logfox.feature.strings.Strings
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

    /**
     * Mode last pushed into the toggle group; null means "not applied yet". The panel used to
     * look identical in all three modes, so "I switched the search mode and nothing changed"
     * was the expected result of looking at it.
     */
    private var lastRenderedSearchMode: LogSearchMode? = null

    /** Suppresses the checked listener while the mode is applied programmatically. */
    private var applyingSearchMode = false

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

        searchModeGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            // The group reports every check - including the one done from render() below - and
            // an unchecked event for the button that was left behind
            if (!isChecked || applyingSearchMode) return@addOnButtonCheckedListener

            val mode = when (checkedId) {
                R.id.search_mode_invert -> LogSearchMode.INVERT
                R.id.search_mode_regex -> LogSearchMode.REGEX
                else -> LogSearchMode.NORMAL
            }

            send(SearchLogsCommand.SetSearchMode(mode))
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

        // The mode control and the field hint are the only places the three modes differ
        // visually: they are pushed from the state (which comes from the shared search data
        // source), so the panel always shows the mode the list is actually filtering with
        if (lastRenderedSearchMode != state.searchMode) {
            lastRenderedSearchMode = state.searchMode

            val checkedId = when (state.searchMode) {
                LogSearchMode.INVERT -> R.id.search_mode_invert
                LogSearchMode.REGEX -> R.id.search_mode_regex
                LogSearchMode.NORMAL -> R.id.search_mode_normal
            }

            applyingSearchMode = true
            try {
                binding.searchModeGroup.check(checkedId)
            } finally {
                applyingSearchMode = false
            }

            binding.queryLayout.hint = getString(
                when (state.searchMode) {
                    LogSearchMode.INVERT -> Strings.search_hint_invert
                    LogSearchMode.REGEX -> Strings.search_hint_regex
                    LogSearchMode.NORMAL -> Strings.search_hint_normal
                },
            )
        }

        // A pattern the list cannot run is searched as plain text; without this the mode looked
        // like it did nothing at all
        val error = if (state.queryError) getString(Strings.invalid_regex_hint) else null
        if (binding.queryLayout.error != error) binding.queryLayout.error = error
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
