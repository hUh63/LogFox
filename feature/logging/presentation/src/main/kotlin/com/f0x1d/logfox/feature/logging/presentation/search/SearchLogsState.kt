package com.f0x1d.logfox.feature.logging.presentation.search

import com.f0x1d.logfox.feature.logging.api.model.LogSearchMode

internal data class SearchLogsState(
    val query: String?,
    val caseSensitive: Boolean,
    /** Normal / inverted / regex, the same mode the log list filters with. */
    val searchMode: LogSearchMode = LogSearchMode.NORMAL,
)
