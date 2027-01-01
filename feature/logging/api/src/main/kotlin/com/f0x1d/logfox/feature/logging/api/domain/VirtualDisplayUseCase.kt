package com.f0x1d.logfox.feature.logging.api.domain

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

/**
 * Brings up a hidden virtual display and keeps a live log window on it.
 *
 * The display is created by an `app_process` host running as the shell user (the same Shizuku
 * channel the kernel-log terminal uses), because `DisplayManager.createVirtualDisplay` is not
 * available to a normal app.
 */
interface VirtualDisplayUseCase {

    companion object {
        /**
         * Broadcast sent right before the host is stopped: the log window on the display
         * finishes itself instead of being moved onto the phone's main screen by the system
         * when the display disappears.
         */
        const val ACTION_STOPPING = "com.f0x1d.logfox.action.VIRTUAL_DISPLAY_STOPPING"

        /**
         * Broadcast that finishes the log window on the display while leaving the display (and
         * whatever is on it) running. This is how the display can exist on its own.
         */
        const val ACTION_FINISH_LOGS = "com.f0x1d.logfox.action.VIRTUAL_DISPLAY_FINISH_LOGS"

        /**
         * Longest pause one `wait` step may insert. The executor clamps every step to this, and
         * a caller that wants to slice a long script into batches (playback) needs the same
         * number to know how much of the wait budget one step can consume.
         */
        const val MAX_WAIT_STEP_MS = 30_000L
    }

    /**
     * How a [performDetailed] call ended.
     *
     * [perform] only answers "did the whole script run": a script whose remaining steps were
     * dropped (wait budget exhausted, display session gone, step that cannot be expressed as a
     * shell command) looked exactly like a script that executed everything. Callers that report
     * back to a user or an agent need to tell those apart.
     */
    data class PerformResult(
        val ok: Boolean,
        /** Steps that ran and succeeded (a step that failed is not counted here). */
        val ranSteps: Int = 0,
        /**
         * Steps that ran and failed.
         *
         * [ranSteps] used to be incremented when a step was put into a batch, so a batch whose
         * steps all failed reported as many "ran" steps as one that worked.
         */
        val failedSteps: Int = 0,
        val skippedSteps: Int = 0,
        val waitBudgetExhausted: Boolean = false,
        /**
         * Wait time that could not be honoured: a `wait` longer than [MAX_WAIT_STEP_MS] and the
         * pauses dropped after the script budget ran out. The script still reports what it did,
         * but a caller that needs the pauses to be exact (playback) has to know they were cut.
         */
        val droppedWaitMs: Long = 0L,
        val reason: String? = null,
        /** Why steps were dropped, one entry per reason (a few at most). */
        val skipReasons: List<String> = emptyList(),
    )

    /**
     * How a [stop] call ended.
     *
     * [stop] used to return `Unit` and returned normally even when it gave up waiting for the
     * lifecycle lock, so a caller was told "stopped" while the display was still being created
     * by an in-flight [start].
     */
    sealed interface StopResult {
        /** The lifecycle lock was taken and the display was torn down. */
        data object Released : StopResult

        /**
         * The lifecycle lock was busy (a [start] or another [stop] was running). The in-flight
         * call was told to stop, unwinds itself and tears the display down; the host state was
         * checked afterwards and the display is gone.
         */
        data object HandedOff : StopResult

        /**
         * The lock stayed busy and the display could not be confirmed gone: the stop request is
         * pending and the display may still be running. Call again (or check [runningDisplayId]).
         */
        data object TimedOut : StopResult
    }

    /** How an [updateFilter] call ended. */
    enum class FilterUpdate {
        /** The filter was pushed to the log window on the display. */
        APPLIED,

        /** The display runs without a log window: the filter is stored for the next launch. */
        STORED_NO_WINDOW,

        /** Nothing is running, so there is nothing to apply the filter to. */
        NO_DISPLAY,

        /**
         * The privileged query of the window state failed (or its output could not be read), so
         * nothing was changed: the filter was *not* stored and the caller must not be told that
         * the window is hidden.
         */
        UNKNOWN,
    }

    /**
     * One-shot snapshot of the display used by status answers.
     *
     * Asking [runningDisplayId], [runningDisplaySize] and [logWindowOnDisplay] one after another
     * cost up to five privileged shell calls for one status line; this returns the same
     * information from a single probe.
     */
    data class State(
        val displayId: Int? = null,
        val geometry: String? = null,
        val logWindowVisible: Boolean = false,
        /** False when the window state could not be queried (see [FilterUpdate.UNKNOWN]). */
        val logWindowKnown: Boolean = false,
        /**
         * Why the last attempt to bring the host up failed, or null when nothing failed.
         *
         * [Result.Failed] carries this text to whoever asked for the start; a client polling
         * [state] afterwards (a second client, a retry that only reads status) had no way to
         * learn it without starting the display again.
         */
        val hostFailure: String? = null,
    )

