package com.f0x1d.logfox.feature.logging.api.domain

/**
 * A recorded sequence of steps against the virtual display.
 *
 * Recording exists because a display that is not on screen cannot be explored by trial and
 * error: the user (or an agent) drives it once through the preview, and the steps are then
 * replayed exactly - same coordinates, same keys, same app launch. A recording doubles as an
 * editable script: [toScript] emits the same syntax [VirtualDisplayScript] parses, so a recorded
 * run can be fixed by hand and fed back.
 */
data class VirtualDisplayRecording(
    val id: String,
    val name: String,
    val createdAt: Long,
    val actions: List<VirtualDisplayAction>,
) {

    /** One line per step, in the syntax [VirtualDisplayScript] accepts. */
    fun toScript(): String = actions.joinToString("\n") { action -> action.toScriptLine() }

    /**
     * Stretches the pauses by [speed] (2 = twice as fast, 0.5 = half speed).
     *
     * Only [VirtualDisplayAction.Wait] is scaled: the input steps themselves are immediate
     * shell calls, and a UI that needs more time between taps is expressed with a wait.
     *
     * [speed] is clamped to [MIN_SPEED]..[MAX_SPEED] and the arithmetic is done in double
     * precision: with float math a pause of a few hundred milliseconds came back as 0 for large
     * speeds, and a speed of 0.0001 turned one pause into a multi-minute one. A pause that ends
     * up longer than [VirtualDisplayUseCase.MAX_WAIT_STEP_MS] (which the executor would cut
     * silently) is clamped as well; use [scaleWaits] to learn how much pause time that dropped.
     */
    fun atSpeed(speed: Float): List<VirtualDisplayAction> = scaleWaits(speed).actions

    /**
     * Same as [atSpeed], plus how much pause time had to be cut to fit
     * [VirtualDisplayUseCase.MAX_WAIT_STEP_MS].
     *
     * Playback reports the number back: a replay that ran faster than recorded because its
     * pauses were cut used to look exactly like a faithful one.
     */
    fun scaleWaits(speed: Float): ScaledActions {
        val effective = speed.toDouble()

        if (effective.isNaN() || effective.isInfinite()) return ScaledActions(actions, 0L)

        val clamped = effective.coerceIn(MIN_SPEED, MAX_SPEED)

        if (clamped == 1.0) return ScaledActions(actions, 0L)

        var dropped = 0L

        val scaled = actions.map { action ->
            if (action !is VirtualDisplayAction.Wait) return@map action

            val wanted = (action.millis.toDouble() / clamped).toLong().coerceAtLeast(0L)
            val applied = wanted.coerceAtMost(VirtualDisplayUseCase.MAX_WAIT_STEP_MS)

            dropped += wanted - applied

            VirtualDisplayAction.Wait(applied)
        }

        return ScaledActions(scaled, dropped)
    }

    /** Result of [scaleWaits]: the steps to run and the pause time that did not fit. */
    data class ScaledActions(
        val actions: List<VirtualDisplayAction>,
        val droppedWaitMs: Long = 0L,
    )

    companion object {
        /**
         * True for a finite playback speed greater than zero. `Float.NaN` compares false to
         * `<= 0`, so a plain `speed <= 0f` check let `NaN` through to [scaleWaits] (which then
         * silently replayed at 1x instead of reporting the bad parameter).
         */
        fun isValidSpeed(speed: Float): Boolean = speed.isFinite() && speed > 0f

        /** Slowest playback: four times the recorded pauses. */
        const val MIN_SPEED = 0.25

        /** Fastest playback: pauses are divided by eight (they never get longer). */
        const val MAX_SPEED = 8.0
    }
}

/** The one-line form of a step, shared by recordings and the script parser. */
fun VirtualDisplayAction.toScriptLine(): String = when (this) {
    is VirtualDisplayAction.Tap -> "tap $x $y"

    is VirtualDisplayAction.Swipe ->
        "swipe $fromX $fromY $toX $toY $durationMs"

    is VirtualDisplayAction.Key -> "key $key"

    is VirtualDisplayAction.Text -> "text $text"

    is VirtualDisplayAction.Start -> "start $component"

    is VirtualDisplayAction.Wait -> "wait $millis"
}

/** How [VirtualDisplayRecorder.start] ended. */
enum class VirtualDisplayRecordStart {
    /** Capture started; steps are appended from now on. */
    STARTED,

