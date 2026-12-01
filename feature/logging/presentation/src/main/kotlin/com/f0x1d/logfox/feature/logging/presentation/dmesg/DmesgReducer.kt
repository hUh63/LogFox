package com.f0x1d.logfox.feature.logging.presentation.dmesg

import com.f0x1d.logfox.core.tea.ReduceResult
import com.f0x1d.logfox.core.tea.Reducer
import com.f0x1d.logfox.core.tea.noSideEffects
import com.f0x1d.logfox.core.tea.withSideEffects
import javax.inject.Inject

internal class DmesgReducer @Inject constructor() :
    Reducer<DmesgState, DmesgCommand, DmesgSideEffect> {

    override fun reduce(
        state: DmesgState,
        command: DmesgCommand,
    ): ReduceResult<DmesgState, DmesgSideEffect> = when (command) {
        is DmesgCommand.Refresh -> {
            state.copy(loading = true, error = null)
                .withSideEffects(DmesgSideEffect.Load)
        }

        is DmesgCommand.Loaded -> {
            state.copy(lines = command.lines, loading = false, error = null)
                .noSideEffects()
        }

        is DmesgCommand.Failed -> {
            // The previous dump is kept on screen: a failed refresh should not blank the page
            state.copy(loading = false, error = command.message)
                .noSideEffects()
        }

        is DmesgCommand.ToggleLevel -> {
            val levels = state.levels

            state.copy(
                levels = if (command.level in levels) levels - command.level else levels + command.level,
            ).noSideEffects()
        }

        is DmesgCommand.ToggleAutoRefresh -> {
            state.copy(autoRefresh = !state.autoRefresh).noSideEffects()
        }
    }
}