    sealed interface Result {
        data class Ready(val displayId: Int) : Result

        /** Shizuku is missing, not running, or LogFox was not granted access to it. */
        data object ShizukuUnavailable : Result

        data class Failed(val message: String) : Result
    }

    /** Whether the privileged channel needed to create a display exists right now. */
    suspend fun isSupported(): Boolean

    /**
     * Whether [nonce] is the one attached to the most recent log window launch. The exported
     * log window activity rejects intents whose nonce does not match.
     */
    fun isLogWindowNonceValid(nonce: String?): Boolean = true

    /** Display id of a running host, or null when nothing is running. */
    suspend fun runningDisplayId(): Int?

    /**
     * Geometry of the running display (`WxH@DPI` from the state file), or null when unknown.
     * Status output uses it so a client knows the coordinate range before tapping.
     */
    suspend fun runningDisplaySize(): String? = null

    /**
     * Deploys the host if needed, starts it, and puts the log window on the new display.
     *
     * [filter] is forwarded to the window, so the remote view mirrors the current level chips
     * and query instead of showing every line.
     */
    suspend fun start(
        filter: VirtualDisplayFilter = VirtualDisplayFilter.NONE,
        /**
         * Geometry override for the display, `WxH@DPI` (e.g. `1080x2400@440`). Null means
         * "match the main display". Some apps lay out badly at the phone's own size, and a
         * smaller display is cheaper to capture.
         */
        size: String? = null,
        /**
         * Whether the log window is opened on the new display. False starts the display alone
         * (an empty background display that MCP scripts, launched apps or the preview can use),
         * which is what "start the virtual display without the log window" means. Call
         * [launchLogWindow] later to bring the window up on the same display.
         */
        showLogWindow: Boolean = true,
    ): Result

    /**
     * Opens the log window on the running display (with [filter]) without restarting the
     * display. Returns false when nothing is running or the window could not be started.
     */
    suspend fun launchLogWindow(filter: VirtualDisplayFilter = VirtualDisplayFilter.NONE): Boolean = false

    /** Same as [launchLogWindow], plus the id of the display actually acted on (one probe). */
    suspend fun launchLogWindowOnDisplay(
        filter: VirtualDisplayFilter = VirtualDisplayFilter.NONE,
    ): Int? = if (launchLogWindow(filter)) runningDisplayId() else null

    /**
     * Finishes the log window on the running display while keeping the display itself alive.
     * Returns false when nothing is running.
     */
    suspend fun closeLogWindow(): Boolean = false

    /** Same as [closeLogWindow], plus the id of the display actually acted on (one probe). */
    suspend fun closeLogWindowOnDisplay(): Int? =
        if (closeLogWindow()) runningDisplayId() else null

    /** Reported by the log window itself when it appears / goes away. */
    fun setLogWindowVisible(visible: Boolean) {}

    /** Whether the log window is currently on the display (process-local, updated by the activity). */
    fun isLogWindowVisible(): Boolean = false

    /**
     * Whether the log window activity is really on the running display.
     *
     * [isLogWindowVisible] is only what the window activity told this process: it is false in a
     * process that never hosted the activity (after a restart) while the window is still there,
     * and it stays true when the window was killed from outside. Status answers and `log_window
     * show` therefore verify against the display's task list, and say "hidden" when nothing is
     * running instead of inventing a state.
     */
    suspend fun logWindowOnDisplay(): Boolean = isLogWindowVisible()

