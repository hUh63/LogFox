package com.f0x1d.logfox.feature.logging.presentation.search

import com.f0x1d.logfox.feature.logging.api.model.LogSearchMode

internal data class SearchLogsViewState(
    val query: String?,
    val caseSensitive: Boolean,
    val searchMode: LogSearchMode = LogSearchMode.NORMAL,
    /**
     * True when [searchMode] is REGEX and [query] is not a usable pattern (it does not compile,
     * is too long or backtracks exponentially). The list falls back to a plain text search in
     * that case, so the field says so instead of silently ignoring the mode.
     */
    val queryError: Boolean = false,
)
