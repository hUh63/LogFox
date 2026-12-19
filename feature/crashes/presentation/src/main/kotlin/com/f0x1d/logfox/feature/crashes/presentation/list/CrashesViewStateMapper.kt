package com.f0x1d.logfox.feature.crashes.presentation.list

import com.f0x1d.logfox.core.tea.ViewStateMapper
import com.f0x1d.logfox.feature.crashes.api.model.AppCrashesCount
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

    override fun map(state: CrashesState): CrashesViewState {
        val formatKey = dateTimeFormatter.formatKey

        if (formatKey != cachedFormatKey || dateCache.size > MAX_CACHED_DATES) {
            cachedFormatKey = formatKey
            dateCache.clear()
        }

        return CrashesViewState(
            crashes = state.crashes.map { it.toPresentationModel(it.formattedDate()) },
            searchedCrashes = state.searchedCrashes.map { it.toPresentationModel(it.formattedDate()) },
            currentSort = state.currentSort,
            sortInReversedOrder = state.sortInReversedOrder,
            query = state.query,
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
