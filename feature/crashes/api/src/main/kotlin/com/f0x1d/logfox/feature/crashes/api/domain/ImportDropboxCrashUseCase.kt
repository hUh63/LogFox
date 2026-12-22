package com.f0x1d.logfox.feature.crashes.api.domain

import com.f0x1d.logfox.feature.crashes.api.model.CrashType
import com.f0x1d.logfox.feature.crashes.api.model.DropboxImportOutcome

/**
 * Stores one crash that LogFox did **not** detect from logcat (the system dropbox keeps the
 * crashes of the last days, including the ones that happened while the collector was stopped).
 *
 * The implementation must go through the normal crash pipeline - the same insert, the same
 * file layout, the same notification - so an imported crash is indistinguishable from a
 * detected one. Nothing here knows about `dumpsys`, a terminal or dropbox text: reading and
 * parsing live outside this module.
 */
interface ImportDropboxCrashUseCase {
    /**
     * @param packageName package the crash belongs to. Blank / `unknown` is skipped.
     * @param crashType mapped crash type (dropbox `data_app_crash` -> JAVA, `data_app_anr` -> ANR, ...)
     * @param dateAndTime epoch milliseconds, taken from the dropbox entry header
     * @param crashLog the crash text (exception + stack trace) stored as the crash's log
     */
    suspend operator fun invoke(
        packageName: String,
        crashType: CrashType,
        dateAndTime: Long,
        crashLog: String,
    ): DropboxImportOutcome
}
