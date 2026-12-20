package com.f0x1d.logfox.feature.crashes.api.data

import com.f0x1d.logfox.feature.logging.api.model.LogLine

interface CrashDetectingRepository {
    suspend fun processLogLine(line: LogLine)

    /**
     * Feeds a batch of log lines that is *history* rather than a live stream (the logcat
     * `crash` buffer, the survival log sink) through the same detectors.
     *
     * Lines are processed in order and every block still open at the end is closed, because
     * a batch has no following line to close its last crash. The crashes found are stored
     * without a log dump and without a notification.
     */
    suspend fun backfill(lines: List<LogLine>)

    /** Completes crash collections that timed out (a crash followed by silence). */
    suspend fun flushPending(force: Boolean = false)
}
