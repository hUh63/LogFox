package com.f0x1d.logfox.feature.logging.presentation.search

import com.f0x1d.logfox.feature.logging.api.model.LogSearchMode

internal data class SearchLogsState(
    val query: String?,
    val caseSensitive: Boolean,
    /** Normal / inverted / regex, the same mode the log list filters with. */
    val searchMode: LogSearchMode = LogSearchMode.NORMAL,
    /** Recently applied searches, newest first (empty until [SearchLogsSideEffect.LoadHistory]). */
    val history: List<SearchHistoryEntry> = emptyList(),
    /**
     * What is being typed in the field right now.
     *
     * Only ever narrows [history] down to the chips that still match; it is not the applied
     * query (that is [query], which arrives back from the shared search data source when the
     * user submits the panel).
     */
    val historyFilter: String? = null,
)
