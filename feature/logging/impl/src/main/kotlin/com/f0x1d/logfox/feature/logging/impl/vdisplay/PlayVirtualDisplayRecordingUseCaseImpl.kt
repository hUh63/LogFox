package com.f0x1d.logfox.feature.logging.impl.vdisplay

import com.f0x1d.logfox.feature.logging.api.domain.PlayVirtualDisplayRecordingUseCase
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayRecorder
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayUseCase
import javax.inject.Inject

internal class PlayVirtualDisplayRecordingUseCaseImpl @Inject constructor(
    private val recorder: VirtualDisplayRecorder,
    private val virtualDisplayUseCase: VirtualDisplayUseCase,
) : PlayVirtualDisplayRecordingUseCase {

    override suspend fun invoke(id: String, speed: Float): Boolean {
        val recording = recorder.get(id) ?: return false

        if (recording.actions.isEmpty()) return false

        // Capture is suspended for the duration: replaying while a recording is in progress
        // must not append the replayed steps to it
        return recorder.withoutCapture {
            virtualDisplayUseCase.perform(recording.atSpeed(speed))
        }
    }
}
