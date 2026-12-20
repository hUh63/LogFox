package com.f0x1d.logfox.feature.crashes.api.domain

import com.f0x1d.logfox.feature.logging.api.model.LogLine

/**
 * Runs crash detection over a batch of *historical* log lines (the logcat `crash` buffer, a
 * survival-sink gap) instead of the live stream.
 *
 * The crashes found are stored like any other crash, but without a logcat dump and without a
 * notification: they did not happen just now.
 */
interface BackfillCrashesUseCase {
    suspend operator fun invoke(lines: List<LogLine>)
}
