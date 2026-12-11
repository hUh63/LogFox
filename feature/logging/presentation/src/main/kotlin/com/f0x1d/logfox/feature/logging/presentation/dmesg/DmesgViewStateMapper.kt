package com.f0x1d.logfox.feature.logging.presentation.dmesg

import com.f0x1d.logfox.core.tea.ViewStateMapper
import com.f0x1d.logfox.feature.logging.api.model.LogLevel
import javax.inject.Inject

internal class DmesgViewStateMapper @Inject constructor() :
    ViewStateMapper<DmesgState, DmesgViewState> {

    override fun map(state: DmesgState): DmesgViewState {
        val levels = state.levels

        // One pass, no intermediate list: the previous version filtered into an ArrayList and
        // then walked it again to build the text - two full traversals of a dump that can hold
        // tens of thousands of lines, on every refresh/level change
        var visible = 0
        var text: String? = null

        if (state.lines.isNotEmpty()) {
            val builder = StringBuilder(state.lines.size * 48)

            for (line in state.lines) {
                if (levels.isNotEmpty() && line.level !in levels) continue

                if (visible > 0) builder.append('\n')

                builder.append(line.originalContent)
                visible++
            }

            if (visible > 0) text = builder.toString()
        }

        return DmesgViewState(
            text = text,
            loading = state.loading,
            error = state.error,
            levels = levels,
            autoRefresh = state.autoRefresh,
            totalLines = visible,
        )
    }
}
