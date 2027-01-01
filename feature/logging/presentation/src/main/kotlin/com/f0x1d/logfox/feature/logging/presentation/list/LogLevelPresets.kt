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
 * never an independent state of their own, and this chip row is the only place the level filter
 * is shown or changed:
 *
 *  - "all levels" is checked exactly when every level is selected,
 *  - "errors and above" is checked exactly when the selection is [ERRORS] (E/F/S).
 *
 * There used to be a third preset chip ("only crashes & errors") and later an overflow-menu
 * checkbox for the same wording: both overlapped the "errors and above" chip (they selected the
 * very same E/F/S levels) and one of them could be checked while the chips showed something
 * else. They are gone - one concept, one control, one source of truth.
 */
internal object LogLevelPresets {

    /** Every level: the default, unfiltered state. */
    val ALL: Set<LogLevel> = LogLevel.entries.toSet()

    /** "Errors and above" - what a crash/warning report is about. */
    val ERRORS: Set<LogLevel> = setOf(LogLevel.ERROR, LogLevel.FATAL, LogLevel.SILENT)

    fun isAll(levels: Set<LogLevel>): Boolean = levels.size == ALL.size && levels.containsAll(ALL)

    fun isErrors(levels: Set<LogLevel>): Boolean = levels == ERRORS
}
