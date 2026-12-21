package com.f0x1d.logfox.feature.logging.presentation.search

import com.f0x1d.logfox.core.tea.BaseStoreViewModel
import com.f0x1d.logfox.feature.logging.api.domain.GetCaseSensitiveUseCase
import com.f0x1d.logfox.feature.logging.api.domain.GetQueryUseCase
import com.f0x1d.logfox.feature.logging.api.domain.GetSearchModeUseCase
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject

@HiltViewModel
internal class SearchLogsViewModel @Inject constructor(
    reducer: SearchLogsReducer,
    effectHandler: SearchLogsEffectHandler,
    viewStateMapper: SearchLogsViewStateMapper,
    getQueryUseCase: GetQueryUseCase,
    getCaseSensitiveUseCase: GetCaseSensitiveUseCase,
    getSearchModeUseCase: GetSearchModeUseCase,
) : BaseStoreViewModel<SearchLogsViewState, SearchLogsState, SearchLogsCommand, SearchLogsSideEffect>(
    // The history starts empty and is loaded by LoadHistory below: it lives in
    // SharedPreferences, and the first read of a preferences file is a synchronous disk read
    // that has no business happening in a view model constructor on the main thread
    initialState = SearchLogsState(
        query = getQueryUseCase(),
        caseSensitive = getCaseSensitiveUseCase(),
        searchMode = getSearchModeUseCase(),
    ),
    reducer = reducer,
    effectHandlers = listOf(effectHandler),
    viewStateMapper = viewStateMapper,
    initialSideEffects = listOf(
        SearchLogsSideEffect.LoadQuery,
        SearchLogsSideEffect.LoadCaseSensitive,
        SearchLogsSideEffect.LoadSearchMode,
        SearchLogsSideEffect.LoadHistory,
    ),
)
