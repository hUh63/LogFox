package com.f0x1d.logfox.mcp.impl.tools

import com.f0x1d.logfox.mcp.impl.jsonArrayOrNull
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import com.f0x1d.logfox.feature.logging.api.domain.PlayResult
import com.f0x1d.logfox.feature.logging.api.domain.PlayVirtualDisplayRecordingUseCase
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayAction
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayFilter
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayInvalidLine
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayLogRecorder
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayLogRecordingState
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayRecordStart
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayRecorder
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayRecording
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayScript
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayUseCase
import com.f0x1d.logfox.feature.logging.api.domain.parseVirtualDisplayGeometry
import com.f0x1d.logfox.feature.logging.api.domain.toScriptLine
import com.f0x1d.logfox.mcp.api.ContentBlock
import com.f0x1d.logfox.mcp.api.McpTool
import com.f0x1d.logfox.mcp.api.ToolResult
import com.f0x1d.logfox.mcp.impl.booleanOrNull
import com.f0x1d.logfox.mcp.impl.intOrNull
import com.f0x1d.logfox.mcp.impl.stringOrNull
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale

/**
 * `virtual_display` tool: runs a hidden display from the MCP side.
 *
 * The display is never on screen, so "using" it means driving it: this tool can start it, put
 * an arbitrary activity on it, inject input, and grab a frame. An agent can therefore operate a
 * headless copy of the UI (open an app, tap, type, read the screenshot) without touching the
 * phone's real screen, and without the user watching.
 *
 * All steps go through the same [VirtualDisplayUseCase.perform] path the preview dialog uses, so
 * one script costs one privileged call instead of one per step.
 */
