package com.f0x1d.logfox.feature.logging.presentation.dmesg

import com.f0x1d.logfox.core.tea.ViewStateMapper
import com.f0x1d.logfox.feature.logging.api.model.LogLevel
import javax.inject.Inject

internal class DmesgViewStateMapper @Inject constructor() :
    ViewStateMapper<DmesgState, DmesgViewState> {

    override fun map(state: DmesgState): DmesgViewState {
        val levels = state.levels

        val counts = HashMap<LogLevel, Int>(8)

        for (line in state.lines) {
            counts.merge(line.level, 1, Int::plus)
        }

        val visible = if (levels.isEmpty()) {
            state.lines
        } else {
            state.lines.filter { it.level in levels }
        }

        val text = if (visible.isEmpty()) {
            null
        } else {
            // One StringBuilder for the whole dump instead of joinToString's intermediate list
            buildString(visible.size * 64) {
                visible.forEachIndexed { index, line ->
                    if (index > 0) append('\n')
                    append(line.originalContent)
                }
            }
        }

        return DmesgViewState(
            text = text,
            loading = state.loading,
            error = state.error,
            levels = levels,
            autoRefresh = state.autoRefresh,
            levelCounts = counts,
            totalLines = visible.size,
        )
    }
}
