package com.f0x1d.logfox.feature.logging.api.domain

/**
 * Total number of lines appended to the log buffer in this collecting session.
 *
 * The counter is monotonic and only restarts when the buffer is cleared (or the process), so the
 * difference between two samples is an exact "how many lines arrived since then" - also while the
 * buffer is at its limit and drops old lines. Cheap enough to call on every refresh tick (O(1)).
 */
interface GetLogsAppendedTotalUseCase {
    suspend operator fun invoke(): Long
}
