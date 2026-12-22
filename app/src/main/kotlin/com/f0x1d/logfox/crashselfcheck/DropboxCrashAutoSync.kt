package com.f0x1d.logfox.crashselfcheck

import android.content.Context
import androidx.preference.PreferenceManager
import com.f0x1d.logfox.feature.crashes.api.domain.SyncDropboxCrashesUseCase
import com.f0x1d.logfox.feature.crashes.api.model.DropboxSyncResult
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The "pull the dropbox on start-up" half of the dropbox import.
 *
 * Off by default: the switch `pref_dropbox_crash_sync` lives in the default SharedPreferences
 * (the same file every other LogFox setting uses) and is read directly here, so nothing of this
 * feature has to be added to `feature/preferences` for the import to work. A switch added there
 * only has to use exactly that key.
 *
 * A start-up run is best effort: no terminal permission, a dead ADB link or a device that holds
 * no dropbox entries are all normal, so [runIfEnabled] never throws - it returns `null` both
 * when the switch is off and when the run failed.
 */
@Singleton
class DropboxCrashAutoSync @Inject constructor(
    @ApplicationContext private val context: Context,
    private val syncDropboxCrashesUseCase: SyncDropboxCrashesUseCase,
) {

    /** @return the result of the run, or `null` when the switch is off or the run failed. */
    suspend fun runIfEnabled(): DropboxSyncResult? {
        val enabled = runCatching {
            PreferenceManager.getDefaultSharedPreferences(context)
                .getBoolean(PREF_DROPBOX_CRASH_SYNC, false)
        }.getOrDefault(false)

        if (!enabled) return null

        return try {
            syncDropboxCrashesUseCase()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (throwable: Throwable) {
            Timber.w(throwable, "Dropbox crash auto sync failed")

            null
        }
    }

    companion object {
        /** Key of the "sync the system dropbox on start-up" switch. */
        const val PREF_DROPBOX_CRASH_SYNC = "pref_dropbox_crash_sync"
    }
}
