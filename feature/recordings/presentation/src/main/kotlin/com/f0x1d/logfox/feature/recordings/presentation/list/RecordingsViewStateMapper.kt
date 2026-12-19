package com.f0x1d.logfox.feature.recordings.presentation.list

import com.f0x1d.logfox.core.tea.ViewStateMapper
import com.f0x1d.logfox.feature.datetime.api.DateTimeFormatter
import com.f0x1d.logfox.feature.recordings.presentation.model.toPresentationModel
import javax.inject.Inject

internal class RecordingsViewStateMapper @Inject constructor(
    private val dateTimeFormatter: DateTimeFormatter,
) : ViewStateMapper<RecordingsState, RecordingsViewState> {

    /** Formatted date per recording timestamp, valid for [cachedFormatKey]. */
    private val dateCache = HashMap<Long, String>()
    private var cachedFormatKey: String? = null

    override fun map(state: RecordingsState): RecordingsViewState {
        val formatKey = dateTimeFormatter.formatKey

        if (formatKey != cachedFormatKey || dateCache.size > MAX_CACHED_DATES) {
            cachedFormatKey = formatKey
            dateCache.clear()
        }

        return RecordingsViewState(
            recordings = state.recordings.map { recording ->
                recording.toPresentationModel(
                    formattedDate = dateCache.getOrPut(recording.dateAndTime) {
                        "${dateTimeFormatter.formatDate(recording.dateAndTime)} ${dateTimeFormatter.formatTime(recording.dateAndTime)}"
                    },
                )
            },
            recordingState = state.recordingState,
        )
    }

    private companion object {
        const val MAX_CACHED_DATES = 2_000
    }
}
