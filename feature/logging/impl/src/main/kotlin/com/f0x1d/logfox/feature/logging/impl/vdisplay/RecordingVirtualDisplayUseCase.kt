package com.f0x1d.logfox.feature.logging.impl.vdisplay

import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayAction
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayRecorder
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayUseCase
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Records every successful step on top of the real use case.
 *
 * Recording is a decorator instead of a flag checked by each caller: the preview dialog, the
 * MCP tool and any future caller drive the display through the same interface, so a step can
 * never run without being offered to the recorder. Steps that failed are not recorded - a
 * replay should repeat what worked, not what was rejected by the shell.
 */
@Singleton
internal class RecordingVirtualDisplayUseCase @Inject constructor(
    private val delegate: VirtualDisplayUseCaseImpl,
    private val recorder: VirtualDisplayRecorder,
) : VirtualDisplayUseCase by delegate {

    override suspend fun tap(x: Int, y: Int): Boolean = delegate.tap(x, y).also { tapped ->
        if (tapped) recorder.append(VirtualDisplayAction.Tap(x, y))
    }

    override suspend fun swipe(
        fromX: Int,
        fromY: Int,
        toX: Int,
        toY: Int,
        durationMs: Int,
    ): Boolean = delegate.swipe(fromX, fromY, toX, toY, durationMs).also { swiped ->
        if (swiped) {
            recorder.append(
                VirtualDisplayAction.Swipe(fromX, fromY, toX, toY, durationMs),
            )
        }
    }

    override suspend fun perform(actions: List<VirtualDisplayAction>): Boolean =
        performDetailed(actions).ok

    override suspend fun performDetailed(
        actions: List<VirtualDisplayAction>,
    ): VirtualDisplayUseCase.PerformResult {
        val result = delegate.performDetailed(actions)

        // A script is a step list too: recording it keeps "record what I just did" honest when
        // the user pasted a script instead of tapping
        if (result.ok) actions.forEach(recorder::append)

        return result
    }
}
