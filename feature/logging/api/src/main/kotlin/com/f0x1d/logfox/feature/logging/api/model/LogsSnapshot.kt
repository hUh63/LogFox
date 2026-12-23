package com.f0x1d.logfox.feature.logging.api.model

/**
 * A buffer snapshot carrying the generation of the collecting session it came from.
 *
 * [sessionGeneration] increases on every buffer clear. It is a reliable session-switch signal
 * even when `clear()` is immediately followed by a fast refill between two UI ticks: in that
 * case the snapshot is already non-empty, `appendedTotal` has climbed again, and the ids can
 * be back in the old range, so id/counter heuristics alone miss the restart.
 */
interface LogsSnapshot {
    val sessionGeneration: Long
}
