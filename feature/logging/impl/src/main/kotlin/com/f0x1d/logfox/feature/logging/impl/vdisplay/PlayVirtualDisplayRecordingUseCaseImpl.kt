package com.f0x1d.logfox.feature.logging.impl.vdisplay

import com.f0x1d.logfox.feature.logging.api.domain.PlayVirtualDisplayRecordingUseCase
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayRecorder
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayUseCase
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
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

                // One round must not pin the display forever either: the waits inside
                // perform() are bounded per call, so a round can only run long through many
                // steps. The timeout returns null, which is reported as a failed replay
                // instead of being taken for a successful round.
                val performed = withTimeoutOrNull(MAX_ROUND_MS) {
                    virtualDisplayUseCase.perform(actions)
                }

                if (performed != true) {
                    if (performed == null) {
                        Timber.w("Replay round did not finish within %d ms, aborting", MAX_ROUND_MS)
                    }

                    return@withoutCapture false
                }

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

        /**
         * Longest one round may take. perform() already caps its own waits, but a recording with
         * hundreds of steps could still keep one round running for minutes while the caller
         * waits for an answer.
         */
        const val MAX_ROUND_MS = 120_000L
    }
}
