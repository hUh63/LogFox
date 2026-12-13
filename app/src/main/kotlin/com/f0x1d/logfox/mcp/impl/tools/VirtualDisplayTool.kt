package com.f0x1d.logfox.mcp.impl.tools

import android.content.Context
import android.util.Base64
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayAction
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayFilter
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayScript
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayUseCase
import com.f0x1d.logfox.mcp.api.McpTool
import com.f0x1d.logfox.mcp.api.ToolResult
import com.f0x1d.logfox.mcp.impl.intOrNull
import com.f0x1d.logfox.mcp.impl.stringOrNull
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import timber.log.Timber
import java.io.File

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
) : McpTool {

    override val name: String = "virtual_display"

    override val description: String =
        "Operate LogFox's hidden virtual display. Actions: status, start, stop, preview, script, " +
            "tap, swipe, text, key, launch. A virtual display is invisible, so use preview to " +
            "see it, then tap/swipe/text/key/launch (or a whole script) to drive it. " +
            "script takes one step per line: tap X Y | swipe X1 Y1 X2 Y2 [ms] | key BACK | " +
            "text hello | start com.android.settings/.Settings | wait 500."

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
                            "status | start | stop | preview | script | tap | swipe | text | key | launch",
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
                add("query", stringProp("action=start: text filter shown on the display"))
                add(
                    "inline",
                    JsonObject().apply {
                        addProperty("type", "boolean")
                        addProperty("description", "action=preview: also return the PNG as base64")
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
        "preview_base64" to prop("string"),
        "message" to prop("string"),
    )

    override suspend fun call(params: JsonObject): ToolResult = try {
        when (val action = params.stringOrNull("action")?.lowercase()) {
            null -> ToolResult.Error("action is required")
            "status" -> status()
            "start" -> start(params)
            "stop" -> stop()
            "preview" -> preview(params)
            "script" -> run(
                VirtualDisplayScript.parse(params.stringOrNull("script").orEmpty()),
                action,
            )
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
            "text" -> run(listOf(VirtualDisplayAction.Text(params.stringOrNull("text").orEmpty())), action)
            "key" -> run(listOf(VirtualDisplayAction.Key(params.stringOrNull("key").orEmpty())), action)
            "launch" -> run(
                listOf(VirtualDisplayAction.Start(params.stringOrNull("component").orEmpty())),
                action,
            )
            else -> ToolResult.Error("Unknown action: $action")
        }
    } catch (e: Exception) {
        Timber.e(e, "MCP virtual_display failed")
        ToolResult.Error("virtual_display failed: ${e.message}")
    }

    private suspend fun status(): ToolResult {
        val displayId = runCatching { virtualDisplayUseCase.runningDisplayId() }.getOrNull()
        val supported = runCatching { virtualDisplayUseCase.isSupported() }.getOrDefault(false)

        val state = if (displayId != null) "running (display $displayId)" else "not running"
        val shizuku = if (supported) "available" else "unavailable"

        return ToolResult.text(
            "virtual display: $state (Shizuku $shizuku)",
            JsonObject().apply {
                addProperty("action", "status")
                addProperty("supported", supported)
                displayId?.let { addProperty("display_id", it) }
            },
        )
    }

    private suspend fun start(params: JsonObject): ToolResult {
        val levels = params.getAsJsonArray("levels")
            ?.mapNotNull { element -> runCatching { element.asString }.getOrNull() }
            ?.filter { it.isNotBlank() }
            ?.toSet()
            .orEmpty()

        val filter = VirtualDisplayFilter(
            levels = levels,
            query = params.stringOrNull("query")?.takeIf { it.isNotBlank() },
        )

        return when (val result = virtualDisplayUseCase.start(filter)) {
            is VirtualDisplayUseCase.Result.Ready -> ToolResult.text(
                "virtual display started (display ${result.displayId})",
                JsonObject().apply {
                    addProperty("action", "start")
                    addProperty("ok", true)
                    addProperty("display_id", result.displayId)
                },
            )

            is VirtualDisplayUseCase.Result.ShizukuUnavailable -> ToolResult.Error(
                "Shizuku is not available: install it and grant LogFox access",
            )

            is VirtualDisplayUseCase.Result.Failed -> ToolResult.Error(result.message)
        }
    }

    private suspend fun stop(): ToolResult {
        virtualDisplayUseCase.stop()

        return ToolResult.text(
            "virtual display stopped",
            JsonObject().apply {
                addProperty("action", "stop")
                addProperty("ok", true)
            },
        )
    }

    private suspend fun preview(params: JsonObject): ToolResult {
        val frame = virtualDisplayUseCase.capturePreview()
            ?: return ToolResult.Error("no frame: the display is not running or the capture failed")

        // A 1080x2400 PNG is a few hundred KB: writing it next to the recordings keeps the
        // answer small, and `inline` exists for callers that cannot read files
        val file = File(context.filesDir, "virtual_display/preview.png")
        runCatching {
            file.parentFile?.mkdirs()
            file.writeBytes(frame)
        }.onFailure { Timber.w(it, "Saving the virtual display frame failed") }

        val inline = params.get("inline")?.asBoolean == true
        val structured = JsonObject().apply {
            addProperty("action", "preview")
            addProperty("ok", true)
            addProperty("path", if (file.isFile) file.absolutePath else "")
            addProperty("size", frame.size)

            if (inline) {
                addProperty("preview_base64", Base64.encodeToString(frame, Base64.NO_WRAP))
            }
        }

        val text = buildString {
            append("captured ").append(frame.size).append(" bytes")
            if (file.isFile) append(" into ").append(file.absolutePath)
        }

        return ToolResult.text(text, structured)
    }

    private suspend fun run(actions: List<VirtualDisplayAction>, action: String): ToolResult {
        if (actions.isEmpty()) {
            return ToolResult.Error("nothing to run: no valid step was parsed")
        }

        val ok = virtualDisplayUseCase.perform(actions)

        return ToolResult.text(
            if (ok) "ran ${actions.size} step(s) on the virtual display" else "the steps failed",
            JsonObject().apply {
                addProperty("action", action)
                addProperty("ok", ok)
                addProperty("steps", actions.size)
            },
        )
    }

    private fun requireInt(params: JsonObject, name: String): Int =
        params.intOrNull(name) ?: throw IllegalArgumentException("'$name' is required")

    private fun intProp(description: String): JsonObject = JsonObject().apply {
        addProperty("type", "integer")
        addProperty("description", description)
    }

    private fun stringProp(description: String): JsonObject = JsonObject().apply {
        addProperty("type", "string")
        addProperty("description", description)
    }
}
