package com.f0x1d.logfox.feature.logging.presentation.search.ui

import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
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
import com.f0x1d.logfox.feature.logging.presentation.search.SearchHistoryEntry
import com.f0x1d.logfox.feature.logging.presentation.search.SearchLogsCommand
import com.f0x1d.logfox.feature.logging.presentation.search.SearchLogsSideEffect
import com.f0x1d.logfox.feature.logging.presentation.search.SearchLogsState
import com.f0x1d.logfox.feature.logging.presentation.search.SearchLogsViewModel
import com.f0x1d.logfox.feature.logging.presentation.search.SearchLogsViewState
import com.f0x1d.logfox.feature.strings.Strings
import com.google.android.material.chip.Chip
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

    /**
     * History chips last rendered.
     *
     * Compared by value so a render that changed something else (the mode, the case sensitivity)
     * does not rebuild the chip row - and reset for every new view, because a re-created view
     * has an empty chip group and the old marker would keep it empty.
     */
    private var lastRenderedHistory: List<SearchHistoryEntry>? = null

    /**
     * Suppresses the text watcher while the field is filled from the state: the query that is
     * already applied must not narrow the history chips down to itself before the user typed
     * anything.
     */
    private var applyingQuery = false

    override val viewModel by viewModels<SearchLogsViewModel>()

    override fun inflateBinding(inflater: LayoutInflater, container: ViewGroup?) = SheetSearchBinding.inflate(inflater, container, false)

    override fun SheetSearchBinding.onViewCreated(view: View, savedInstanceState: Bundle?) {
        // A re-created view has empty widgets: the "already rendered" markers of the previous
        // view would skip the first render and leave the field, the mode group and the history
        // blank. Forgetting them makes the first render after a rotation repopulate all three.
        lastRenderedQuery = null
        queryApplied = false
        lastRenderedSearchMode = null
        lastRenderedHistory = null
        applyingQuery = false
        applyingSearchMode = false

        clearSearchButton.setOnClickListener {
            search(null)
        }

        clearHistoryButton.setOnClickListener {
            send(SearchLogsCommand.ClearHistory)
        }

        // The chips follow the field: while something is typed only the saved searches that
        // start with it stay on screen (the filtering itself lives in the view state mapper)
        queryText.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(text: CharSequence?, start: Int, count: Int, after: Int) = Unit

            override fun onTextChanged(text: CharSequence?, start: Int, before: Int, count: Int) = Unit

            override fun afterTextChanged(text: Editable?) {
                if (applyingQuery) return

                send(SearchLogsCommand.HistoryFilterChanged(text?.toString()))
            }
        })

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
                // Guarded: the watcher would otherwise narrow the history chips down to the
                // query that is only being restored into the field
                applyingQuery = true
                try {
                    binding.queryText.setText(state.query)
                    binding.queryText.setSelection(binding.queryText.text?.length ?: 0)
                } finally {
                    applyingQuery = false
                }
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

        // Nothing remembered yet (fresh install, cleared history): the whole row - chips and the
        // clear button - disappears, so the panel stays the one it always was
        binding.searchHistoryContainer.isVisible = state.historyEnabled
        renderHistory(state.history)
    }

    /**
     * Rebuilds the history chips.
     *
     * Only when the list actually changed: render() runs for every state change (a checkbox, a
     * mode button, ...) and re-adding the chips re-laid out the row each time.
     */
    private fun renderHistory(entries: List<SearchHistoryEntry>) {
        if (entries == lastRenderedHistory) return

        lastRenderedHistory = entries

        binding.searchHistoryGroup.removeAllViews()
        // A prefix that matches nothing leaves the chips empty but the "clear history" button
        // reachable (the row as a whole only exists while there is history)
        binding.searchHistoryScroll.isVisible = entries.isNotEmpty()

        entries.forEach { entry ->
            val chip = Chip(requireContext())

            chip.text = historyChipText(entry)
            chip.isCheckable = false
            chip.isClickable = true
            // One tap applies it: the panel dismisses itself from the reducer's Dismiss effect,
            // the same as tapping the search button
            chip.setOnClickListener {
                send(SearchLogsCommand.ApplyHistoryEntry(entry))
            }

            binding.searchHistoryGroup.addView(chip)
        }
    }

    /**
     * A chip shows its mode the way the toolbar subtitle does (`-text` for the inverted search,
     * `re:text` for a regular expression): tapping it restores that mode as well, and two
     * entries with the same text in different modes have to be tellable apart.
     */
    private fun historyChipText(entry: SearchHistoryEntry): String = buildString {
        when (entry.mode) {
            LogSearchMode.INVERT -> append("-")
            LogSearchMode.REGEX -> append("re:")
            LogSearchMode.NORMAL -> Unit
        }

        append(entry.query)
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
