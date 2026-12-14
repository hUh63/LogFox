package com.f0x1d.logfox.feature.logging.impl.vdisplay

import com.f0x1d.logfox.feature.logging.api.domain.PlayVirtualDisplayRecordingUseCase
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayRecorder
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayUseCase
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import javax.inject.Inject
import kotlin.coroutines.coroutineContext

internal class PlayVirtualDisplayRecordingUseCaseImpl @Inject constructor(
    private val recorder: VirtualDisplayRecorder,
    private val virtualDisplayUseCase: VirtualDisplayUseCase,
) : PlayVirtualDisplayRecordingUseCase {

    override suspend fun invoke(
        id: String,
        speed: Float,
        repeat: Int,
        intervalMs: Long,
    ): Boolean {
        val recording = recorder.get(id) ?: return false

        if (recording.actions.isEmpty()) return false

        val actions = recording.atSpeed(speed)
        val rounds = repeat.coerceIn(1, MAX_REPEAT)
        val gap = intervalMs.coerceIn(0L, MAX_INTERVAL_MS)

        // Capture is suspended for the whole run: replaying while a recording is in progress
        // must not append the replayed steps to it
        return recorder.withoutCapture {
            // A while loop rather than repeat(): the parameter is called repeat and would
            // shadow the stdlib function
            var round = 0

            while (round < rounds) {
                coroutineContext.ensureActive()

                if (round > 0 && gap > 0) delay(gap)

                if (!virtualDisplayUseCase.perform(actions)) return@withoutCapture false

                round++
            }

            true
        }
    }

    private companion object {
        /**
         * Upper bound so a mistyped repeat cannot pin the display for hours. A poll loop is
         * driven by the caller anyway; this is one call.
         */
        const val MAX_REPEAT = 100

        const val MAX_INTERVAL_MS = 10 * 60 * 1000L
    }
}