    /**
     * Snapshot of the running display for status answers.
     *
     * The default implementation falls back to the individual calls; the real one answers from a
     * single privileged probe.
     */
    suspend fun state(): State {
        val displayId = runningDisplayId() ?: return State()

        val window = try {
            logWindowOnDisplay()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (throwable: Throwable) {
            false
        }

        return State(
            displayId = displayId,
            geometry = runningDisplaySize(),
            logWindowVisible = window,
            logWindowKnown = true,
        )
    }

    /**
     * Re-applies [filter] to the window that is already on the display.
     *
     * The window is started with the filter as intent extras, so mirroring a filter change is
     * the same `am start` again: the activity is `singleTask` and updates in place. Without
     * this, the remote view kept showing the filter that was active when it was created while
     * the main list moved on.
     *
     * Returns how the call ended instead of a plain boolean: `false` used to mean both "the
     * filter was stored, the window is hidden" and "the privileged query of the window state
     * failed", and the second one was reported to the user as the first.
     */
    suspend fun updateFilter(filter: VirtualDisplayFilter): FilterUpdate =
        if (isLogWindowVisible()) FilterUpdate.APPLIED else FilterUpdate.STORED_NO_WINDOW

    /**
     * Filter most recently applied to the display (last [start] / [updateFilter]).
     *
     * Used by the display's own log recorder so a recording started later mirrors what the
     * window on the display is showing instead of "everything".
     */
    suspend fun currentFilter(): VirtualDisplayFilter = VirtualDisplayFilter.NONE

    /**
     * Launchable apps (MAIN/LAUNCHER activities) of this device, sorted by label.
     *
     * Used by the preview's app picker and the MCP `apps` action so an app can be started on
     * the hidden display, leaving what the phone is showing untouched.
     */
    suspend fun launchableApps(): List<VirtualDisplayApp> = emptyList()

    /**
     * One PNG frame of the running display, or null when nothing is running / capture failed.
     *
     * This is how the hidden display becomes visible: the phone never shows it, so a preview
     * has to capture it explicitly.
     */
    suspend fun capturePreview(): ByteArray?

    /**
     * Live frames pushed by the host over a pipe (one persistent shell reader), instead of one
     * shell process per frame. Emits JPEG frames as fast as the host encodes them, so the
     * preview follows the display's own frame rate rather than the request round trip.
     *
     * [width] is the maximum JPEG width (0 = host default). Completes without emitting when
     * nothing is running, the host does not support streaming (legacy jar), or the stream stops.
     */
    fun previewStream(width: Int = 0): Flow<ByteArray> = emptyFlow()

    /**
     * Taps the running display at [x]/[y] in display pixels.
     *
     * This is what makes an invisible display controllable: the preview dialog maps a tap on the
     * captured frame back to display coordinates and injects it through `input -d <id>`, so the
     * window on the display can be driven without ever being on screen.
     */
    suspend fun tap(x: Int, y: Int): Boolean

    /**
     * Swipes on the running display, in display pixels.
     *
     * Pairs with [tap]: together they are enough to scroll the log window on a display that is
     * never drawn on screen.
     */
    suspend fun swipe(fromX: Int, fromY: Int, toX: Int, toY: Int, durationMs: Int = 200): Boolean

    /**
     * Runs [actions] on the running display in one privileged call.
     *
     * This is the "operate it in the background" path: a script of taps, keys, texts and app
     * launches executes inside a single shell invocation, so driving twenty steps costs one
     * binder round trip instead of twenty. Returns true when the whole script ran (a step that
     * failed does not abort the rest, exactly like a shell script).
     */
    suspend fun perform(actions: List<VirtualDisplayAction>): Boolean

    /**
     * Same as [perform], but says how the batch ended: how many steps really ran, how many were
     * dropped and why (a script step that cannot be turned into a shell command, the wait budget
     * running out, the display session ending while the steps were running).
     */
    suspend fun performDetailed(actions: List<VirtualDisplayAction>): PerformResult =
        PerformResult(ok = perform(actions), ranSteps = actions.size)

    /**
     * Last lines of the host log (`/data/local/tmp/vdisplay.log`), or null.
     *
     * Surfaced so a failed start or capture can say *why* on screen instead of leaving the
     * user with a generic "capture failed" for a bug report they cannot complete.
     */
    suspend fun hostLogTail(): String?

    /**
     * Releases the display. Safe to call when nothing is running.
     *
     * The returned [StopResult] says whether the display was really torn down, whether an
     * in-flight [start] took over the teardown, or whether the stop timed out and the display may
     * still be there. Reporting "stopped" in the last case is what made an MCP client believe a
     * display was gone while it was still being created.
     */
    suspend fun stop(): StopResult = StopResult.Released

    /**
     * Stops and starts again with the filter and geometry the last [start] used.
     *
     * The preview dialog's Restart button used to call [start] with defaults, so a display
     * that mirrored a level filter silently came back unfiltered.
     */
    suspend fun restart(): Result
}

/**
 * Parses the host state geometry `WxH@DPI` (e.g. `1080x2400@440`) into the display's pixel
 * width and height, or null when the value is missing or malformed.
 */
fun parseVirtualDisplayGeometry(size: String?): Pair<Int, Int>? {
    val geometry = size?.substringBefore('@')?.trim().orEmpty()
    val parts = geometry.split('x')
    if (parts.size != 2) return null
    val width = parts[0].trim().toIntOrNull() ?: return null
    val height = parts[1].trim().toIntOrNull() ?: return null
    return if (width > 0 && height > 0) width to height else null
}
