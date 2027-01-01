package com.f0x1d.logfox.feature.logging.presentation.list

import com.f0x1d.logfox.feature.logging.api.model.LogLevel

/**
 * The level filter model.
 *
 * `levelFilters` is the exact set of level chips the user has selected: a line is shown only
 * when its level is in the set. An empty set therefore means "no level selected" (the list is
 * empty on purpose), while "every level selected" is the ordinary, unfiltered state.
 *
 * The two level preset chips ("all levels", "errors and above") are shortcuts over this set,
 * never an independent state of their own:
 *
 *  - "all levels" is checked exactly when every level is selected,
 *  - "errors and above" is checked when the set is exactly [ERRORS] (E/F/S).
 *
 * They are disjoint by construction and are the only level presets. "Only crashes & errors"
 * is a separate content-focus switch in the overflow menu: it does NOT select E/F/S and is
 * never shown as a level preset, so it stacks with any level set and keeps INFO/WARN crash
 * context lines visible when those levels are enabled.
 */
internal object LogLevelPresets {

    /** Every level: the default, unfiltered state. */
    val ALL: Set<LogLevel> = LogLevel.entries.toSet()

    /** "Errors and above" - what a crash/warning report is about. */
    val ERRORS: Set<LogLevel> = setOf(LogLevel.ERROR, LogLevel.FATAL, LogLevel.SILENT)

    fun isAll(levels: Set<LogLevel>): Boolean = levels.size == ALL.size && levels.containsAll(ALL)

    fun isErrors(levels: Set<LogLevel>): Boolean = levels == ERRORS
}
