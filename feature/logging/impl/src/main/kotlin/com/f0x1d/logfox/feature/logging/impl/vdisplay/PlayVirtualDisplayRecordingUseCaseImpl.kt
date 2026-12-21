package com.f0x1d.logfox.feature.logging.impl.vdisplay

import com.f0x1d.logfox.feature.logging.api.domain.PlayVirtualDisplayRecordingUseCase
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayAction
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

        // One perform() call only honours a bounded amount of waiting (the executor's
        // MAX_SCRIPT_WAIT_MS, because the waits run while the input lock is held) and used to
        // drop every step left after that budget: the recorder stores up to 30 s per gap, so a
        // recording of a handful of taps already summed to more than one call could take, and
        // the rest of the round silently vanished while the replay reported a failure that said
        // nothing about it. The script is sliced on wait boundaries instead: every batch fits
        // the budget, the batches still run in order, and the lock is free between them.
        val chunks = splitByWaitBudget(actions, CHUNK_WAIT_BUDGET_MS)

        // Capture is suspended for the whole run: replaying while a recording is in progress
        // must not append the replayed steps to it
        return recorder.withoutCapture {
            // A while loop rather than repeat(): the parameter is called repeat and would
            // shadow the stdlib function
            var round = 0

            while (round < rounds) {
                coroutineContext.ensureActive()

                if (round > 0 && gap > 0) delay(gap)

                // One round must not pin the display forever either: the whole round (all its
                // batches) runs under one deadline, and a batch that fails ends the round. The
                // timeout returns null, which is reported as a failed replay instead of being
                // taken for a successful round.
                val completed = withTimeoutOrNull(MAX_ROUND_MS) {
                    var allRan = true

                    for (chunk in chunks) {
                        // Stopped/cancelled between batches: do not start the next one
                        coroutineContext.ensureActive()

                        val result = virtualDisplayUseCase.performDetailed(chunk)

                        if (!result.ok) {
                            Timber.w(
                                "Replay batch of %d step(s) failed: %s",
                                chunk.size,
                                result.reason ?: "unknown reason",
                            )

                            allRan = false

                            break
                        }

                        if (result.waitBudgetExhausted) {
                            // Should not happen (the batches are cut to fit the budget); a round
                            // that lost steps must never be reported as played
                            Timber.w("Replay batch exhausted the wait budget, aborting the round")

                            allRan = false

                            break
                        }
                    }

                    allRan
                }

                if (completed != true) {
                    if (completed == null) {
                        Timber.w("Replay round did not finish within %d ms, aborting", MAX_ROUND_MS)
                    }

                    return@withoutCapture false
                }

                round++
            }

            true
        }
    }

    /**
     * Slices [actions] into batches whose `wait` steps add up to at most [budgetMs].
     *
     * A wait is counted with the same cap the executor applies to one step, so the estimate
     * matches what a batch really sleeps. Steps that are not waits never split a batch on their
     * own: the executor already cuts long sequences of them into batches that fit one privileged
     * call.
     */
    private fun splitByWaitBudget(
        actions: List<VirtualDisplayAction>,
        budgetMs: Long,
    ): List<List<VirtualDisplayAction>> {
        val chunks = ArrayList<List<VirtualDisplayAction>>()
        var current = ArrayList<VirtualDisplayAction>()
        var waitMs = 0L

        actions.forEach { action ->
            if (action is VirtualDisplayAction.Wait) {
                val cost = action.millis.coerceIn(0L, VirtualDisplayUseCase.MAX_WAIT_STEP_MS)

                if (current.isNotEmpty() && waitMs + cost > budgetMs) {
                    chunks.add(current)
                    current = ArrayList()
                    waitMs = 0L
                }

                waitMs += cost
            }

            current.add(action)
        }

        if (current.isNotEmpty()) chunks.add(current)

        return chunks
    }

    private companion object {
        /**
         * Upper bound so a mistyped repeat cannot pin the display for hours. A poll loop is
         * driven by the caller anyway; this is one call.
         */
        const val MAX_REPEAT = 100

        const val MAX_INTERVAL_MS = 10 * 60 * 1000L

        /**
         * Wait budget of one replay batch. The executor caps a single perform() call at
         * `VirtualDisplayUseCaseImpl.MAX_SCRIPT_WAIT_MS` (60 s); the batches stay below it so no
         * step is ever dropped for the budget.
         */
        const val CHUNK_WAIT_BUDGET_MS = 50_000L

        /**
         * Longest one round may take, all its batches included. perform() already caps its own
         * waits per call, but a recording whose gaps and steps add up could keep a round running
         * for many minutes while the caller waits for an answer.
         */
        const val MAX_ROUND_MS = 180_000L
    }
}
