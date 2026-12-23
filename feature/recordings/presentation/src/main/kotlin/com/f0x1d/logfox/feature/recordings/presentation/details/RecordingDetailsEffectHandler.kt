package com.f0x1d.logfox.feature.recordings.presentation.details

import com.f0x1d.logfox.core.tea.EffectHandler
import com.f0x1d.logfox.feature.datetime.api.DateTimeFormatter
import com.f0x1d.logfox.feature.preferences.api.domain.service.GetLogFileExtensionUseCase
import com.f0x1d.logfox.feature.recordings.api.domain.ExportRecordingFileUseCase
import com.f0x1d.logfox.feature.recordings.api.domain.ExportRecordingZipUseCase
import com.f0x1d.logfox.feature.recordings.api.domain.GetRecordingByIdFlowUseCase
import com.f0x1d.logfox.feature.recordings.api.domain.UpdateRecordingTitleUseCase
import com.f0x1d.logfox.feature.recordings.presentation.di.RecordingId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.withContext
import javax.inject.Inject

internal class RecordingDetailsEffectHandler @Inject constructor(
    @RecordingId private val recordingId: Long,
    private val getRecordingByIdFlowUseCase: GetRecordingByIdFlowUseCase,
    private val updateRecordingTitleUseCase: UpdateRecordingTitleUseCase,
    private val exportRecordingFileUseCase: ExportRecordingFileUseCase,
    private val exportRecordingZipUseCase: ExportRecordingZipUseCase,
    private val dateTimeFormatter: DateTimeFormatter,
    private val getLogFileExtensionUseCase: GetLogFileExtensionUseCase,
) : EffectHandler<RecordingDetailsSideEffect, RecordingDetailsCommand> {
    @Volatile
    private var titleDebounceJob: Job? = null

    override suspend fun handle(
        effect: RecordingDetailsSideEffect,
        onCommand: suspend (RecordingDetailsCommand) -> Unit,
    ) {
        when (effect) {
            is RecordingDetailsSideEffect.LoadRecording -> {
                getRecordingByIdFlowUseCase(recordingId)
                    .distinctUntilChanged()
                    .take(1)
                    .collect { recording ->
                        onCommand(RecordingDetailsCommand.RecordingLoaded(recording))
                    }
            }

            is RecordingDetailsSideEffect.PrepareFileExport -> {
                val recording = getRecordingByIdFlowUseCase(recordingId).firstOrNull()
                    ?: return
                val filename = "${dateTimeFormatter.formatForExport(recording.dateAndTime)}.${getLogFileExtensionUseCase()}"
                onCommand(RecordingDetailsCommand.FileExportPickerReady(filename))
            }

            is RecordingDetailsSideEffect.PrepareZipExport -> {
                val recording = getRecordingByIdFlowUseCase(recordingId).firstOrNull()
                    ?: return
                val filename = "${dateTimeFormatter.formatForExport(recording.dateAndTime)}.zip"
                onCommand(RecordingDetailsCommand.ZipExportPickerReady(filename))
            }

            is RecordingDetailsSideEffect.PrepareView -> {
                val recording = getRecordingByIdFlowUseCase(recordingId).firstOrNull()
                    ?: return
                onCommand(RecordingDetailsCommand.ViewFileReady(recording.file))
            }

            is RecordingDetailsSideEffect.PrepareShare -> {
                val recording = getRecordingByIdFlowUseCase(recordingId).firstOrNull()
                    ?: return
                onCommand(RecordingDetailsCommand.ShareFileReady(recording.file))
            }

            is RecordingDetailsSideEffect.ExportFile -> {
                val result = exportRecordingFileUseCase(recordingId, effect.uri)
                onCommand(
                    if (result.isFailure) RecordingDetailsCommand.ExportFailed else RecordingDetailsCommand.ExportSucceeded,
                )
            }

            is RecordingDetailsSideEffect.ExportZipFile -> {
                val result = exportRecordingZipUseCase(recordingId, effect.uri)
                onCommand(
                    if (result.isFailure) RecordingDetailsCommand.ExportFailed else RecordingDetailsCommand.ExportSucceeded,
                )
            }

            is RecordingDetailsSideEffect.UpdateTitle -> {
                // One cancellable debounce job instead of N serial NonCancellable 300ms waits:
                // typing 30 characters used to queue 30 writes lasting 9s after the last key,
                // and closing the screen could not cancel any of them.
                titleDebounceJob?.cancel()

                val debounceJob = Job()
                titleDebounceJob = debounceJob

                try {
                    withContext(debounceJob) {
                        delay(TITLE_UPDATE_DEBOUNCE_MS)

                        // Only the final database write is NonCancellable: the debounce delay
                        // itself is cancelled by the next keystroke or by closing the screen.
                        withContext(NonCancellable) {
                            updateRecordingTitleUseCase(effect.recordingId, effect.title)
                        }
                    }
                } catch (cancellation: CancellationException) {
                    // Superseded by a newer keystroke; a cancelled store scope still propagates
                    if (titleDebounceJob === debounceJob) throw cancellation
                } finally {
                    if (titleDebounceJob === debounceJob) titleDebounceJob = null
                }
            }

            // UI side effects - handled by Fragment
            is RecordingDetailsSideEffect.LaunchFileExportPicker -> Unit
            is RecordingDetailsSideEffect.LaunchZipExportPicker -> Unit
            is RecordingDetailsSideEffect.ShareFile -> Unit
            is RecordingDetailsSideEffect.ViewFile -> Unit
            is RecordingDetailsSideEffect.ExportFailed -> Unit
            is RecordingDetailsSideEffect.ExportSucceeded -> Unit
        }
    }

    private companion object {
        const val TITLE_UPDATE_DEBOUNCE_MS = 300L
    }
}
