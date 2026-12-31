package com.f0x1d.logfox.feature.logging.presentation.list

import com.f0x1d.logfox.feature.logging.api.model.LogLevel

/**
 * The level filter model.
 *
 * `levelFilters` is the exact set of level chips the user has selected: a line is shown only
 * when its level is in the set. An empty set therefore means "no level selected" (the list is
 * empty on purpose), while "every level selected" is the ordinary, unfiltered state.
 *
 * The three preset chips ("all levels", "errors and above", "only crashes & errors") are
 * shortcuts over this set, never an independent state of their own:
 *
 *  - "all levels" is checked exactly when every level is selected (and crash-focus is off),
 *  - "errors and above" is checked when the set is exactly [ERRORS] (and crash-focus is off),
 *  - "only crashes & errors" is checked when the set is exactly [ERRORS] *and* crash-focus is on.
 *
 * They are disjoint by construction, so at most one of them is ever highlighted, and tapping a
 * highlighted one clears the levels it stands for.
 */
internal object LogLevelPresets {

    /** Every level: the default, unfiltered state. */
    val ALL: Set<LogLevel> = LogLevel.entries.toSet()

    /** "Errors and above" - what a crash/warning report is about. */
    val ERRORS: Set<LogLevel> = setOf(LogLevel.ERROR, LogLevel.FATAL, LogLevel.SILENT)

    fun isAll(levels: Set<LogLevel>): Boolean = levels.size == ALL.size && levels.containsAll(ALL)

    fun isErrors(levels: Set<LogLevel>): Boolean = levels == ERRORS
}
