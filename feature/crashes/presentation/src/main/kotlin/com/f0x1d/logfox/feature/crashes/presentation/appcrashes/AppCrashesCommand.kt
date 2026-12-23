package com.f0x1d.logfox.feature.crashes.presentation.appcrashes

import com.f0x1d.logfox.feature.crashes.api.model.AppCrashesCount

internal sealed interface AppCrashesCommand {
    data class CrashesLoaded(
        val crashes: List<AppCrashesCount>,
        /** The database answered with rows past the window that was just read. */
        val hasMore: Boolean,
    ) : AppCrashesCommand

    /** The list was scrolled to its end: the next page of the read window is wanted. */
    data object LoadMore : AppCrashesCommand

    data class DeleteCrash(val crashId: Long) : AppCrashesCommand

    data class CrashClicked(val crashId: Long) : AppCrashesCommand
}
