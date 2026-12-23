package com.f0x1d.logfox.feature.logging.presentation.search

import com.f0x1d.logfox.core.tea.ViewStateMapper
import com.f0x1d.logfox.feature.filters.api.model.isExpensiveRegex
import com.f0x1d.logfox.feature.logging.api.model.LogSearchMode
import javax.inject.Inject

internal class SearchLogsViewStateMapper @Inject constructor() : ViewStateMapper<SearchLogsState, SearchLogsViewState> {
    override fun map(state: SearchLogsState): SearchLogsViewState {
        val query = state.query

        // The list falls back to a plain text search for a pattern it cannot run (see
        // CompiledLogQuery), so the field has to say so instead of pretending the regex is in
        // effect: a pattern that does not compile, is too long or backtracks exponentially
        val queryError = state.searchMode == LogSearchMode.REGEX &&
            query != null &&
            query.isNotEmpty() &&
            // Guard with the structural check *before* compiling: a pathological pattern must
            // never reach Regex.compile() at all (same order as CompiledLogQuery.of)
            (isExpensiveRegex(query) || runCatching { Regex(query) }.isFailure)

        // The chips follow the field: while something is typed only the searches that start with
        // it are offered, so typing "And" leaves "Android" (and not the whole history) one tap
        // away. Prefix, not substring: a chip that matched "droid" in the middle of nothing the
        // user typed would be noise
        val historyFilter = state.historyFilter?.trim().orEmpty()
        val history = if (historyFilter.isEmpty()) {
            state.history
        } else {
            state.history.filter { entry -> entry.query.startsWith(historyFilter, ignoreCase = true) }
        }

        return SearchLogsViewState(
            query = query,
            caseSensitive = state.caseSensitive,
            searchMode = state.searchMode,
            queryError = queryError,
            history = history,
            historyEnabled = state.history.isNotEmpty(),
        )
    }
}
