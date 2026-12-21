package com.f0x1d.logfox.feature.logging.presentation.search

import com.f0x1d.logfox.feature.logging.api.model.LogSearchMode

internal sealed interface SearchLogsCommand {
    data object Load : SearchLogsCommand

    data class QueryLoaded(val query: String?) : SearchLogsCommand

    data class CaseSensitiveLoaded(val caseSensitive: Boolean) : SearchLogsCommand

    data class SearchModeLoaded(val mode: LogSearchMode) : SearchLogsCommand

    data class UpdateQuery(val query: String?) : SearchLogsCommand

    data object ToggleCaseSensitive : SearchLogsCommand

    data class SetSearchMode(val mode: LogSearchMode) : SearchLogsCommand
}