class VirtualDisplayTool(
    private val context: Context,
    private val virtualDisplayUseCase: VirtualDisplayUseCase,
    private val recorder: VirtualDisplayRecorder,
    private val playRecordingUseCase: PlayVirtualDisplayRecordingUseCase,
    private val logRecorder: VirtualDisplayLogRecorder,
) : McpTool {

    /**
     * A repeating playback can run for minutes; one MCP request should not have to stay open
     * (and get cut by a client timeout, which cancels the coroutine mid-round). Started with
     * `background: true`, polled with `record_play_status`, stopped with `record_play_stop`.
     */
    /**
     * Rebuildable scope for background/foreground replays: a single MCP server instance lives
     * across start/stop cycles, and cancelling a permanently-held scope here used to make every
     * replay after the first server restart silently do nothing. [close] cancels and nulls it;
     * [ensureBackgroundScope] creates a fresh one on demand.
     */
    @Volatile
    private var backgroundScope: CoroutineScope? = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private fun ensureBackgroundScope(): CoroutineScope = synchronized(backgroundLock) {
        val current = backgroundScope
        if (current != null && current.isActive) {
            current
        } else {
            CoroutineScope(SupervisorJob() + Dispatchers.IO).also { backgroundScope = it }
        }
    }

    @Volatile
    private var backgroundPlay: BackgroundPlay? = null

    /** Serialises the check-and-start of a background replay (see recordPlay). */
    private val backgroundLock = Any()

    /**
     * Suffix of the saved preview frames: the millisecond stamp alone let two captures in the
     * same millisecond write to one file, so the second silently replaced the first.
     */
    private val previewCounter = java.util.concurrent.atomic.AtomicLong(0L)

    /**
     * The server is stopping: a background replay must not keep driving the display after the
     * MCP server is gone (it could not even be stopped any more, the next server would only
     * know its own replay).
     */
    override fun close() {
        synchronized(backgroundLock) {
            backgroundPlay?.job?.cancel()
            backgroundPlay = null
        }

        // The scope itself too: a job that was cancelled before it started, or a replay that
        // is currently suspended inside a privileged call, would otherwise keep its threads and
        // its display work alive after the server is gone. Dropping the reference lets the next
        // server start create a fresh scope instead of launching onto a cancelled one.
        synchronized(backgroundLock) {
            backgroundScope?.cancel()
            backgroundScope = null
        }
    }

    private class BackgroundPlay(val id: String, val background: Boolean = true) {
        @Volatile
        var job: Job? = null

        @Volatile
        var finished: Boolean = false

        @Volatile
        var success: Boolean = false

        /** `record_play_stop` (or a cancelled request) ended it, not a failing round. */
        @Volatile
        var cancelled: Boolean = false

        /** True when the replay was cut by its own time budget, not by a failing step. */
        @Volatile
        var timedOut: Boolean = false

        /** What the replay reported, once it ended. */
        @Volatile
        var result: PlayResult? = null
    }

    override val name: String = "virtual_display"

    override val description: String =
        "Operate LogFox's hidden virtual display. Actions: status, start, stop, restart, preview " +
            "(alias screenshot), filter, log_window, script, tap, swipe, text, key, launch, record_start, " +
            "record_stop, record_cancel, record_list, record_get, record_save, record_play, " +
            "record_play_status, record_play_stop, record_delete, apps. A virtual display is invisible, so use preview to see it, then " +
            "tap/swipe/text/key/launch (or a whole script) to drive it. apps lists launchable apps; " +
            "launch accepts component or package (resolved via apps) and starts the app in its " +
            "own task on the display (NEW_TASK|MULTIPLE_TASK), so it runs and is driven there " +
            "without bringing anything to the phone's screen. restart reuses the " +
            "filter and size of the last start; filter sets levels/query mirrored by the log " +
            "window on the display. script takes one step per line: tap X Y | swipe X1 Y1 X2 Y2 " +
            "[ms] | key BACK | text hello | start com.android.settings/.Settings | wait 500. " +
            "record_start/record_stop capture the steps you drive in between, record_save stores " +
            "a script as a named recording, and record_play replays a recording (speed > 1 " +
            "shortens the waits, repeat/interval_ms run rounds; pass background=true to return " +
            "immediately and poll record_play_status / stop with record_play_stop) - record once, " +
            "replay as often as needed. log_record (command=start|stop|status) drives the " +
            "virtual display's own log recording: an independent session (own file, own state, " +
            "runs alongside LogFox's global recording) that captures the lines passing the " +
            "display's filter (levels/query + enabled user filters) and is saved under " +
            "Recordings when stopped - it is also finalized automatically when the display " +
            "stops; start also takes record_logs=true to begin recording right after the " +
            "display comes up. " +
            "The display can also run on its own: start with " +
            "show_logs=false for a bare display, and log_window (show=true/false) shows or hides " +
            "the log window on a running display without restarting it."

    override val inputSchema: JsonObject = JsonObject().apply {
        addProperty("type", "object")
        add(
            "properties",
            JsonObject().apply {
                add(
                    "action",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty(
                            "description",
                            "status | start | stop | restart | preview | screenshot | filter | " +
                                "log_window | log_record | script | tap | swipe | text | key | launch | apps | record_*",
                        )
                    },
                )
                add("x", intProp("tap x in display pixels"))
                add("y", intProp("tap y in display pixels"))
                add("from_x", intProp("swipe start x"))
                add("from_y", intProp("swipe start y"))
                add("to_x", intProp("swipe end x"))
                add("to_y", intProp("swipe end y"))
                add("duration_ms", intProp("swipe duration (default 200)"))
                add("text", stringProp("text for action=text (ASCII only)"))
                add("key", stringProp("key name for action=key, e.g. BACK, HOME, ENTER"))
                add(
                    "component",
                    stringProp("package/activity for action=launch, e.g. com.android.settings/.Settings"),
                )
                add(
                    "package",
                    stringProp("action=launch: launch this app's launcher activity instead of an explicit component"),
                )
                add("script", stringProp("one step per line, see the tool description"))
                add(
                    "levels",
                    JsonObject().apply {
                        addProperty("type", "array")
                        add(
                            "items",
                            JsonObject().apply { addProperty("type", "string") },
                        )
                        addProperty("description", "action=start: log levels shown on the display")
                    },
                )
                add(
                    "query",
                    stringProp(
                        "action=apps: only list apps whose label or package contains this text; " +
                            "action=start / filter: text filter shown on the display",
                    ),
                )
                add(
                    "size",
                    stringProp("action=start: display geometry WxH@DPI (default: match the main display)"),
                )
                add(
                    "show_logs",
                    JsonObject().apply {
                        addProperty("type", "boolean")
                        addProperty(
                            "description",
                            "action=start: put the log window on the display (default true); " +
                                "false starts a bare display for scripts, apps and preview",
                        )
                    },
                )
                add(
                    "record_logs",
                    JsonObject().apply {
                        addProperty("type", "boolean")
                        addProperty(
                            "description",
                            "action=start: also start LogFox's log recording once the display is up",
                        )
                    },
                )
                add(
                    "command",
                    stringProp("action=log_record: start | stop | status (default status)"),
                )
                add(
                    "show",
                    JsonObject().apply {
                        addProperty("type", "boolean")
                        addProperty(
                            "description",
                            "action=log_window: true shows the log window on the running display, " +
                                "false hides it while the display keeps running (default true)",
                        )
                    },
                )
                add("name", stringProp("action=record_start: recording name (default: timestamp)"))
                add("recording_id", stringProp("action=record_play / record_get / record_delete"))
                add(
                    "speed",
                    JsonObject().apply {
                        addProperty("type", "number")
                        addProperty("description", "action=record_play: 1 = recorded speed, 2 = twice as fast")
                    },
                )
                add("repeat", intProp("action=record_play: how many rounds (default 1, max 100)"))
                add("interval_ms", intProp("action=record_play: pause between rounds, ms (default 0)"))
                add(
                    "inline",
                    JsonObject().apply {
                        addProperty("type", "boolean")
                        addProperty(
                            "description",
                            "action=preview: attach the frame as an image content block (default true)",
                        )
                    },
                )
                add(
                    "background",
                    JsonObject().apply {
                        addProperty("type", "boolean")
                        addProperty(
                            "description",
                            "action=record_play: return immediately and replay in the background " +
                                "(poll record_play_status, stop with record_play_stop)",
                        )
                        addProperty("default", false)
                    },
                )
                add(
                    "case_sensitive",
                    JsonObject().apply {
                        addProperty("type", "boolean")
                        addProperty(
                            "description",
                            "action=filter / log_window / start: case-sensitive text filter (default true)",
                        )
                        addProperty("default", true)
                    },
                )
            },
        )
        add(
            "required",
            JsonArray().apply { add("action") },
        )
    }

    override val outputSchema: JsonObject = objectSchema(
        "action" to prop("string"),
        "display_id" to prop("integer"),
        "supported" to prop("boolean"),
        "steps" to prop("integer"),
        "ok" to prop("boolean"),
        "path" to prop("string"),
        "size" to prop("integer"),
        "geometry" to prop("string"),
        "preview_width" to prop("integer"),
        "preview_height" to prop("integer"),
        "preview_size" to prop("integer"),
        "mime_type" to prop("string"),
        "width" to prop("integer"),
        "height" to prop("integer"),
        "geometry_unknown" to prop("boolean"),
        "image_processing_failed" to prop("boolean"),
        "ran_steps" to prop("integer"),
        "failed_steps" to prop("integer"),
        "skipped_steps" to prop("integer"),
        "wait_budget_exhausted" to prop("boolean"),
        "dropped_wait_ms" to prop("integer"),
        "reason" to prop("string"),
        "message" to prop("string"),
        "log_window" to prop("boolean"),
        "log_window_unknown" to prop("boolean"),
        // why the last start attempt failed (status only answers it while nothing is running)
        "host_failure" to prop("string"),
        "log_recording" to prop("boolean"),
        "step_recording" to prop("boolean"),
        "outcome" to prop("string"),
        "dropped_bytes" to prop("integer"),
        "timed_out" to prop("boolean"),
        "budget_ms" to prop("integer"),
        "rounds" to prop("integer"),
        "image_omitted" to prop("boolean"),
        // record_* answers
        "id" to prop("string"),
        "name" to prop("string"),
        "title" to prop("string"),
        "script" to prop("string"),
        "preview" to prop("string"),
        "created_at" to prop("integer"),
        "count" to prop("integer"),
        "lines" to prop("integer"),
        "log_recording_saved" to prop("boolean"),
        "log_recording_title" to prop("string"),
        "log_recording_lines" to prop("integer"),
        "last_write_error" to prop("string"),
        "log_recording_write_error" to prop("string"),
        "log_recording_partial" to prop("boolean"),
        "log_recording_partial_lines" to prop("integer"),
        "recordings" to arraySchema("object"),
        "stopping" to prop("boolean"),
        "invalid_script_lines" to prop("integer"),
        "invalid_script_line_numbers" to arraySchema("integer"),
        "preview_mime_type" to prop("string"),
        "recording" to prop("boolean"),
        "recording_id" to prop("string"),
        "independent" to prop("boolean"),
        "state" to prop("string"),
        "command" to prop("string"),
        // replay answers: `running`/`finished` are separate on purpose, a stopped replay keeps
        // its handle so the last state stays readable (see record_play_status)
        "running" to prop("boolean"),
        "finished" to prop("boolean"),
        "success" to prop("boolean"),
        "cancelled" to prop("boolean"),
        "background" to prop("boolean"),
        "task" to prop("string"),
        "speed" to prop("number"),
        "repeat" to prop("integer"),
        "interval_ms" to prop("integer"),
        // filter / launch answers
        "levels" to arraySchema("string"),
        "query" to prop("string"),
        "case_sensitive" to prop("boolean"),
        "component" to prop("string"),
        "package" to prop("string"),
        "label" to prop("string"),
        "apps" to arraySchema("object"),
    )

    override suspend fun call(params: JsonObject): ToolResult = try {
        when (val action = params.stringOrNull("action")?.lowercase(Locale.ROOT)) {
            null -> ToolResult.Error("action is required")
            "status" -> status()
            "start" -> start(params)
            "stop" -> stop()
            "restart" -> restart()
            "preview", "screenshot" -> preview(params)
            "filter" -> filter(params)
            "log_window" -> logWindow(params)
            "log_record" -> logRecord(params)
            "script" -> scriptAction(params)
            "tap" -> run(
                listOf(
                    VirtualDisplayAction.Tap(
                        requireInt(params, "x"),
                        requireInt(params, "y"),
                    ),
                ),
                action,
            )
            "swipe" -> run(
                listOf(
                    VirtualDisplayAction.Swipe(
                        fromX = requireInt(params, "from_x"),
                        fromY = requireInt(params, "from_y"),
                        toX = requireInt(params, "to_x"),
                        toY = requireInt(params, "to_y"),
                        durationMs = params.intOrNull("duration_ms") ?: 200,
                    ),
                ),
                action,
            )
            "text" -> {
                val text = params.stringOrNull("text").orEmpty()
                if (text.isEmpty()) {
                    return ToolResult.Error(
                        "text is required and must not be empty for action=text",
                        badRequest = true,
                    )
                }
                run(listOf(VirtualDisplayAction.Text(text)), action)
            }
            "key" -> {
                // A missing key used to become Key("") and be dropped as "unrunnable", so the
                // tool answered "nothing to run: no valid step was parsed" for a typo in the
                // parameter name
                val key = params.stringOrNull("key")?.let(VirtualDisplayAction::Key)?.normalized()

                if (key.isNullOrEmpty()) {
                    return ToolResult.Error("key is required for action=key, e.g. BACK, HOME, ENTER")
                }

                run(listOf(VirtualDisplayAction.Key(key)), action)
            }
            "launch" -> launch(params)
            "apps" -> apps(params)
            "record_start" -> recordStart(params)
            "record_stop" -> recordStop()
            "record_cancel" -> recordCancel()
            "record_list" -> recordList()
            "record_get" -> recordGet(params)
            "record_save" -> recordSave(params)
            "record_play" -> recordPlay(params)
            "record_play_status" -> recordPlayStatus()
            "record_play_stop" -> recordPlayStop()
            "record_delete" -> recordDelete(params)
            else -> ToolResult.Error("Unknown action: $action")
        }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: IllegalArgumentException) {
        // Parameter typos (missing x/y, non-integer duration_ms, out-of-range numbers) are
        // client errors: badRequest=true makes the REST alias answer 400 instead of 500.
        ToolResult.Error(e.message ?: "Invalid arguments", badRequest = true)
    } catch (e: Exception) {
        Timber.e(e, "MCP virtual_display failed")
        ToolResult.Error("virtual_display failed: ${e.message}")
    }

    private suspend fun status(): ToolResult {
        // One snapshot from one privileged probe. This used to ask runningDisplayId(),
        // runningDisplaySize() and logWindowOnDisplay() one after another - up to five shell
        // calls (a retried state probe, a size probe, a `dumpsys` for the window) for one line of
        // text, on every poll of a client.
        val state = runCatchingCancellable { virtualDisplayUseCase.state() }.getOrNull()
            ?: VirtualDisplayUseCase.State()

        val displayId = state.displayId
        val size = state.geometry
        val supported = runCatchingCancellable { virtualDisplayUseCase.isSupported() }
            .getOrDefault(false)

        val stateText = if (displayId != null) {
            "running (display $displayId${size?.let { ", $it" } ?: ""})"
        } else {
            "not running"
        }
        val shizuku = if (supported) "available" else "unavailable"
        // Real state, not only what the window activity told this process: the flag is false
        // after a restart while the window is still on the display. No display, no window.
        val windowVisible = displayId != null && state.logWindowVisible
        // The privileged query of the window state failed: say "unknown" instead of "hidden",
        // which is what a failed probe used to be reported as
        val windowUnknown = displayId != null && !state.logWindowKnown
        val windowState = when {
            windowUnknown -> "unknown"
            windowVisible -> "shown"
            else -> "hidden"
        }
        val logRecording = logRecorder.state.value == VirtualDisplayLogRecordingState.RECORDING
        val stepRecording = runCatching { recorder.isRecording() }.getOrDefault(false)

        // Why the last start failed, so a client polling status can report it without trying
        // another start. Only meaningful while nothing is running: a start that succeeded cleared
        // it, but a stale value must never be shown next to a live display.
        val hostFailure = if (displayId == null) state.hostFailure else null

        return ToolResult.text(
            "virtual display: $stateText (log window $windowState, Shizuku $shizuku" +
                (if (logRecording) ", log recording on" else "") +
                (if (stepRecording) ", step recording on" else "") +
                (hostFailure?.let { ", last start failed: $it" } ?: "") + ")",
            JsonObject().apply {
                addProperty("action", "status")
                addProperty("supported", supported)
                displayId?.let { addProperty("display_id", it) }
                size?.let { addProperty("geometry", it) }
                addProperty("log_window", windowVisible)
                if (windowUnknown) addProperty("log_window_unknown", true)
                addProperty("log_recording", logRecording)
                addProperty("step_recording", stepRecording)
                hostFailure?.let { addProperty("host_failure", it) }
            },
        )
    }

    private suspend fun start(params: JsonObject): ToolResult {
        val levels = params.jsonArrayOrNull("levels")
            ?.mapNotNull { element -> runCatching { element.asString }.getOrNull() }
            ?.filter { it.isNotBlank() }
            ?.toSet()
            .orEmpty()

        val filter = VirtualDisplayFilter(
            levels = levels,
            query = params.stringOrNull("query")?.takeIf { it.isNotBlank() },
            caseSensitive = caseSensitiveParam(params),
        )

        val size = params.stringOrNull("size")?.takeIf { it.isNotBlank() }
        val showLogs = params.booleanOrNull("show_logs", true)
        val recordLogs = params.booleanOrNull("record_logs", false)

        return when (val result = virtualDisplayUseCase.start(filter, size, showLogs)) {
            is VirtualDisplayUseCase.Result.Ready -> {
                val logRecording = recordLogs && ensureLogRecording(filter)

                ToolResult.text(
                    (if (showLogs) "virtual display started (display ${result.displayId})"
                    else "virtual display started bare, log window hidden (display ${result.displayId})") +
                        if (logRecording) ", log recording started" else "",
                    JsonObject().apply {
                        addProperty("action", "start")
                        addProperty("ok", true)
                        addProperty("display_id", result.displayId)
                        addProperty("log_window", showLogs)
                        if (recordLogs) addProperty("log_recording", logRecording)
                    },
                )
            }

            is VirtualDisplayUseCase.Result.ShizukuUnavailable -> ToolResult.Error(
                "Shizuku is not available: install it and grant LogFox access",
            )

            is VirtualDisplayUseCase.Result.Failed -> ToolResult.Error(result.message)
        }
    }

    private suspend fun logWindow(params: JsonObject): ToolResult {
        val show = params.booleanOrNull("show", true)

        if (show) {
            val levels = params.jsonArrayOrNull("levels")
                ?.mapNotNull { element -> runCatching { element.asString }.getOrNull() }
                ?.filter { it.isNotBlank() }
                ?.toSet()
                .orEmpty()
            val filter = VirtualDisplayFilter(
                levels = levels,
                query = params.stringOrNull("query")?.takeIf { it.isNotBlank() },
                caseSensitive = caseSensitiveParam(params),
            )
            // One privileged probe inside the use case returns the display actually acted on;
            // previously MCP probed runningDisplayId() and the use case probed it again, with a
            // TOCTOU window between the two.
            val actedDisplayId = runCatchingCancellable { virtualDisplayUseCase.launchLogWindowOnDisplay(filter) }
                .getOrNull()

            return if (actedDisplayId != null) {
                ToolResult.text(
                    "log window shown on display $actedDisplayId",
                    JsonObject().apply {
                        addProperty("action", "log_window")
                        addProperty("ok", true)
                        addProperty("display_id", actedDisplayId)
                        addProperty("log_window", true)
                    },
                )
            } else {
                ToolResult.Error("could not start the log window on the virtual display")
            }
        }

        val actedDisplayId = runCatchingCancellable { virtualDisplayUseCase.closeLogWindowOnDisplay() }
            .getOrNull()

        return if (actedDisplayId != null) {
            ToolResult.text(
                "log window hidden (display $actedDisplayId keeps running)",
                JsonObject().apply {
                    addProperty("action", "log_window")
                    addProperty("ok", true)
                    addProperty("display_id", actedDisplayId)
                    addProperty("log_window", false)
                },
            )
        } else {
            ToolResult.Error("could not hide the log window on the virtual display")
        }
    }

    private suspend fun launch(params: JsonObject): ToolResult {
        val component = params.stringOrNull("component")?.trim()?.takeIf { it.isNotEmpty() }
            ?: params.stringOrNull("package")?.trim()?.takeIf { it.isNotEmpty() }?.let { pkg ->
                runCatchingCancellable {
                    virtualDisplayUseCase.launchableApps()
                        .firstOrNull { it.packageName == pkg }
                        ?.component
                }.getOrNull()
            }

        if (component == null) {
            return ToolResult.Error("launch needs component (package/activity) or package (see action=apps)")
        }

        return run(listOf(VirtualDisplayAction.Start(component)), "launch")
    }

    private suspend fun apps(params: JsonObject): ToolResult {
        val query = params.stringOrNull("query")?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
        val all = runCatchingCancellable { virtualDisplayUseCase.launchableApps() }
            .getOrDefault(emptyList())
        val apps = if (query == null) {
            all
        } else {
            all.filter { app ->
                app.label.contains(query, ignoreCase = true) ||
                    app.packageName.contains(query, ignoreCase = true)
            }
        }

        val array = JsonArray().apply {
            apps.forEach { app ->
                add(
                    JsonObject().apply {
                        addProperty("package", app.packageName)
                        addProperty("label", app.label)
                        addProperty("component", app.component)
                    },
                )
            }
        }

        val text = buildString {
            append(apps.size).append(" launchable app(s)")
            if (query != null) append(" matching \"").append(query).append('"')
            append('\n')
            apps.forEach { app ->
                append(app.label).append(" (").append(app.packageName).append(") ")
                    .append(app.component).append('\n')
            }
        }

        return ToolResult.text(
            text,
            JsonObject().apply {
                addProperty("action", "apps")
                addProperty("ok", true)
                addProperty("count", apps.size)
                add("apps", array)
            },
        )
    }

    private suspend fun ensureLogRecording(filter: VirtualDisplayFilter): Boolean {
        if (logRecorder.state.value == VirtualDisplayLogRecordingState.RECORDING) return true

        return runCatchingCancellable { logRecorder.start(filter) }.getOrDefault(false)
    }

    private suspend fun logRecord(params: JsonObject): ToolResult {
        val command = params.stringOrNull("command")?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() } ?: "status"

        return when (command) {
            "start" -> {
                val filter = runCatchingCancellable { virtualDisplayUseCase.currentFilter() }
                    .getOrDefault(VirtualDisplayFilter.NONE)
                val ok = ensureLogRecording(filter)

                if (ok) {
                    ToolResult.text(
                        "log recording started",
                        JsonObject().apply {
                            addProperty("action", "log_record")
                            addProperty("ok", true)
                            addProperty("command", "start")
                            addProperty("recording", true)
                        },
                    )
                } else {
                    ToolResult.Error("could not start log recording")
                }
            }

            "stop" -> {
                val recording = runCatchingCancellable { logRecorder.stop() }.getOrNull()
                // The recorder returns null both for "nothing matched" and for "the file could not
                // be written": an agent that only reads the recording loses the difference.
                // A partial recording alongside a write error must report the failure first.
                val writeError = logRecorder.lastWriteError

                if (writeError != null) {
                    val partial = recording?.let {
                        " (partial: ${it.title}, ${it.lines} lines" +
                            droppedBytesSuffix(it.droppedBytes) + ")"
                    }.orEmpty()

                    return ToolResult.Error("the log recording stopped: $writeError$partial")
                }

                if (recording != null) {
                    ToolResult.text(
                        "log recording saved: ${recording.title} (${recording.path}, " +
                            "${recording.lines} lines" +
                            droppedBytesSuffix(recording.droppedBytes) + ")",
                        JsonObject().apply {
                            addProperty("action", "log_record")
                            addProperty("ok", true)
                            addProperty("command", "stop")
                            addProperty("recording", false)
                            addProperty("title", recording.title)
                            addProperty("path", recording.path)
                            addProperty("lines", recording.lines)
                            if (recording.droppedBytes > 0L) {
                                addProperty("dropped_bytes", recording.droppedBytes)
                            }
                        },
                    )
                } else {
                    ToolResult.text(
                        "no active log recording",
                        JsonObject().apply {
                            addProperty("action", "log_record")
                            addProperty("ok", false)
                            addProperty("command", "stop")
                            addProperty("recording", false)
                        },
                    )
                }
            }

            else -> {
                val state = logRecorder.state.value
                val writeError = logRecorder.lastWriteError

                ToolResult.text(
                    "log recording state: ${state.name.lowercase(Locale.ROOT)}" +
                        (writeError?.let { " (last session ended with: $it)" } ?: ""),
                    JsonObject().apply {
                        addProperty("action", "log_record")
                        addProperty("ok", true)
                        addProperty("command", "status")
                        addProperty("state", state.name.lowercase(Locale.ROOT))
                        addProperty("independent", true)
                        writeError?.let { addProperty("last_write_error", it) }
                    },
                )
            }
        }
    }

    private suspend fun restart(): ToolResult =
        when (val result = virtualDisplayUseCase.restart()) {
            is VirtualDisplayUseCase.Result.Ready -> ToolResult.text(
                "virtual display restarted (display ${result.displayId})",
                JsonObject().apply {
                    addProperty("action", "restart")
                    addProperty("ok", true)
                    addProperty("display_id", result.displayId)
                },
            )

            is VirtualDisplayUseCase.Result.ShizukuUnavailable -> ToolResult.Error(
                "Shizuku is not available: install it and grant LogFox access",
            )

            is VirtualDisplayUseCase.Result.Failed -> ToolResult.Error(result.message)
        }

    /** Shared `case_sensitive` parsing so filter / log_window / start agree. */
    private fun caseSensitiveParam(params: JsonObject): Boolean =
        params.booleanOrNull("case_sensitive", true)

    /** `", N bytes dropped"` when a recording lost lines, empty otherwise. */
    private fun droppedBytesSuffix(droppedBytes: Long): String =
        if (droppedBytes > 0L) ", $droppedBytes bytes dropped (the buffer was full)" else ""

    private suspend fun filter(params: JsonObject): ToolResult {
        val levels = params.jsonArrayOrNull("levels")
            ?.mapNotNull { element -> runCatching { element.asString }.getOrNull() }
            ?.filter { it.isNotBlank() }
            ?.toSet()
            .orEmpty()

        val query = params.stringOrNull("query")?.takeIf { it.isNotBlank() }
        val caseSensitive = caseSensitiveParam(params)

        val filter = VirtualDisplayFilter(
            levels = levels,
            query = query,
            caseSensitive = caseSensitive,
        )

        val update = runCatchingCancellable { virtualDisplayUseCase.updateFilter(filter) }
            .getOrDefault(VirtualDisplayUseCase.FilterUpdate.UNKNOWN)

        val ok = update == VirtualDisplayUseCase.FilterUpdate.APPLIED

        val structured = JsonObject().apply {
            addProperty("action", "filter")
            addProperty("ok", ok)
            add("levels", JsonArray().apply { levels.forEach { add(it) } })
            query?.let { addProperty("query", it) }
            addProperty("case_sensitive", caseSensitive)
            addProperty("outcome", update.name.lowercase(Locale.ROOT))
        }

        return when (update) {
            VirtualDisplayUseCase.FilterUpdate.APPLIED ->
                ToolResult.text("filter applied to the virtual display log window", structured)

            // The display runs without a log window: the filter is kept for the next launch
            VirtualDisplayUseCase.FilterUpdate.STORED_NO_WINDOW -> ToolResult.text(
                "filter stored for the virtual display; its log window is hidden " +
                    "(use log_window show=true to show it)",
                structured,
            )

            VirtualDisplayUseCase.FilterUpdate.NO_DISPLAY ->
                ToolResult.Error("no virtual display is running")

            // The privileged query of the window state failed (or the `am start` was refused).
            // This used to be reported as "the window is hidden", which was a guess, and the
            // filter was stored as if it had taken effect
            VirtualDisplayUseCase.FilterUpdate.UNKNOWN -> ToolResult.Error(
                "could not apply the filter: the log window state on the display could not be " +
                    "read (Shizuku did not answer). Nothing was changed - try again",
            )
        }
    }

    private suspend fun stop(): ToolResult {
        val wasRecording = logRecorder.state.value == VirtualDisplayLogRecordingState.RECORDING

        val result = virtualDisplayUseCase.stop()

        // Only a stop that found a session can have saved something: the recorder keeps its last
        // saved recording, so reading it unconditionally reported an older recording as saved by
        // this call
        val saved = logRecorder.lastStoppedRecording?.takeIf { wasRecording }
        // Reported so an agent does not read "no matching lines" for a session that actually
        // failed to write its file
        val writeError = logRecorder.lastWriteError
        val suffix = when {
            // A write failure wins even when a partial recording object was produced: the
            // saved lines are not the whole session and must not be reported as success
            writeError != null -> ", log recording failed: $writeError" +
                (saved?.let { " (partial: ${it.title}, ${it.lines} lines" +
                    droppedBytesSuffix(it.droppedBytes) + ")" }.orEmpty())

            saved != null ->
                ", log recording saved: ${saved.title} (${saved.lines} lines" +
                    droppedBytesSuffix(saved.droppedBytes) + ")"

            wasRecording -> ", log recording had no matching lines (nothing saved)"
            else -> ""
        }

        val text = when (result) {
            VirtualDisplayUseCase.StopResult.Released -> "virtual display stopped$suffix"

            // The lifecycle lock was busy: the in-flight start was told to stop, unwinds itself
            // and tears the display down. The host state was checked afterwards
            VirtualDisplayUseCase.StopResult.HandedOff ->
                "virtual display stopped (an in-flight start was unwound)$suffix"

            // The lock stayed busy and the host could not be confirmed gone: the display may
            // still be there. Saying "stopped" here is what made a client believe a display was
            // gone while it was still being created
            VirtualDisplayUseCase.StopResult.TimedOut ->
                "stop is pending: another start/stop is still holding the display and the host " +
                    "could not be confirmed gone. Call action=stop again or check action=status"
        }

        return ToolResult.text(
            text,
            JsonObject().apply {
                addProperty("action", "stop")
                addProperty("ok", result != VirtualDisplayUseCase.StopResult.TimedOut && writeError == null)
                addProperty(
                    "outcome",
                    when (result) {
                        VirtualDisplayUseCase.StopResult.Released -> "released"
                        VirtualDisplayUseCase.StopResult.HandedOff -> "handed_off"
                        VirtualDisplayUseCase.StopResult.TimedOut -> "timed_out"
                    },
                )
                writeError?.let { addProperty("log_recording_write_error", it) }
                if (saved != null) {
                    if (writeError == null) {
                        addProperty("log_recording_saved", true)
                        addProperty("log_recording_title", saved.title)
                        addProperty("log_recording_lines", saved.lines)
                        if (saved.droppedBytes > 0L) addProperty("dropped_bytes", saved.droppedBytes)
                    } else {
                        addProperty("log_recording_partial", true)
                        addProperty("log_recording_partial_lines", saved.lines)
                        if (saved.droppedBytes > 0L) addProperty("dropped_bytes", saved.droppedBytes)
                    }
                }
            },
        )
    }

    private suspend fun preview(params: JsonObject): ToolResult {
        val frame = virtualDisplayUseCase.capturePreview()
            ?: return ToolResult.Error("no frame: the display is not running or the capture failed")

        // The FULL-resolution frame is written to disk (`size` and `mime_type` describe that
        // file - previously the downscaled preview JPEG was written while `size` reported the
        // original byte count, so the saved "full" frame had silently lost resolution and the
        // reported byte count did not match `ls -l`). A downscaled copy is attached as the MCP
        // image block (720 px is enough to read a log line and keeps the answer small).
        val prepared = prepareImage(frame, MAX_PREVIEW_WIDTH)
        val imageBytes = prepared?.bytes ?: frame
        val previewMimeType = prepared?.mimeType ?: sniffImageMime(frame)
        val frameMimeType = sniffImageMime(frame)

        val extension = if (frameMimeType == "image/png") "png" else "jpg"
        // Unique name per capture: concurrent clients used to overwrite each other's file
        // while the structured result still pointed at the shared path. The millisecond stamp
        // alone was not unique - two captures in the same millisecond overwrote one file - so a
        // counter is appended.
        val previewDir = File(context.filesDir, "virtual_display")
        val stamp = PREVIEW_STAMP_FORMAT.get()!!.format(java.util.Date())
        val file = File(
            previewDir,
            "preview-$stamp-${previewCounter.incrementAndGet().toString().padStart(6, '0')}.$extension",
        )
        runCatching {
            previewDir.mkdirs()
            file.writeBytes(frame)
            // Keep only the ten newest preview frames. Padding the counter keeps name order
            // aligned with creation order across 9→10 / 99→100, and lastModified is the
            // tie-breaker for files from an older build with unpadded names.
            previewDir.listFiles { f -> f.isFile && f.name.startsWith("preview-") }
                ?.sortedWith(
                    compareByDescending<File> { it.lastModified() }
                        .thenByDescending { it.name },
                )
                ?.drop(PREVIEW_FILES_KEPT)
                ?.forEach { old -> old.delete() }
        }.onFailure { Timber.w(it, "Saving the virtual display frame failed") }

        val inline = params.booleanOrNull("inline", true)

        // An image that could not be re-encoded is only attached while it is small: a raw
        // full-size `screencap` PNG is several megabytes, and base64 of that in one JSON answer
        // either breaks the client or drowns it. The frame is always written to a file, so the
        // answer can still point at it.
        val attachImage = inline && !(prepared == null && frame.size > MAX_UNPROCESSED_IMAGE_BYTES)

        // Taps are in display pixels while the attached frame is downscaled (720 px):
        // width/height are the display geometry a client has to tap in, the frame's own
        // pixels are reported separately so no one taps using the preview's coordinates
        val geometry = parseVirtualDisplayGeometry(
            runCatchingCancellable { virtualDisplayUseCase.runningDisplaySize() }.getOrNull(),
        )

        val structured = JsonObject().apply {
            addProperty("action", "preview")
            addProperty("ok", true)
            // Relative, like StoredLogsTool: an absolute path leaks the sandbox layout to clients
            addProperty("path", if (file.isFile) file.relativeTo(context.filesDir).path else "")
            addProperty("size", frame.size)

            // Without a known geometry the frame's own pixels are the only numbers left, and
            // reporting those as width/height made a client tap in scaled coordinates. Omitting
            // them and saying so is the honest answer: the text below points at action=status,
            // which does report the geometry. These fields are set whether or not the frame could
            // be re-encoded: when it could not, the answer used to carry neither width/height nor
            // geometry_unknown, so a client had no way to tell "unknown" from "missing field".
            if (geometry != null) {
                addProperty("width", geometry.first)
                addProperty("height", geometry.second)
            } else {
                addProperty("geometry_unknown", true)
            }

            val image = prepared

            if (image != null) {
                addProperty("preview_width", image.width)
                addProperty("preview_height", image.height)
                addProperty("preview_mime_type", previewMimeType)
            } else {
                // Decoding / scaling the frame failed (OOM, a truncated image): the raw bytes are
                // still attached, so say that the reported size is not the preview's
                addProperty("image_processing_failed", true)
            }
        }

        val text = buildString {
            append("captured ").append(frame.size).append(" bytes")
            if (file.isFile) append(" into ").append(file.relativeTo(context.filesDir).path)
            if (attachImage) append(" (image attached)")
            if (prepared == null) {
                append(
                    if (attachImage) {
                        " - the frame could not be decoded for preview, the original bytes are attached"
                    } else {
                        " - the frame could not be decoded for preview and is too large to attach " +
                            "as it is; open the file above instead"
                    },
                )
            }
            if (geometry == null) {
                append(" - display geometry unknown, call action=status for width/height before tapping")
            }
        }

        structured.addProperty("mime_type", frameMimeType)
        if (!attachImage && inline) structured.addProperty("image_omitted", true)

        if (!attachImage) return ToolResult.text(text, structured)

        return ToolResult.Value(
            listOf(
                ContentBlock.text(text),
                ContentBlock.image(Base64.encodeToString(imageBytes, Base64.NO_WRAP), previewMimeType),
            ),
            structured.apply {
                addProperty("preview_size", imageBytes.size)
            },
        )
    }

    /**
     * Returns the bytes + mime type to hand to a client.
     *
     * A frame that is already a JPEG no wider than [maxWidth] is passed through untouched
     * (zero decode, zero re-encode). Anything wider is downscaled (with a power-of-two
     * inSampleSize) and re-encoded as JPEG.
     */
    private data class PreparedImage(
        val bytes: ByteArray,
        val mimeType: String,
        val width: Int,
        val height: Int,
    )

    private fun prepareImage(frame: ByteArray, maxWidth: Int): PreparedImage? = runCatching {
        val isJpeg = frame.size > 2 && frame[0] == 0xFF.toByte() && frame[1] == 0xD8.toByte()

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(frame, 0, frame.size, bounds)

        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        if (isJpeg && bounds.outWidth <= maxWidth) {
            return PreparedImage(frame, "image/jpeg", bounds.outWidth, bounds.outHeight)
        }

        // Round up: floor division gave sample=1 for a 1272 px frame at maxWidth=720, decoding
        // the full frame (~14 MB) only to scale it afterwards
        val sample = ((bounds.outWidth + maxWidth - 1) / maxWidth).coerceAtLeast(1)
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        val decoded = BitmapFactory.decodeByteArray(frame, 0, frame.size, options) ?: return null
        val scaled = try {
            if (decoded.width > maxWidth) {
                Bitmap.createScaledBitmap(
                    decoded,
                    maxWidth,
                    (decoded.height.toLong() * maxWidth / decoded.width).toInt().coerceAtLeast(1),
                    true,
                )
            } else {
                decoded
            }
        } catch (error: Throwable) {
            // createScaledBitmap throws on allocation failure; the decoded source must not leak
            decoded.recycle()
            throw error
        }

        try {
            val out = ByteArrayOutputStream((scaled.width * scaled.height / 8).coerceAtLeast(1024))

            if (!scaled.compress(Bitmap.CompressFormat.JPEG, 82, out)) return null

            PreparedImage(out.toByteArray(), "image/jpeg", scaled.width, scaled.height)
        } finally {
            if (scaled !== decoded) decoded.recycle()
            scaled.recycle()
        }
    }.getOrNull()

    /**
     * Mime type of an unprocessed frame. The screencap fallback yields PNG, so claiming JPEG
     * for it produced a mislabelled image block and a PNG written as preview.jpg.
     */
    private fun sniffImageMime(bytes: ByteArray): String = when {
        bytes.size >= 4 && bytes[0] == 0x89.toByte() && bytes[1] == 'P'.code.toByte() &&
            bytes[2] == 'N'.code.toByte() && bytes[3] == 'G'.code.toByte() -> "image/png"

        else -> "image/jpeg"
    }

    private suspend fun scriptAction(params: JsonObject): ToolResult {
        val report = VirtualDisplayScript.parseDetailed(params.stringOrNull("script").orEmpty())
        if (report.actions.isEmpty()) {
            val detail = if (report.invalidLines.isNotEmpty()) {
                " (${report.invalidLines.size} invalid line(s): ${formatLineNumbers(report.invalidLines)})"
            } else {
                ""
            }
            return ToolResult.Error("nothing to run: no valid step was parsed$detail")
        }

        return run(report.actions, "script", report.invalidLines)
    }

    private suspend fun run(
        actions: List<VirtualDisplayAction>,
        action: String,
        invalidLines: List<VirtualDisplayInvalidLine> = emptyList(),
    ): ToolResult {
        if (actions.isEmpty()) {
            return ToolResult.Error("nothing to run: no valid step was parsed")
        }

        val result = virtualDisplayUseCase.performDetailed(actions)

        val text = buildString {
            if (result.ok) {
                append("ran ").append(result.ranSteps).append(" step(s) on the virtual display")
            } else {
                append("the steps failed")
                result.reason?.let { reason -> append(": ").append(reason) }
            }

            // Steps that ran but failed are reported apart from the ones that worked: ran_steps
            // used to count a step as soon as it was queued, so a batch whose steps all failed
            // reported as many "ran" steps as one that worked
            if (result.failedSteps > 0) {
                append(" - ").append(result.failedSteps).append(" step(s) failed")
            }

            // Dropped steps are reported instead of vanishing: a script whose wait budget ran out
            // used to look like a script that ran
            if (result.skippedSteps > 0) {
                append(" - ").append(result.skippedSteps).append(" step(s) skipped")

                if (result.skipReasons.isNotEmpty()) {
                    append(": ").append(result.skipReasons.joinToString("; "))
                }
            }

            if (result.droppedWaitMs > 0L) {
                append(" - ").append(result.droppedWaitMs).append(" ms of waiting was cut")
            }

            if (invalidLines.isNotEmpty()) {
                append(" - ignored ").append(invalidLines.size)
                    .append(" invalid script line(s): ").append(formatLineNumbers(invalidLines))
            }
        }

        return ToolResult.text(
            text,
            JsonObject().apply {
                addProperty("action", action)
                addProperty("ok", result.ok)
                addProperty("steps", actions.size)
                addProperty("ran_steps", result.ranSteps)
                addProperty("failed_steps", result.failedSteps)
                addProperty("skipped_steps", result.skippedSteps)
                addProperty("wait_budget_exhausted", result.waitBudgetExhausted)
                if (result.droppedWaitMs > 0L) addProperty("dropped_wait_ms", result.droppedWaitMs)
                result.reason?.let { reason -> addProperty("reason", reason) }
                if (invalidLines.isNotEmpty()) {
                    addProperty("invalid_script_lines", invalidLines.size)
                    add(
                        "invalid_script_line_numbers",
                        JsonArray().apply {
                            invalidLines.take(MAX_REPORTED_LINE_NUMBERS).forEach { add(it.lineNumber) }
                        },
                    )
                }
            },
        )
    }

    /** Human-readable line-number list capped at [MAX_REPORTED_LINE_NUMBERS] entries. */
    private fun formatLineNumbers(lines: List<VirtualDisplayInvalidLine>): String {
        val shown = lines.take(MAX_REPORTED_LINE_NUMBERS).joinToString(", ") { it.lineNumber.toString() }
        return if (lines.size > MAX_REPORTED_LINE_NUMBERS) "$shown, ..." else shown
    }

    private suspend fun recordStart(params: JsonObject): ToolResult {
        when (recorder.start(params.stringOrNull("name"))) {
            VirtualDisplayRecordStart.STARTED -> Unit

            VirtualDisplayRecordStart.ALREADY_RECORDING -> return ToolResult.Error(
                "a recording is already in progress; call record_stop first",
            )

            // A replay suspends capture, so a recording started now would swallow every step.
            // Saying so beats reporting "recording $name", which was a recording of nothing
            VirtualDisplayRecordStart.PLAYBACK_RUNNING -> return ToolResult.Error(
                "a replay is running: capture is suspended while it runs, so nothing would be " +
                    "recorded. Wait for it to finish or stop it with record_play_stop",
            )
        }

        val name = recorder.recordingName().orEmpty()
        val displayId = runCatchingCancellable { virtualDisplayUseCase.runningDisplayId() }.getOrNull()

        if (displayId == null) {
            // Stop right away: a recording nobody can replay (no display) would just be noise
            recorder.cancel()

            return ToolResult.Error("no display is running: call action=start first")
        }

        return ToolResult.text(
            "recording '$name' on display $displayId: drive it, then call record_stop",
            JsonObject().apply {
                addProperty("action", "record_start")
                addProperty("ok", true)
                addProperty("name", name)
                addProperty("display_id", displayId)
            },
        )
    }

    private fun recordStop(): ToolResult {
        val recording = recorder.stop()
        if (recording == null && recorder.lastWriteFailed) {
            // "nothing was recorded" used to hide a failed save and lose the user's steps
            return ToolResult.Error("the recording had steps but could not be saved (storage error)")
        }
        if (recording == null) {
            return ToolResult.text(
                "nothing was recorded",
                JsonObject().apply {
                    addProperty("action", "record_stop")
                    addProperty("ok", false)
                    addProperty("steps", 0)
                },
            )
        }

        return ToolResult.text(
            "recorded ${recording.actions.size} step(s) as '${recording.name}' (id ${recording.id})",
            JsonObject().apply {
                addProperty("action", "record_stop")
                addProperty("ok", true)
                addProperty("id", recording.id)
                addProperty("name", recording.name)
                addProperty("steps", recording.actions.size)
                addProperty("script", recording.toScript())
            },
        )
    }

    private fun recordSave(params: JsonObject): ToolResult {
        val report = VirtualDisplayScript.parseDetailed(params.stringOrNull("script").orEmpty())
        val steps = report.actions

        if (steps.isEmpty()) return ToolResult.Error("nothing to save: no valid step was parsed")

        val name = params.stringOrNull("name")?.takeIf { it.isNotBlank() }

        val recording = recorder.save(name, steps)
            ?: return ToolResult.Error("could not save the recording")

        val invalidSuffix = if (report.invalidLines.isNotEmpty()) {
            " (ignored ${report.invalidLines.size} invalid script line(s): " +
                "${formatLineNumbers(report.invalidLines)})"
        } else {
            ""

        }

        return ToolResult.text(
            "saved ${recording.actions.size} step(s) as '${recording.name}' (id ${recording.id})$invalidSuffix",
            JsonObject().apply {
                addProperty("action", "record_save")
                addProperty("ok", true)
                addProperty("id", recording.id)
                addProperty("name", recording.name)
                addProperty("steps", recording.actions.size)
                addProperty("script", recording.toScript())
                if (report.invalidLines.isNotEmpty()) {
                    addProperty("invalid_script_lines", report.invalidLines.size)
                    add(
                        "invalid_script_line_numbers",
                        JsonArray().apply {
                            report.invalidLines.take(MAX_REPORTED_LINE_NUMBERS)
                                .forEach { add(it.lineNumber) }
                        },
                    )
                }
            },
        )
    }

    private fun recordCancel(): ToolResult {
        val wasRecording = recorder.isRecording()

        recorder.cancel()

        return ToolResult.text(
            if (wasRecording) "recording discarded" else "no recording was in progress",
            JsonObject().apply {
                addProperty("action", "record_cancel")
                addProperty("ok", wasRecording)
            },
        )
    }

    private fun recordList(): ToolResult {
        val recordings = recorder.list()

        val array = JsonArray()

        recordings.forEach { recording ->
            array.add(
                JsonObject().apply {
                    addProperty("id", recording.id)
                    addProperty("name", recording.name)
                    addProperty("created_at", recording.createdAt)
                    addProperty("steps", recording.actions.size)
                    // One line per step, capped: the list answers "what do I have", not "what
                    // does each one do" (that is record_get)
                    addProperty("preview", recording.actions.take(PREVIEW_STEPS).joinToString("\n") { it.toScriptLine() })
                },
            )
        }

        return ToolResult.text(
            if (recordings.isEmpty()) {
                "no recordings yet"
            } else {
                recordings.joinToString("\n") { recording ->
                    "${recording.id}  ${recording.name}  ${recording.actions.size} step(s)"
                }
            },
            JsonObject().apply {
                addProperty("action", "record_list")
                addProperty("ok", true)
                add("recordings", array)
            },
        )
    }

    private fun recordGet(params: JsonObject): ToolResult {
        val id = params.stringOrNull("recording_id")

        val recording = id?.let(recorder::get)
            ?: return ToolResult.Error("no such recording: $id (use action=record_list)")

        return ToolResult.text(
            recording.toScript(),
            JsonObject().apply {
                addProperty("action", "record_get")
                addProperty("ok", true)
                addProperty("id", recording.id)
                addProperty("name", recording.name)
                addProperty("steps", recording.actions.size)
                addProperty("script", recording.toScript())
            },
        )
    }

    private suspend fun recordPlay(params: JsonObject): ToolResult {
        val id = params.stringOrNull("recording_id")
            ?: return ToolResult.Error("recording_id is required")

        val speed = params.get("speed")?.let { element ->
            runCatching { element.asFloat }.getOrNull()
                ?: return ToolResult.Error("speed must be a number", badRequest = true)
        } ?: 1f

        if (!VirtualDisplayRecording.isValidSpeed(speed)) {
            return ToolResult.Error("speed must be a finite number greater than 0", badRequest = true)
        }

        val repeat = (params.intOrNull("repeat") ?: 1).coerceIn(1, MAX_REPEAT)
        val requestedIntervalMs = (params.intOrNull("interval_ms") ?: 0).coerceAtLeast(0).toLong()

        val background = params.booleanOrNull("background", false)

        // The pause budget is capped on both paths, not only for background replays: a
        // foreground replay pins the request open for the whole run, so repeat=100 with
        // interval_ms=600000 kept one MCP call alive for 16 hours
        val pauseBudgetMs = if (background) MAX_BACKGROUND_PLAY_MS else MAX_FOREGROUND_PLAY_MS
        val intervalMs = requestedIntervalMs.coerceIn(0L, pauseBudgetMs / repeat)

        // The target is looked up on both paths: an unknown id used to start a foreground
        // replay that could only answer "replay failed (unknown id, no running display, or a
        // round failed)", which says nothing about the typo that caused it
        val recording = recorder.get(id)
            ?: return ToolResult.Error("unknown recording id: $id (use action=record_list)")

        if (recording.actions.isEmpty()) {
            return ToolResult.Error("recording $id has no steps to replay")
        }

        // The budget covers what the recording itself needs (its pauses and its steps) instead
        // of being a flat five minutes: replaying a four-minute recording twice could not finish
        // in time, and running out was reported as "no running display, or a round failed"
        val totalEstimateMs = estimateRoundMs(recording, speed) * repeat + (repeat - 1) * intervalMs
        val budgetMs = playBudgetMs(
            if (background) MAX_BACKGROUND_PLAY_MS else MAX_FOREGROUND_PLAY_MS,
            totalEstimateMs,
        )

        if (background) {
            // Check + start under one lock: two concurrent background requests both passed the
            // "is something running" check and the first replay became an unstoppable orphan
            synchronized(backgroundLock) {
                val current = backgroundPlay

                // isActive is already false during the Cancelling phase; only isCompleted
                // means the old shell batches have really stopped injecting input.
                if (current != null && current.job?.let { !it.isCompleted } == true) {
                    return ToolResult.Error("a background replay is already running: ${current.id}")
                }

                return startBackgroundPlay(id, speed, repeat, intervalMs, budgetMs)
            }
        }

        // A foreground replay is tracked like a background one and then awaited, so the request
        // still blocks as before - but its Job is now reachable from record_play_stop. Without
        // it the only way to end a long repeat/interval replay was to drop the connection.
        val play = BackgroundPlay("play-" + System.currentTimeMillis(), background = false)

        synchronized(backgroundLock) {
            val current = backgroundPlay

            // Starting a second replay would also detach the running one from
            // record_play_stop, since backgroundPlay is the only handle on it
            if (current != null && current.job?.let { !it.isCompleted } == true) {
                return ToolResult.Error("a replay is already running: ${current.id}")
            }

            launchPlayJob(play, id, speed, repeat, intervalMs, budgetMs)
            backgroundPlay = play
        }

        try {
            play.job?.join()
        } finally {
            // Caller gone (request cancelled) while the replay is still running: do not leave
            // it driving the display with nobody waiting for the answer. The cleanup must run
            // under NonCancellable with a bounded wait so the in-flight shell batch can settle.
            if (!play.finished) {
                withContext(NonCancellable + Dispatchers.IO) {
                    play.cancelled = true
                    play.job?.cancel()
                    withTimeoutOrNull(PLAY_STOP_JOIN_MS) { play.job?.cancelAndJoin() }
                }
            }
            // The handle is intentionally kept (same policy as record_play_stop) so
            // record_play_status can still report this foreground replay's final state.
        }

        val outcome = play.result
        val played = play.success

        val text = when {
            played -> "replayed recording $id at ${speed}x" + if (repeat > 1) " x$repeat" else ""

            play.cancelled -> "replay of recording $id was cancelled"

            // A budget overrun is not a failed round: it says how long the replay was allowed to
            // run, and the recording is still fine
            play.timedOut -> "replay of recording $id ran out of its time budget of " +
                "${budgetMs / 1000} s (repeat=$repeat, interval_ms=$intervalMs)"

            else -> "replay failed: " + (outcome?.reason ?: "the round could not run")
        }

        return ToolResult.text(
            text,
            JsonObject().apply {
                addProperty("action", "record_play")
                addProperty("ok", played)
                addProperty("id", id)
                addProperty("speed", speed)
                addProperty("repeat", repeat)
                addProperty("interval_ms", intervalMs)
                addProperty("budget_ms", budgetMs)
                addProperty("cancelled", play.cancelled)
                addProperty("timed_out", play.timedOut)
                play.result?.let { result ->
                    addProperty("rounds", result.rounds)
                    result.reason?.let { reason -> addProperty("reason", reason) }
                    if (result.droppedWaitMs > 0L) addProperty("dropped_wait_ms", result.droppedWaitMs)
                }
            },
        )
    }

    /**
     * Starts a replay job with uniform cancellation / failure / completion bookkeeping.
     *
     * The invokeOnCompletion guard covers cancellation before the coroutine body ever runs:
     * without it a job cancelled at launch left `cancelled=false, finished=false`, which
     * record_play_status reported as "a round failed: unknown reason".
     */
    private fun launchPlayJob(
        play: BackgroundPlay,
        recordingId: String,
        speed: Float,
        repeat: Int,
        intervalMs: Long,
        budgetMs: Long,
    ): Job {
        val job = ensureBackgroundScope().launch {
            try {
                // Same total budget for both foreground and background: repeat=100 with long
                // gaps must not keep driving the display for hours.
                val outcome = withTimeoutOrNull(budgetMs) {
                    playRecordingUseCase.playDetailed(recordingId, speed, repeat, intervalMs)
                }
                play.result = outcome
                // A null result is the budget running out, not a failing round
                play.timedOut = outcome == null && !play.cancelled
                play.success = outcome?.ok == true
            } catch (ce: CancellationException) {
                play.cancelled = true
                throw ce
            } catch (t: Throwable) {
                play.result = PlayResult(ok = false, reason = t.message ?: t.toString())
                play.success = false
            } finally {
                play.finished = true
            }
        }

        job.invokeOnCompletion { cause ->
            if (cause is CancellationException) {
                play.cancelled = true
                play.finished = true
            }
        }

        play.job = job
        return job
    }

    private fun startBackgroundPlay(
        recordingId: String,
        speed: Float,
        repeat: Int,
        intervalMs: Long,
        budgetMs: Long,
    ): ToolResult {
        val play = BackgroundPlay("play-" + System.currentTimeMillis())
        launchPlayJob(play, recordingId, speed, repeat, intervalMs, budgetMs)
        backgroundPlay = play

        return ToolResult.text(
            "replaying recording $recordingId in the background (task ${play.id}, " +
                "budget ${budgetMs / 1000} s)",
            JsonObject().apply {
                addProperty("action", "record_play")
                addProperty("ok", true)
                addProperty("background", true)
                addProperty("task", play.id)
                addProperty("recording_id", recordingId)
                addProperty("repeat", repeat)
                addProperty("interval_ms", intervalMs)
                addProperty("budget_ms", budgetMs)
            },
        )
    }

    private fun recordPlayStatus(): ToolResult {
        val play = backgroundPlay
        val job = play?.job
        // Not terminal is the honest definition of running: isActive goes false already in the
        // Cancelling phase while the last shell batch is still winding down.
        val running = job != null && !job.isCompleted
        val kind = if (play?.background == false) "replay" else "background replay"

        val text = when {
            play == null -> "no replay has been started"
            running -> "$kind ${play.id} is running"
            !play.finished -> "$kind ${play.id} is stopping: in-flight input steps are still winding down"
            play.success -> "$kind ${play.id} finished ok"
            play.cancelled -> "$kind ${play.id} was cancelled"
            play.timedOut -> "$kind ${play.id} ran out of its time budget"
            else -> "$kind ${play.id} stopped (a round failed: " +
                (play.result?.reason ?: "unknown reason") + ")"
        }

        return ToolResult.text(
            text,
            JsonObject().apply {
                addProperty("action", "record_play_status")
                addProperty("running", running)
                play?.let { current ->
                    addProperty("task", current.id)
                    addProperty("background", current.background)
                    addProperty("finished", current.finished)
                    addProperty("success", current.success)
                    addProperty("cancelled", current.cancelled)
                    addProperty("timed_out", current.timedOut)
                    current.result?.reason?.let { reason -> addProperty("reason", reason) }
                }
            },
        )
    }

    private suspend fun recordPlayStop(): ToolResult {
        var wasRunning = false
        var kind = "background replay"
        var play: BackgroundPlay? = null
        var job: Job? = null

        synchronized(backgroundLock) {
            val current = backgroundPlay
            play = current
            job = current?.job

            wasRunning = job?.let { !it.isCompleted } == true
            // A blocking replay (background=false) is registered here too, so it can be stopped
            // from another request - and used to be reported as a "background replay" that the
            // caller never started
            kind = if (current?.background == false) "replay" else "background replay"

            if (current != null && wasRunning) {
                // The handle is kept for record_play_status (it used to answer "no background
                // replay has been started" right after a stop). Marking it cancelled keeps the
                // last state readable; the next record_play replaces it.
                current.cancelled = true
                job?.cancel()
            }
        }

        val target = play
        val runningJob = job

        // Bounded wait for the coroutine to actually exit. An already-dispatched shell batch
        // can take up to ~3.5 s to wind down; reporting "stopped" before that would lie about
        // the display being idle.
        val joined = withTimeoutOrNull(PLAY_STOP_JOIN_MS) {
            runningJob?.join()
            true
        } == true
        val stopped = runningJob == null || runningJob.isCompleted || joined

        if (target != null) {
            if (stopped) {
                target.finished = true
            } else {
                // Job is still in its Cancelling phase; keep finished honest until it really exits
                target.cancelled = true
            }
        }

        val stillStopping = target != null && !stopped
        val text = when {
            target == null -> "no $kind is running"
            stillStopping -> "$kind ${target.id} is stopping: in-flight input steps are still winding down " +
                "(poll record_play_status)"
            wasRunning -> "$kind stopped"
            else -> "no $kind is running"
        }

        return ToolResult.text(
            text,
            JsonObject().apply {
                addProperty("action", "record_play_stop")
                addProperty("ok", wasRunning)
                addProperty("stopping", stillStopping)
            },
        )
    }

    private fun recordDelete(params: JsonObject): ToolResult {
        val id = params.stringOrNull("recording_id")
            ?: return ToolResult.Error("recording_id is required")

        val deleted = recorder.delete(id)

        if (!deleted && recorder.lastWriteFailed) {
            // The recording is still on disk: answering "no such recording" hid a storage error
            return ToolResult.Error(
                "could not delete recording $id: the recordings file could not be written (storage error)",
            )
        }

        return ToolResult.text(
            if (deleted) "deleted recording $id" else "no such recording: $id",
            JsonObject().apply {
                addProperty("action", "record_delete")
                addProperty("ok", deleted)
                addProperty("id", id)
            },
        )
    }

    /**
     * [runCatching] for the calls that suspend.
     *
     * Plain `runCatching` catches [CancellationException] too, so an MCP request that was
     * cancelled (the client disconnected, the server shut down) while a privileged probe was in
     * flight was answered instead of cancelled: `status` reported "not running" and `filter`
     * reported "could not apply the filter" for a display that was fine, and the cancelled
     * coroutine kept working on the next call. Cancellation is rethrown here; only a real
     * failure becomes a [Result].
     */
    private suspend fun <T> runCatchingCancellable(block: suspend () -> T): Result<T> = try {
        Result.success(block())
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (throwable: Throwable) {
        Result.failure(throwable)
    }

    private fun requireInt(params: JsonObject, name: String): Int =
        params.intOrNull(name) ?: throw IllegalArgumentException("'$name' is required")

    private companion object {
        /** Thread-local: SimpleDateFormat is expensive to build and not thread-safe. */
        val PREVIEW_STAMP_FORMAT: ThreadLocal<java.text.SimpleDateFormat> = ThreadLocal.withInitial {
            java.text.SimpleDateFormat("yyyyMMdd-HHmmss-SSS", java.util.Locale.US)
        }

        /** Steps shown per recording in a list answer. */
        const val PREVIEW_STEPS = 5

        /** Cap on inline line-number lists in one answer (total count is always exact). */
        const val MAX_REPORTED_LINE_NUMBERS = 20

        /** Upper bound of `record_play` rounds (the schema advertises "max 100"). */
        const val MAX_REPEAT = 100

        /** Bounded wait for a replay job to finish unwinding its in-flight shell batch. */
        const val PLAY_STOP_JOIN_MS = 1500L

        /** Total pause budget of a background replay (repeat x interval_ms), 10 minutes. */
        const val MAX_BACKGROUND_PLAY_MS = 10 * 60 * 1000L

        /** Total pause budget of a foreground (blocking) replay: 5 minutes. */
        const val MAX_FOREGROUND_PLAY_MS = 5 * 60 * 1000L

        /**
         * Ceiling of a replay budget once the recording's own duration is counted in. Thirty
         * minutes is far more than a replay of a recording can need (the longest recorded pause is
         * 30 s and a recording holds at most [MAX_REPEAT] rounds), and it keeps a mistyped
         * `repeat` from pinning the display - and, for a foreground replay, one MCP request -
         * for hours.
         */
        const val MAX_PLAY_BUDGET_MS = 30 * 60 * 1000L

        /**
         * A replay gets twice what the recording itself needs plus this much slack: a device that
         * is slower than the recording must not be cut off mid-round, and the budget has to say
         * "timed out" instead of "a round failed".
         */
        const val PLAY_BUDGET_SLACK_MS = 60_000L

        /** Rough cost of one recorded step that spawns a process (`input` / `am start`). */
        const val REPLAY_STEP_COST_MS = 500L

        /** Width of the attached preview; enough to read a log line, small enough to ship. */
        const val MAX_PREVIEW_WIDTH = 720

        /**
         * A frame that could not be decoded is only attached while it is this small. The raw
         * bytes of a full-size `screencap` PNG are megabytes; base64 of that in one answer broke
         * the client. The frame is written to a file either way, so the answer points at it.
         */
        const val MAX_UNPROCESSED_IMAGE_BYTES = 512 * 1024

        /** How many saved preview frames are kept in the app's files directory. */
        const val PREVIEW_FILES_KEPT = 10
    }

    /**
     * How long one round of [recording] takes at [speed], from the pauses and the steps that spawn
     * a process. Used to size the replay budget so a recording longer than the flat budget can be
     * replayed at all.
     */
    private fun estimateRoundMs(recording: VirtualDisplayRecording, speed: Float): Long {
        val actions = recording.scaleWaits(speed).actions

        return actions.sumOf { action ->
            if (action is VirtualDisplayAction.Wait) {
                action.millis.coerceIn(0L, VirtualDisplayUseCase.MAX_WAIT_STEP_MS) + REPLAY_STEP_COST_MS
            } else {
                REPLAY_STEP_COST_MS
            }
        }
    }

    /** Replay budget: never less than [base], enough for [totalEstimateMs], never more than the cap. */
    private fun playBudgetMs(base: Long, totalEstimateMs: Long): Long =
        (totalEstimateMs * 2 + PLAY_BUDGET_SLACK_MS)
            .coerceAtLeast(base)
            .coerceAtMost(MAX_PLAY_BUDGET_MS)

    private fun intProp(description: String): JsonObject = JsonObject().apply {
        addProperty("type", "integer")
        addProperty("description", description)
    }

    private fun stringProp(description: String): JsonObject = JsonObject().apply {
        addProperty("type", "string")
        addProperty("description", description)
    }
}
