package com.f0x1d.logfox.feature.logging.presentation.dmesg

import com.f0x1d.logfox.core.tea.BaseStoreViewModel
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject

@HiltViewModel
internal class DmesgViewModel @Inject constructor(
    reducer: DmesgReducer,
    effectHandler: DmesgEffectHandler,
    viewStateMapper: DmesgViewStateMapper,
) : BaseStoreViewModel<DmesgViewState, DmesgState, DmesgCommand, DmesgSideEffect>(
    initialState = DmesgState(),
    reducer = reducer,
    effectHandlers = listOf(effectHandler),
    viewStateMapper = viewStateMapper,
    initialSideEffects = listOf(DmesgSideEffect.Load),
)
