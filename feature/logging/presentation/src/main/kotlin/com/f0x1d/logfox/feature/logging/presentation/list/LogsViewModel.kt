package com.f0x1d.logfox.feature.logging.presentation.list

import com.f0x1d.logfox.core.di.DefaultDispatcher
import com.f0x1d.logfox.core.tea.BaseStoreViewModel
import com.f0x1d.logfox.feature.logging.api.domain.GetCaseSensitiveUseCase
import com.f0x1d.logfox.feature.logging.api.domain.GetQueryUseCase
import com.f0x1d.logfox.feature.logging.api.domain.GetSearchModeUseCase
import com.f0x1d.logfox.feature.logging.api.domain.GetShowLogValuesUseCase
import com.f0x1d.logfox.feature.logging.api.model.LogLevel
import com.f0x1d.logfox.feature.preferences.api.domain.logs.GetLogsExpandedUseCase
import com.f0x1d.logfox.feature.preferences.api.domain.logs.GetLogsLevelFiltersUseCase
import com.f0x1d.logfox.feature.preferences.api.domain.logs.GetLogsTextSizeUseCase
import com.f0x1d.logfox.feature.preferences.api.domain.logs.GetResumeLoggingWithBottomTouchUseCase
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.SharingStarted
import javax.inject.Inject

@HiltViewModel
internal class LogsViewModel @Inject constructor(
    reducer: LogsReducer,
    effectHandler: LogsEffectHandler,
    viewStateMapper: LogsViewStateMapper,
    getResumeLoggingWithBottomTouchUseCase: GetResumeLoggingWithBottomTouchUseCase,
    getLogsExpandedUseCase: GetLogsExpandedUseCase,
    getLogsTextSizeUseCase: GetLogsTextSizeUseCase,
    getLogsLevelFiltersUseCase: GetLogsLevelFiltersUseCase,
    getShowLogValuesUseCase: GetShowLogValuesUseCase,
    getQueryUseCase: GetQueryUseCase,
    getCaseSensitiveUseCase: GetCaseSensitiveUseCase,
    getSearchModeUseCase: GetSearchModeUseCase,
    @DefaultDispatcher defaultDispatcher: CoroutineDispatcher,
) : BaseStoreViewModel<LogsViewState, LogsState, LogsCommand, LogsSideEffect>(
    initialState = LogsState(
        logs = emptyList(),
        paused = false,
        query = getQueryUseCase(),
        // Restored from the shared search data source: the mode used to live only in this
        // state, so the search panel could not show it and a re-created screen silently went
        // back to "normal"
        searchMode = getSearchModeUseCase(),
        // Restored, not reset: the chips used to live only in this view model, so re-creating
        // the screen (switching the backend does) silently showed every level again. Unknown
        // names are dropped, so a level removed in a future build cannot break the screen.
        // The stored value is the exact set of selected levels: an empty set is a deliberate
        // "no level" selection, while a set whose names are all unknown falls back to every
        // level instead of hiding the whole list.
        levelFilters = restoreLevelFilters(getLogsLevelFiltersUseCase()),
        caseSensitive = getCaseSensitiveUseCase(),
        filters = emptyList(),
        showLogValues = getShowLogValuesUseCase(),
        selectedIds = emptySet(),
        expandedOverrides = emptyMap(),
        logsExpanded = getLogsExpandedUseCase(),
        textSize = getLogsTextSizeUseCase(),
        resumeLoggingWithBottomTouch = getResumeLoggingWithBottomTouchUseCase(),
    ),
    reducer = reducer,
    effectHandlers = listOf(effectHandler),
    viewStateMapper = viewStateMapper,
    initialSideEffects = listOf(
        LogsSideEffect.LoadLogs,
        LogsSideEffect.ObservePreferences,
        LogsSideEffect.CheckLogcatSilent,
    ),
    viewStateMappingDispatcher = defaultDispatcher,
    // Thousands of rows are re-filtered and re-formatted on every tick; keep doing that in the
    // background and the app burns CPU (and battery) for a screen nobody is looking at.
    viewStateSharingStarted = SharingStarted.WhileSubscribed(5_000),
) {

}

/**
 * Restores the persisted level names into the exact level set.
 *
 * A top-level function and not a member: the initial state is built in the super constructor
 * call, where no member of the instance may be touched yet.
 */
private fun restoreLevelFilters(names: Set<String>): Set<LogLevel> {
    if (names.isEmpty()) return emptySet()

    val levels = names.mapNotNull { name -> LogLevel.entries.firstOrNull { it.name == name } }.toSet()

    // Every stored name is unknown (the preference was written by a build with different
    // level names): show everything instead of hiding the whole list
    return levels.ifEmpty { LogLevel.entries.toSet() }
}
