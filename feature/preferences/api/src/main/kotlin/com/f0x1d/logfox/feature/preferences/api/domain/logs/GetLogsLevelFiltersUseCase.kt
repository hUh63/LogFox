package com.f0x1d.logfox.feature.preferences.api.domain.logs

/**
 * The level chips the user had selected when they last left the log screen.
 *
 * Kept in preferences (not just in the view model) because the view model does not survive every
 * way the screen can be re-created - switching the logging backend can tear the activity down -
 * and losing the filter silently showed the user every level again.
 *
 * Values are [com.f0x1d.logfox.feature.logging.api.model.LogLevel] names; unknown names are
 * dropped by the caller, so a level removed in a future build cannot break the screen.
 *
 * The returned set is the exact selection: an empty set means "no level selected" (an explicit
 * state persisted as [NONE_TOKEN]), while a blank stored value - the default and what older
 * builds wrote for "no filter" - is read back as [ALL_LEVEL_NAMES].
 */
interface GetLogsLevelFiltersUseCase {
    operator fun invoke(): Set<String>

    companion object {
        /** Stored marker for an explicit empty selection. */
        const val NONE_TOKEN = "none"

        /** Every level name: what a blank (legacy, unfiltered) preference stands for. */
        val ALL_LEVEL_NAMES: Set<String> = setOf(
            "VERBOSE",
            "DEBUG",
            "INFO",
            "WARNING",
            "ERROR",
            "FATAL",
            "SILENT",
        )
    }
}
