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
 */
interface GetLogsLevelFiltersUseCase {
    operator fun invoke(): Set<String>
}
