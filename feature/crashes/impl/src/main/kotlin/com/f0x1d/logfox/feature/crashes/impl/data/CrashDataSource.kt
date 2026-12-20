package com.f0x1d.logfox.feature.crashes.impl.data

import com.f0x1d.logfox.feature.logging.api.model.LogLine

internal interface CrashDataSource {
    /**
     * Feeds one log line to the detector.
     *
     * [backfill] marks a line that comes from history (the `crash` buffer, the survival log
     * sink) instead of the live stream: it is not the moment a crash happened, so the crash
     * must be stored without grabbing a log dump or firing a notification.
     */
    suspend fun process(line: LogLine, backfill: Boolean = false)

    /**
     * Emits the crash that is currently being collected if its collection window has passed
     * without any further lines. Without it a crash followed by silence was never stored.
     */
    suspend fun flushPending(force: Boolean = false)
}
