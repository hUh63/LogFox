package com.f0x1d.logfox.feature.crashes.presentation.appcrashes

import com.f0x1d.logfox.core.tea.ViewStateMapper
import com.f0x1d.logfox.feature.crashes.api.model.AppCrashesCount
import com.f0x1d.logfox.feature.crashes.presentation.common.model.AppCrashesCountItem
import com.f0x1d.logfox.feature.crashes.presentation.common.model.toPresentationModel
import com.f0x1d.logfox.feature.datetime.api.DateTimeFormatter
import javax.inject.Inject

internal class AppCrashesViewStateMapper @Inject constructor(
    private val dateTimeFormatter: DateTimeFormatter,
) : ViewStateMapper<AppCrashesState, AppCrashesViewState> {

    /**
     * Formatted date per crash timestamp, valid for [cachedFormatKey].
     *
     * Every map re-formatted every row (a date and a time format, each of them reading the format
     * preference) although the rows only change when a crash is recorded or deleted - the same
     * work the crash list mapper used to do per emission.
     */
    private val dateCache = HashMap<Long, String>()
    private var cachedFormatKey: String? = null

    // Rebuilt only when the source list instance or the format changed: a render caused by
    // something else (the toolbar, the loading flag) used to allocate N new row objects
    private var cachedSource: List<AppCrashesCount>? = null
    private var cachedCrashes: List<AppCrashesCountItem>? = null

    override fun map(state: AppCrashesState): AppCrashesViewState {
        val formatKey = dateTimeFormatter.formatKey
        val formatChanged = formatKey != cachedFormatKey

        if (formatChanged || dateCache.size > MAX_CACHED_DATES) {
            cachedFormatKey = formatKey
            dateCache.clear()
        }

        if (formatChanged || cachedSource !== state.crashes) {
            cachedSource = state.crashes
            cachedCrashes = state.crashes.map { it.toPresentationModel(it.formattedDate()) }
        }

        return AppCrashesViewState(
            packageName = state.packageName,
            appName = state.appName,
            crashes = cachedCrashes.orEmpty(),
            loaded = state.loaded,
            // Scalars, not lists: they cost nothing to pass through and the list cache above
            // stays valid for them (a page grows the source list, which invalidates it)
            hasMore = state.hasMore,
            loadingMore = state.loadingMore,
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
