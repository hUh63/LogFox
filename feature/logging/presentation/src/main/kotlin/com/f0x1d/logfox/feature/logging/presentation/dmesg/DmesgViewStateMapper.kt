package com.f0x1d.logfox.feature.logging.presentation.dmesg

import com.f0x1d.logfox.core.tea.ViewStateMapper
import javax.inject.Inject

internal class DmesgViewStateMapper @Inject constructor() :
    ViewStateMapper<DmesgState, DmesgViewState> {

    override fun map(state: DmesgState): DmesgViewState = DmesgViewState(
        text = state.text,
        loading = state.loading,
        error = state.error,
    )
}
