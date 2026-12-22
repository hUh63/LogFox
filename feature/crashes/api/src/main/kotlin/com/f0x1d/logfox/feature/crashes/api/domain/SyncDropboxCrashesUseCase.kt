package com.f0x1d.logfox.feature.crashes.api.domain

import com.f0x1d.logfox.feature.crashes.api.model.DropboxSyncResult

/**
 * Reads the crashes the *system* stored in its dropbox and imports them into the crash list.
 *
 * The implementation lives outside this feature: reading the dropbox needs a terminal
 * (Root / Shizuku / ADB), which only the app module may use. Everything this module offers is
 * the [ImportDropboxCrashUseCase] the implementation imports through.
 */
interface SyncDropboxCrashesUseCase {
    suspend operator fun invoke(): DropboxSyncResult
}
