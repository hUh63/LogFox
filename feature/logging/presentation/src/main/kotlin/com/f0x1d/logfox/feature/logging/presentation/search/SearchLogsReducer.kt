package com.f0x1d.logfox.feature.logging.presentation.search

import com.f0x1d.logfox.core.tea.ReduceResult
import com.f0x1d.logfox.core.tea.Reducer
import com.f0x1d.logfox.core.tea.noSideEffects
import com.f0x1d.logfox.core.tea.withSideEffects
import javax.inject.Inject

internal class SearchLogsReducer @Inject constructor() : Reducer<SearchLogsState, SearchLogsCommand, SearchLogsSideEffect> {

    override fun reduce(
        state: SearchLogsState,
        command: SearchLogsCommand,
    ): ReduceResult<SearchLogsState, SearchLogsSideEffect> = when (command) {
        is SearchLogsCommand.Load -> {
            state.withSideEffects(SearchLogsSideEffect.LoadQuery)
        }

        is SearchLogsCommand.QueryLoaded -> {
            state.copy(query = command.query).noSideEffects()
        }

        is SearchLogsCommand.CaseSensitiveLoaded -> {
            state.copy(caseSensitive = command.caseSensitive).noSideEffects()
        }

        is SearchLogsCommand.SearchModeLoaded -> {
            state.copy(searchMode = command.mode).noSideEffects()
        }

        is SearchLogsCommand.UpdateQuery -> {
            val query = command.query

            if (query.isNullOrBlank()) {
                // "Clear" applies an empty search: nothing to remember
                state.withSideEffects(
                    SearchLogsSideEffect.SaveQuery(query),
                    SearchLogsSideEffect.Dismiss,
                )
            } else {
                // Submitting is the moment a search becomes history. The list the chips are
                // drawn from comes back from the store (HistoryLoaded), so the state can never
                // show an entry that was not actually written
                state.withSideEffects(
                    SearchLogsSideEffect.SaveQuery(query),
                    SearchLogsSideEffect.SaveHistoryEntry(query, state.searchMode),
                    SearchLogsSideEffect.Dismiss,
                )
            }
        }

        is SearchLogsCommand.ToggleCaseSensitive -> {
            val newCaseSensitive = !state.caseSensitive
            state.copy(caseSensitive = newCaseSensitive)
                .withSideEffects(SearchLogsSideEffect.SaveCaseSensitive(newCaseSensitive))
        }

        is SearchLogsCommand.SetSearchMode -> {
            if (state.searchMode == command.mode) {
                state.noSideEffects()
            } else {
                // Written to the same shared data source the log list reads, so picking a mode
                // here changes the list without going through the overflow menu
                state.copy(searchMode = command.mode)
                    .withSideEffects(SearchLogsSideEffect.SaveSearchMode(command.mode))
            }
        }

        is SearchLogsCommand.LoadHistory -> {
            state.withSideEffects(SearchLogsSideEffect.LoadHistory)
        }

        is SearchLogsCommand.HistoryLoaded -> {
            state.copy(history = command.entries).noSideEffects()
        }

        is SearchLogsCommand.HistoryFilterChanged -> {
            // Keystrokes land here: a no-op when the filter did not change keeps a render (and
            // the chip rebuild that comes with it) out of every repeat of the same text
            if (state.historyFilter == command.text) {
                state.noSideEffects()
            } else {
                state.copy(historyFilter = command.text).noSideEffects()
            }
        }

        is SearchLogsCommand.ApplyHistoryEntry -> {
            // A chip restores the whole search, not just its text: the mode it was saved with
            // goes back into the same shared data source the list and the toolbar subtitle read,
            // and the entry moves back to the front of the history
            state.withSideEffects(
                SearchLogsSideEffect.SaveQuery(command.entry.query),
                SearchLogsSideEffect.SaveSearchMode(command.entry.mode),
                SearchLogsSideEffect.SaveHistoryEntry(command.entry.query, command.entry.mode),
                SearchLogsSideEffect.Dismiss,
            )
        }

        is SearchLogsCommand.ClearHistory -> {
            state.copy(history = emptyList(), historyFilter = null)
                .withSideEffects(SearchLogsSideEffect.ClearHistory)
        }
    }
}
