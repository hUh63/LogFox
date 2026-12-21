package com.f0x1d.logfox.feature.dataviewer.presentation

import com.f0x1d.logfox.core.tea.BaseStoreViewModel
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject

@HiltViewModel
internal class DataViewerViewModel @Inject constructor(
    reducer: DataViewerReducer,
    effectHandler: DataViewerEffectHandler,
    viewStateMapper: DataViewerViewStateMapper,
) : BaseStoreViewModel<DataViewerViewState, DataViewerState, DataViewerCommand, DataViewerSideEffect>(
    initialState = DataViewerState(),
    reducer = reducer,
    effectHandlers = listOf(effectHandler),
    viewStateMapper = viewStateMapper,
)
