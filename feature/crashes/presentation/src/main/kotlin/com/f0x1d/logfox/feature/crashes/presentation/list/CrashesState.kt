package com.f0x1d.logfox.feature.crashes.presentation.list

import com.f0x1d.logfox.feature.crashes.api.model.AppCrashesCount
import com.f0x1d.logfox.feature.preferences.api.CrashesSort

internal data class CrashesState(
    val crashes: List<AppCrashesCount>,
    val searchedCrashes: List<AppCrashesCount>,
    val currentSort: CrashesSort,
    val sortInReversedOrder: Boolean,
    val query: String?,

    /**
     * False until the first snapshot arrives. Without it the screen showed "no crashes yet"
     * for the frames between the store being created and the database answering, so an app with
     * hundreds of crashes opened on an empty-state placeholder.
     */
    val loaded: Boolean = false,

    /**
     * True while the next page of the crash list is on its way: a second request for the same
     * page must not widen the read window twice. Cleared by [CrashesCommand.CrashesLoaded], which
     * arrives for every database change as well.
     */
    val loadingMore: Boolean = false,

    /**
     * True while the database answered with rows past the loaded window: the list can still
     * grow, and the end of the list asks for another page.
     */
    val hasMore: Boolean = false,

    /** [loadingMore] of the search results. */
    val searchedLoadingMore: Boolean = false,

    /** [hasMore] of the search results. */
    val searchedHasMore: Boolean = false,

    /**
     * Same meaning as [loaded] for the search results: false from the keystroke that changed the
     * query until the database answered it, so the search panel did not flash "no crashes" for
     * every query that happens to match nothing.
     */
    val searchedLoaded: Boolean = false,
) {

    companion object {
        /**
         * Rows (packages, for the crash list) read per page.
         *
         * Twenty is what fills a screen twice over on a phone, so the first frame reads one page
         * and the user usually never reaches the end of it.
         */
        const val PAGE_SIZE = 20
    }
}
