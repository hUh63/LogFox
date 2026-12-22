package com.f0x1d.logfox.feature.crashes.presentation.list

import com.f0x1d.logfox.feature.crashes.api.model.AppCrashesCount
import com.f0x1d.logfox.feature.preferences.api.CrashesSort

internal sealed interface CrashesCommand {
    data object Load : CrashesCommand

    data class CrashesLoaded(
        val crashes: List<AppCrashesCount>,
        val sortType: CrashesSort,
        val sortInReversedOrder: Boolean,
        /** The database answered with rows past the window that was just read. */
        val hasMore: Boolean,
    ) : CrashesCommand

    /** The crash list was scrolled to its end: the next page of the read window is wanted. */
    data object LoadMoreCrashes : CrashesCommand

    data class SearchedCrashesLoaded(
        val searchedCrashes: List<AppCrashesCount>,
        /** The database answered with rows past the window that was just read. */
        val hasMore: Boolean,
    ) : CrashesCommand

    /** The search results were scrolled to their end. */
    data object LoadMoreSearchedCrashes : CrashesCommand

    data class UpdateQuery(val query: String) : CrashesCommand

    data class UpdateSort(val sortType: CrashesSort, val sortInReversedOrder: Boolean) : CrashesCommand

    data class DeleteCrashesByPackageName(val packageName: String) : CrashesCommand

    data class DeleteCrash(val crashId: Long) : CrashesCommand

    data object ClearCrashes : CrashesCommand

    /** Pull the crashes the system kept in its dropbox into the crash list. */
    data object SyncDropbox : CrashesCommand

    /** A one-shot message for the user (the result of the dropbox import). */
    data class ShowMessage(val text: String) : CrashesCommand

    data class CheckAppDisabled(val packageName: String, val disabled: Boolean? = null) : CrashesCommand

    // Navigation commands
    data class CrashClicked(val crashId: Long, val count: Int, val packageName: String, val appName: String?) : CrashesCommand
    data class SearchedCrashClicked(val crashId: Long) : CrashesCommand
    data object OpenBlacklist : CrashesCommand
}
