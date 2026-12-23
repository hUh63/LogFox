package com.f0x1d.logfox.feature.logging.presentation.list

import com.f0x1d.logfox.feature.logging.api.model.LogLevel

import com.f0x1d.logfox.feature.filters.api.model.UserFilter
import com.f0x1d.logfox.feature.logging.presentation.list.model.LogLineItem

internal data class LogsViewState(
    val logs: List<LogLineItem>,
    val paused: Boolean,
    val query: String?,
    val searchMode: LogSearchMode,
    val levelFilters: Set<LogLevel>,
    val crashOnly: Boolean,
    val secretsOnly: Boolean,
    val keepScreenOn: Boolean,
    val filters: List<UserFilter>,
    /**
     * "Selection mode is on": the state holds a selection, whether or not the current
     * query/filters leave any of the selected rows visible.
     *
     * This used to be `selectedCount > 0`, which made a selection that the active filter hides
     * completely (select all + a level chip that matches nothing) invisible *and* dropped the
     * back-press callback that clears it: the selection stayed in the state while nothing on
     * screen showed it and leaving the screen was the only way out.
     */
    val selecting: Boolean,
    /** How many of the rendered rows are selected (may be 0 while [selecting]). */
    val selectedCount: Int,
    val resumeLoggingWithBottomTouch: Boolean,
    /**
     * Buffer session counter ([LogsState.appendedTotal]) this view state was built from.
     *
     * It has to travel *with* the mapped rows: the "N new lines" chip is computed from it, and
     * when every appended line is filtered out the rows do not change at all. Without this
     * field the mapped state was equal to the previous one, `stateIn` swallowed it and render()
     * never ran - so the chip stayed on its old count for as long as the filter hid new lines.
     */
    val appendedTotal: Long = 0L,
    /** Generation of the buffer session this view state was built from. */
    val sessionGeneration: Long = 0L,
)
