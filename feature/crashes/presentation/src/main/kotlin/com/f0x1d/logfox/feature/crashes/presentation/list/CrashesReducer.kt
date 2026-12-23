package com.f0x1d.logfox.feature.crashes.presentation.list

import com.f0x1d.logfox.core.tea.ReduceResult
import com.f0x1d.logfox.core.tea.Reducer
import com.f0x1d.logfox.core.tea.noSideEffects
import com.f0x1d.logfox.core.tea.withSideEffects
import javax.inject.Inject

internal class CrashesReducer @Inject constructor() : Reducer<CrashesState, CrashesCommand, CrashesSideEffect> {

    override fun reduce(
        state: CrashesState,
        command: CrashesCommand,
    ): ReduceResult<CrashesState, CrashesSideEffect> = when (command) {
        is CrashesCommand.Load -> state.withSideEffects(CrashesSideEffect.LoadCrashes)

        // Every database change answers with the whole loaded window, so this also ends a
        // pending "load more" - the flag cannot stay stuck even if the window did not grow
        is CrashesCommand.CrashesLoaded -> state.copy(
            crashes = command.crashes,
            currentSort = command.sortType,
            sortInReversedOrder = command.sortInReversedOrder,
            loaded = true,
            loadingMore = false,
            hasMore = command.hasMore,
        ).noSideEffects()

        // Requests made while a page is on its way (a fling fires the scroll listener many
        // times) are dropped: widening the window twice would read the page in between twice
        is CrashesCommand.LoadMoreCrashes -> if (!state.loaded || state.loadingMore || !state.hasMore) {
            state.noSideEffects()
        } else {
            state.copy(
                loadingMore = true,
            ).withSideEffects(CrashesSideEffect.LoadMoreCrashes)
        }

        is CrashesCommand.SearchedCrashesLoaded -> state.copy(
            searchedCrashes = command.searchedCrashes,
            searchedLoadingMore = false,
            searchedHasMore = command.hasMore,
            searchedLoaded = true,
        ).noSideEffects()

        is CrashesCommand.LoadMoreSearchedCrashes -> if (state.searchedLoadingMore || !state.searchedHasMore) {
            state.noSideEffects()
        } else {
            state.copy(
                searchedLoadingMore = true,
            ).withSideEffects(CrashesSideEffect.LoadMoreSearchedCrashes)
        }

        // A new query has no answer yet: the rows on screen (and the "no crashes" placeholder an
        // empty result showed) belong to the query the user just replaced
        is CrashesCommand.UpdateQuery -> state.copy(
            query = command.query,
            searchedLoaded = false,
        ).withSideEffects(
            CrashesSideEffect.UpdateSearchQuery(command.query),
        )

        // The order is applied to the loaded window, so a new order starts from the first page
        is CrashesCommand.UpdateSort -> state.withSideEffects(
            CrashesSideEffect.UpdateSortPreferences(
                sortType = command.sortType,
                sortInReversedOrder = command.sortInReversedOrder,
            ),
            CrashesSideEffect.ResetCrashesWindow,
        )

        is CrashesCommand.DeleteCrashesByPackageName -> state.withSideEffects(
            CrashesSideEffect.DeleteCrashesByPackageName(command.packageName),
            CrashesSideEffect.ResetCrashesWindow,
        )

        // A single crash is left out of the window that is already loaded: the list is not
        // scrolled back to the top for a row that simply disappears
        is CrashesCommand.DeleteCrash -> state.withSideEffects(
            CrashesSideEffect.DeleteCrash(command.crashId),
        )

        is CrashesCommand.ClearCrashes -> state.withSideEffects(
            CrashesSideEffect.ClearAllCrashes,
            CrashesSideEffect.ResetCrashesWindow,
        )

        // The import adds crashes of any age: the window the user had scrolled through is no
        // longer the newest page
        is CrashesCommand.SyncDropbox -> state.withSideEffects(
            CrashesSideEffect.SyncDropboxCrashes,
            CrashesSideEffect.ResetCrashesWindow,
        )

        is CrashesCommand.ShowMessage -> state.withSideEffects(
            CrashesSideEffect.ShowMessage(command.text),
        )

        is CrashesCommand.CheckAppDisabled -> state.withSideEffects(
            CrashesSideEffect.CheckAppDisabled(
                packageName = command.packageName,
                disabled = command.disabled,
            ),
        )

        is CrashesCommand.CrashClicked -> {
            val sideEffect = when (command.count) {
                1 -> CrashesSideEffect.NavigateToCrashDetails(command.crashId)
                else -> CrashesSideEffect.NavigateToAppCrashes(command.packageName, command.appName)
            }
            state.withSideEffects(sideEffect)
        }

        is CrashesCommand.SearchedCrashClicked -> state.withSideEffects(
            CrashesSideEffect.NavigateToCrashDetails(command.crashId),
        )

        is CrashesCommand.OpenBlacklist -> state.withSideEffects(
            CrashesSideEffect.NavigateToBlacklist,
        )
    }
}
