package com.f0x1d.logfox.feature.crashes.presentation.appcrashes

import com.f0x1d.logfox.core.tea.ReduceResult
import com.f0x1d.logfox.core.tea.Reducer
import com.f0x1d.logfox.core.tea.noSideEffects
import com.f0x1d.logfox.core.tea.withSideEffects
import javax.inject.Inject

internal class AppCrashesReducer @Inject constructor() : Reducer<AppCrashesState, AppCrashesCommand, AppCrashesSideEffect> {

    override fun reduce(
        state: AppCrashesState,
        command: AppCrashesCommand,
    ): ReduceResult<AppCrashesState, AppCrashesSideEffect> = when (command) {
        // Every database change answers with the whole loaded window, so this also ends a
        // pending "load more" - the flag cannot stay stuck even if the window did not grow
        is AppCrashesCommand.CrashesLoaded -> state.copy(
            crashes = command.crashes,
            loaded = true,
            loadingMore = false,
            hasMore = command.hasMore,
        ).noSideEffects()

        // Requests made while a page is on its way (a fling fires the scroll listener many
        // times) are dropped: widening the window twice would read the page in between twice
        is AppCrashesCommand.LoadMore -> if (!state.loaded || state.loadingMore || !state.hasMore) {
            state.noSideEffects()
        } else {
            state.copy(
                loadingMore = true,
            ).withSideEffects(AppCrashesSideEffect.LoadMore)
        }

        // A single crash is left out of the window that is already loaded: the list is not
        // scrolled back to the top for a row that simply disappears
        is AppCrashesCommand.DeleteCrash -> state.withSideEffects(
            AppCrashesSideEffect.DeleteCrash(command.crashId),
        )

        is AppCrashesCommand.CrashClicked -> state.withSideEffects(
            AppCrashesSideEffect.NavigateToCrashDetails(command.crashId),
        )
    }
}
