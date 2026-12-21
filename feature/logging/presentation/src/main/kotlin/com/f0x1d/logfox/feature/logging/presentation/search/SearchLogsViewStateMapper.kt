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
            (runCatching { Regex(query) }.isFailure || isExpensiveRegex(query))

        return SearchLogsViewState(
            query = query,
            caseSensitive = state.caseSensitive,
            searchMode = state.searchMode,
            queryError = queryError,
        )
    }
}
