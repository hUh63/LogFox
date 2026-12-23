package com.f0x1d.logfox.feature.crashes.presentation.list

import com.f0x1d.logfox.core.tea.ViewStateMapper
import com.f0x1d.logfox.feature.crashes.api.model.AppCrashesCount
import com.f0x1d.logfox.feature.crashes.presentation.common.model.AppCrashesCountItem
import com.f0x1d.logfox.feature.crashes.presentation.common.model.toPresentationModel
import com.f0x1d.logfox.feature.datetime.api.DateTimeFormatter
import javax.inject.Inject

internal class CrashesViewStateMapper @Inject constructor(
    private val dateTimeFormatter: DateTimeFormatter,
) : ViewStateMapper<CrashesState, CrashesViewState> {

    /**
     * Formatted date per crash timestamp, valid for [cachedFormatKey].
     *
     * Every map re-formats both lists (state.crashes and the searched copy), so a search
     * keystroke did N x 2 date + time formats with a preference read each. Invalidated when the
     * date/time format settings change.
     */
    private val dateCache = HashMap<Long, String>()
    private var cachedFormatKey: String? = null

    // Presentation lists are rebuilt only when their source list instance or the format changes:
    // every search keystroke used to create 2N objects and submit both lists again
    private var cachedCrashesSource: List<AppCrashesCount>? = null
    private var cachedCrashes: List<AppCrashesCountItem>? = null
    private var cachedSearchedSource: List<AppCrashesCount>? = null
    private var cachedSearched: List<AppCrashesCountItem>? = null

    override fun map(state: CrashesState): CrashesViewState {
        val formatKey = dateTimeFormatter.formatKey
        val formatChanged = formatKey != cachedFormatKey

        if (formatChanged || dateCache.size > MAX_CACHED_DATES) {
            cachedFormatKey = formatKey
            dateCache.clear()
        }

        if (formatChanged || cachedCrashesSource !== state.crashes) {
            cachedCrashesSource = state.crashes
            cachedCrashes = state.crashes.map { it.toPresentationModel(it.formattedDate()) }
        }

        if (formatChanged || cachedSearchedSource !== state.searchedCrashes) {
            cachedSearchedSource = state.searchedCrashes
            cachedSearched = state.searchedCrashes.map { it.toPresentationModel(it.formattedDate()) }
        }

        return CrashesViewState(
            crashes = cachedCrashes.orEmpty(),
            searchedCrashes = cachedSearched.orEmpty(),
            currentSort = state.currentSort,
            sortInReversedOrder = state.sortInReversedOrder,
            query = state.query,
            loaded = state.loaded,
            // Paging flags are scalars: they cost nothing to pass through, and the list caches
            // above stay valid for them (a new page is a new source list, which invalidates it)
            hasMore = state.hasMore,
            loadingMore = state.loadingMore,
            searchedHasMore = state.searchedHasMore,
            searchedLoadingMore = state.searchedLoadingMore,
            searchedLoaded = state.searchedLoaded,
        )
    }

    private fun AppCrashesCount.formattedDate(): String =
        dateCache.getOrPut(lastCrash.dateAndTime) {
            "${dateTimeFormatter.formatDate(lastCrash.dateAndTime)} ${dateTimeFormatter.formatTime(lastCrash.dateAndTime)}"
        }

    private companion object {
        const val MAX_CACHED_DATES = 2_000
    }
}
