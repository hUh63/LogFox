package com.f0x1d.logfox.feature.logging.impl.vdisplay

import com.f0x1d.logfox.feature.logging.api.domain.PlayResult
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
    ): Boolean = play(id, speed, repeat, intervalMs).ok

    override suspend fun playDetailed(
        id: String,
        speed: Float,
        repeat: Int,
        intervalMs: Long,
    ): PlayResult = play(id, speed, repeat, intervalMs)

    private suspend fun play(
        id: String,
        speed: Float,
        repeat: Int,
        intervalMs: Long,
    ): PlayResult {
        val recording = recorder.get(id)
            ?: return PlayResult(ok = false, reason = UNKNOWN_RECORDING_REASON)

        if (recording.actions.isEmpty()) {
            return PlayResult(ok = false, reason = EMPTY_RECORDING_REASON)
        }

        // `atSpeed` clamps the speed to 0.25..8 and cuts a pause longer than the longest wait the
        // executor honours; both used to be silent (a pause clamped by the executor looked like a
        // faithful replay)
        val scaled = recording.scaleWaits(speed)

        if (scaled.actions.isEmpty()) return PlayResult(ok = false, reason = EMPTY_RECORDING_REASON)

        val actions = scaled.actions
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

        // The whole round used to have one flat 180 s deadline, so a recording longer than three
        // minutes could never be replayed in full - it was cut at 3 min and reported as "a round
        // failed". The deadline of a round now covers what the recording itself needs (its waits
        // plus the steps that spawn a process), and each single batch has its own, shorter one.
        // The sum of the batch deadlines is a floor as well: a recording sliced into many batches
        // would otherwise reach the round deadline while every batch of it was still well inside
        // its own budget (each batch carries BUDGET_SLACK_MS of slack)
        val roundBudgetMs = maxOf(
            MIN_ROUND_BUDGET_MS,
            chunks.sumOf { chunk -> chunkTimeoutMs(chunk) } + BUDGET_SLACK_MS,
            estimateRoundMs(actions) * BUDGET_FACTOR + BUDGET_SLACK_MS,
        )

        var playedRounds = 0
        var droppedWaitMs = scaled.droppedWaitMs
        var failure: PlayResult? = null

        // Capture is suspended for the whole run: replaying while a recording is in progress
        // must not append the replayed steps to it
        recorder.withoutCapture {
            // A while loop rather than repeat(): the parameter is called repeat and would
            // shadow the stdlib function
            var round = 0

            while (round < rounds) {
                coroutineContext.ensureActive()

                if (round > 0 && gap > 0) delay(gap)

                val completed = withTimeoutOrNull(roundBudgetMs) {
                    var roundFailure: PlayResult? = null
                    var roundDroppedWait = 0L

                    for (chunk in chunks) {
                        // Stopped/cancelled between batches: do not start the next one
                        coroutineContext.ensureActive()

                        // A batch gets its own deadline: the round budget is sized for the whole
                        // recording, but a single batch that hangs (a wedged `input`) must not
                        // eat it and wait for the rest
                        val result = withTimeoutOrNull(chunkTimeoutMs(chunk)) {
                            virtualDisplayUseCase.performDetailed(chunk)
                        }

                        if (result == null) {
                            Timber.w(
                                "Replay batch of %d step(s) did not finish in time, aborting the round",
                                chunk.size,
                            )

                            roundFailure = PlayResult(
                                ok = false,
                                rounds = round,
                                reason = BATCH_TIMEOUT_REASON,
                                timedOut = true,
                            )

                            break
                        }

                        roundDroppedWait += result.droppedWaitMs

                        if (!result.ok) {
                            Timber.w(
                                "Replay batch of %d step(s) failed: %s",
                                chunk.size,
                                result.reason ?: "unknown reason",
                            )

                            roundFailure = PlayResult(
                                ok = false,
                                rounds = round,
                                reason = result.reason ?: ROUND_FAILED_REASON,
                            )

                            break
                        }

                        if (result.waitBudgetExhausted) {
                            // Should not happen (the batches are cut to fit the budget); a round
                            // that lost steps must never be reported as played
                            Timber.w("Replay batch exhausted the wait budget, aborting the round")

                            roundFailure = PlayResult(
                                ok = false,
                                rounds = round,
                                reason = result.reason ?: WAIT_BUDGET_REASON,
                            )

                            break
                        }
                    }

                    roundDroppedWait to roundFailure
                }

                if (completed == null) {
                    Timber.w("Replay round did not finish within %d ms, aborting", roundBudgetMs)

                    failure = PlayResult(
                        ok = false,
                        rounds = playedRounds,
                        reason = ROUND_TIMEOUT_REASON,
                        timedOut = true,
                        droppedWaitMs = droppedWaitMs,
                    )

                    break
                }

                droppedWaitMs += completed.first

                val roundFailure = completed.second

                if (roundFailure != null) {
                    failure = roundFailure.copy(droppedWaitMs = droppedWaitMs)

                    break
                }

                round++
                playedRounds++
            }
        }

        return failure?.copy(rounds = playedRounds, droppedWaitMs = droppedWaitMs)
            ?: PlayResult(ok = true, rounds = playedRounds, droppedWaitMs = droppedWaitMs)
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

    /**
     * How long the steps of a round take: the pauses plus a rough cost per step that spawns a
     * process. The round deadline is sized from it (see [BUDGET_FACTOR] / [BUDGET_SLACK_MS]) so a
     * recording longer than the historical flat three minutes can be replayed in full.
     */
    private fun estimateRoundMs(actions: List<VirtualDisplayAction>): Long =
        actions.sumOf { action ->
            if (action is VirtualDisplayAction.Wait) {
                action.millis.coerceIn(0L, VirtualDisplayUseCase.MAX_WAIT_STEP_MS) + STEP_COST_MS
            } else {
                STEP_COST_MS
            }
        }

    /** Deadline of one batch: its own waits, the steps that spawn a process, and some slack. */
    private fun chunkTimeoutMs(chunk: List<VirtualDisplayAction>): Long {
        val waits = chunk.sumOf { action ->
            if (action is VirtualDisplayAction.Wait) {
                action.millis.coerceIn(0L, VirtualDisplayUseCase.MAX_WAIT_STEP_MS)
            } else {
                0L
            }
        }

        val steps = chunk.count { action -> action !is VirtualDisplayAction.Wait }

        return waits + steps * STEP_COST_MS + BUDGET_SLACK_MS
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
         * Shortest deadline of one round. A round that needs less than this still gets the
         * historical three minutes, so a slow device is not cut short by the estimate.
         */
        const val MIN_ROUND_BUDGET_MS = 180_000L

        /**
         * A round's deadline is the estimated duration of the recording times this factor plus
         * [BUDGET_SLACK_MS]: a round that is slower than recorded is not a hung round, and a
         * recording longer than three minutes has to be replayable at all.
         */
        const val BUDGET_FACTOR = 2
        const val BUDGET_SLACK_MS = 30_000L

        /** Rough cost of one step that spawns a process (`input` / `am start`). */
        const val STEP_COST_MS = 500L

        const val UNKNOWN_RECORDING_REASON = "no such recording"
        const val EMPTY_RECORDING_REASON = "the recording has no steps to replay"
        const val ROUND_FAILED_REASON = "a round failed"
        const val ROUND_TIMEOUT_REASON = "the round did not finish within its time budget"
        const val BATCH_TIMEOUT_REASON = "a batch of the round did not finish within its time budget"
        const val WAIT_BUDGET_REASON = "the wait budget of the round ran out"
    }
}

