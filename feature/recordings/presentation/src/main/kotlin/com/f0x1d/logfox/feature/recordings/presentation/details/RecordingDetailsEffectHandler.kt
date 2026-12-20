package com.f0x1d.logfox.feature.recordings.presentation.details

import com.f0x1d.logfox.core.tea.EffectHandler
import com.f0x1d.logfox.feature.datetime.api.DateTimeFormatter
import com.f0x1d.logfox.feature.preferences.api.domain.service.GetLogFileExtensionUseCase
import com.f0x1d.logfox.feature.recordings.api.domain.ExportRecordingFileUseCase
import com.f0x1d.logfox.feature.recordings.api.domain.ExportRecordingZipUseCase
import com.f0x1d.logfox.feature.recordings.api.domain.GetRecordingByIdFlowUseCase
import com.f0x1d.logfox.feature.recordings.api.domain.UpdateRecordingTitleUseCase
import com.f0x1d.logfox.feature.recordings.presentation.di.RecordingId
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
    private val titleUpdateMutex = Mutex()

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
                // Coalesce keystrokes: typing a 30-character title used to run 30 serial Room
                // writes. The newest title wins after a short delay.
                pendingTitle = effect.title
                pendingRecordingId = effect.recordingId

                // NonCancellable: closing the screen inside the debounce window cancelled the
                // store scope and dropped the last title edit without saving it
                withContext(NonCancellable) {
                    titleUpdateMutex.withLock {
                        delay(TITLE_UPDATE_DEBOUNCE_MS)

                        val title = pendingTitle
                        val id = pendingRecordingId

                        if (title != null && id != null) {
                            pendingTitle = null
                            pendingRecordingId = null
                            updateRecordingTitleUseCase(id, title)
                        }
                    }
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

    @Volatile
    private var pendingTitle: String? = null

    @Volatile
    private var pendingRecordingId: Long? = null

    private companion object {
        const val TITLE_UPDATE_DEBOUNCE_MS = 300L
    }
}
