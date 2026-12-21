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
     */
    fun atSpeed(speed: Float): List<VirtualDisplayAction> {
        if (speed <= 0f || speed == 1f) return actions

        return actions.map { action ->
            if (action is VirtualDisplayAction.Wait) {
                VirtualDisplayAction.Wait((action.millis / speed).toLong().coerceAtLeast(0L))
            } else {
                action
            }
        }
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

    /** Starts capturing. Returns false when a recording is already in progress. */
    fun start(name: String? = null): Boolean

    /** Throws the in-progress recording away. */
    fun cancel()

    /**
     * True when the last [stop]/[save]/[delete] had something to store but writing the file
     * failed.
     *
     * [stop] returns null both for "nothing was captured" and for "the write failed", and
     * [delete] returns false for both "no such recording" and "the file could not be written";
     * without this flag the UI reported a full recording as "nothing was recorded" and a
     * storage error as "no such recording".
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
}
