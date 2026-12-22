package com.f0x1d.logfox.feature.crashes.impl.data

import com.f0x1d.logfox.feature.crashes.api.model.AppCrash
import com.f0x1d.logfox.feature.logging.api.model.LogLine

internal interface CrashCollectorDataSource {
    /**
     * Stores [appCrash] with its [logLines].
     *
     * [backfill] marks a crash that is reconstructed from history (the logcat `crash` buffer,
     * the survival log sink or the system dropbox) rather than detected live: the whole
     * buffered logcat dump belongs to a crash that just happened, so it is skipped - writing it
     * next to every historical crash would be tens of megabytes of a log that is not the one
     * the crash happened in.
     *
     * [notify] controls the user-visible notification. It defaults to `!backfill` because a
     * backfilled crash is usually days old and notifying about it on every collection start
     * would be an alarm for something that already happened while nobody was looking. A crash
     * imported from the system dropbox is history too (`backfill = true`) but the user has
     * just asked for it explicitly, so that caller passes `notify = true`.
     */
    suspend fun collectCrash(
        appCrash: AppCrash,
        logLines: List<LogLine>,
        backfill: Boolean = false,
        notify: Boolean = !backfill,
    )
}