    /** A recording was already in progress and was left untouched. */
    ALREADY_RECORDING,

    /**
     * A replay is running and capture is suspended for it, so every step would have been dropped:
     * starting "successfully" while nothing is captured reported a recording that was empty.
     */
    PLAYBACK_RUNNING,
}

/**
 * Captures steps while the virtual display is being driven, and stores named recordings.
 *
 * [append] is called by the use case decorator for every step that succeeded, so a caller never
 * has to remember to record: driving the display and recording it are the same code path.
 * Playback suspends capture through [withoutCapture], otherwise a replay would record itself.
 */
interface VirtualDisplayRecorder {

    fun isRecording(): Boolean

    /** Name of the recording in progress, or null. */
    fun recordingName(): String?

    /**
     * Starts capturing, saying why it did not when it refused.
     *
     * [VirtualDisplayRecordStart.PLAYBACK_RUNNING] instead of a plain `false`: while a replay
     * runs capture is suspended, so a recording started in that window captured nothing at all
     * while the UI reported "recording started".
     */
    fun start(name: String? = null): VirtualDisplayRecordStart

    /** Throws the in-progress recording away. */
    fun cancel()

    /**
     * True when the last [stop]/[save]/[delete] had something to store but writing the file
     * failed.
     *
     * [stop] returns null both for "nothing was captured" and for "the write failed", and
     * [delete] returns false for both "no such recording" and "the file could not be written";
     * without this flag the UI reported a full recording as "nothing was recorded" and a
     * storage error as "no such recording". Reset by the next [start] *and* by the next [stop],
     * so a failed save is not reported again for a later, empty session.
     */
    val lastWriteFailed: Boolean get() = false

    /** Stops capturing and stores the recording; null when nothing (or nothing usable) was captured. */
    fun stop(): VirtualDisplayRecording?

    fun append(action: VirtualDisplayAction)

    /** Runs [block] with capture disabled, used for playback. */
    suspend fun <T> withoutCapture(block: suspend () -> T): T

    fun list(): List<VirtualDisplayRecording>

    fun get(id: String): VirtualDisplayRecording?

    /**
     * Stores [actions] straight as a named recording, without going through tap capture.
     *
     * The script editor and MCP clients already have a step list (typed or sent as a script);
     * saving it turns it into the same replayable, re-editable recording a finger recording
     * produces. Null when there is nothing to store.
     */
    fun save(name: String?, actions: List<VirtualDisplayAction>): VirtualDisplayRecording?

    fun delete(id: String): Boolean
}

/** Replays a stored recording on the running display. */
interface PlayVirtualDisplayRecordingUseCase {
    /**
     * Runs the recording [repeat] times with [intervalMs] between rounds.
     *
     * Repeating is what makes a recording a poll: "open the page, tap refresh, wait" once
     * recorded can run every few seconds without the caller re-sending the steps. Stops at the
     * first failed round and returns false.
     */
    suspend operator fun invoke(
        id: String,
        speed: Float = 1f,
        repeat: Int = 1,
        intervalMs: Long = 0L,
    ): Boolean

    /**
     * Same as [invoke], but says why a replay stopped.
     *
     * [invoke] answers a plain boolean, so a replay that ran out of its time budget, one whose
     * round failed and one that could not start because the display is gone all looked the same
     * to the caller.
     */
    suspend fun playDetailed(
        id: String,
        speed: Float = 1f,
        repeat: Int = 1,
        intervalMs: Long = 0L,
    ): PlayResult = if (invoke(id, speed, repeat, intervalMs)) {
        PlayResult(ok = true, rounds = repeat)
    } else {
        PlayResult(ok = false)
    }
}

/** How [PlayVirtualDisplayRecordingUseCase.playDetailed] ended. */
data class PlayResult(
    val ok: Boolean,
    /** Rounds that ran their whole step list. */
    val rounds: Int = 0,
    /** Why the replay stopped early, or null when it did not. */
    val reason: String? = null,
    /** True when the replay was cut by a time budget (not by a failing step). */
    val timedOut: Boolean = false,
    /**
     * Pause time that could not be replayed as recorded: pauses clamped to the longest wait the
     * executor honours, or pauses that had to be dropped for the wait budget.
     */
    val droppedWaitMs: Long = 0L,
)
