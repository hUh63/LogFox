package com.f0x1d.logfox.feature.crashes.presentation.appcrashes

import com.f0x1d.logfox.feature.crashes.api.model.AppCrashesCount

internal data class AppCrashesState(
    val packageName: String,
    val appName: String?,
    val crashes: List<AppCrashesCount>,

    /** False until the first snapshot arrives, so the empty state is not shown while loading. */
    val loaded: Boolean = false,

    /**
     * True while the next page of this package's crashes is on its way: a second request for
     * the same page must not widen the read window twice. Cleared by
     * [AppCrashesCommand.CrashesLoaded], which arrives for every database change as well.
     */
    val loadingMore: Boolean = false,

    /**
     * True while the database answered with rows past the loaded window: the list can still
     * grow, and the end of the list asks for another page.
     */
    val hasMore: Boolean = false,
) {

    companion object {
        /**
         * Rows read per page. Same window growth as the crash list
         * ([com.f0x1d.logfox.feature.crashes.presentation.list.CrashesState.PAGE_SIZE]): one
         * page fills a phone screen twice over, so most visits never ask for a second one.
         */
        const val PAGE_SIZE = 20
    }
}
