package com.f0x1d.logfox.feature.crashes.impl.data

import com.f0x1d.logfox.feature.crashes.api.model.AppCrash
import com.f0x1d.logfox.feature.logging.api.model.LogLine

internal interface CrashCollectorDataSource {
    /**
     * Stores [appCrash] with its [logLines].
     *
     * [backfill] marks a crash that is reconstructed from history (the logcat `crash` buffer
     * or the survival log sink) rather than detected live: the whole buffered logcat dump and
     * the notification belong to a crash that just happened, so both are skipped.
     */
    suspend fun collectCrash(appCrash: AppCrash, logLines: List<LogLine>, backfill: Boolean = false)
}
