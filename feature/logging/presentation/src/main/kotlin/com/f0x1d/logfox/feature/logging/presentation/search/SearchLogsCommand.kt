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

    /** Ask the effect handler for the persisted history (never read on the main thread). */
    data object LoadHistory : SearchLogsCommand

    data class HistoryLoaded(val entries: List<SearchHistoryEntry>) : SearchLogsCommand

    /** The field changed: only the history chips are narrowed down, nothing is searched yet. */
    data class HistoryFilterChanged(val text: String?) : SearchLogsCommand

    /** A history chip was tapped: apply its query *and* the mode it was saved with. */
    data class ApplyHistoryEntry(val entry: SearchHistoryEntry) : SearchLogsCommand

    data object ClearHistory : SearchLogsCommand
}
