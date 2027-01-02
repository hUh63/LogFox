package com.f0x1d.logfox.mcp.impl.tools

import android.content.Context
import com.f0x1d.logfox.feature.terminals.api.domain.GetSelectedTerminalUseCase
import com.f0x1d.logfox.mcp.api.McpTool
import com.f0x1d.logfox.mcp.api.ToolResult
import com.f0x1d.logfox.mcp.impl.booleanOrNull
import com.f0x1d.logfox.mcp.impl.intOrNull
import com.f0x1d.logfox.mcp.impl.stringOrNull
import com.f0x1d.logfox.uiinspect.UiDumpRunner
import com.f0x1d.logfox.uiinspect.UiNode
import com.f0x1d.logfox.uiinspect.UiSelector
import com.f0x1d.logfox.uiinspect.UiSnapshot
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * `ui_dump` tool: the accessibility tree of the screen right now, as data.
 *
 * It runs the same `uiautomator dump` the in-app layout inspector uses, through the terminal the
 * user selected (Root / Shizuku / ADB), so an agent can answer "what is on screen", build an
 * `input tap` for a node, or check that a screen it just drove shows what it expected - without
 * a screenshot and without an accessibility service.
 *
 * The payload is capped twice on purpose: a big screen is 500+ nodes and every one of them is
 * an object with 10 fields, so `max_nodes` (300 by default, 1500 at most) and the
 * `include_empty` filter keep one call from burning a context window.
 */
class UiDumpTool(
    /**
     * Not used for string resources on purpose: MCP answers stay in English whatever the device
     * locale is. Every tool in this module takes the app context, and the in-app layout
     * inspector runs the very same [UiDumpRunner], so the signature stays stable for callers.
     */
    private val context: Context,
    getSelectedTerminalUseCase: GetSelectedTerminalUseCase,
) : McpTool {

    private companion object {
        const val DEFAULT_MAX_NODES = 300

        /** A dump this size is already unreadable; beyond it the agent should filter instead. */
        const val MAX_NODES_CAP = 1500

        /** Chars of `text` / `desc` kept in the human-readable summary. */
        const val TEXT_LIMIT = 120

        /**
         * `text` of a single node can be a whole screen of logs; the structured payload is
         * already capped by `max_nodes`, this keeps one node from being a megabyte.
         */
        const val STRUCTURED_TEXT_LIMIT = 500

        /** Indentation caps at 24 spaces: deeper lines would wrap on every node. */
        const val MAX_SUMMARY_INDENT = 12

        val WHITESPACE: Regex = Regex("\\s+")
    }

    private val runner = UiDumpRunner(getSelectedTerminalUseCase)

    override val name: String = "ui_dump"

    override val description: String =
        "Dump the accessibility hierarchy of the screen that is currently in the foreground " +
            "(uiautomator, through the Root / Shizuku / ADB terminal the user selected). " +
            "Returns every node with its depth, class, resource-id, text, content-desc, package, " +
            "bounds, center point and clickable/scrollable flags, plus a text summary of the " +
            "returned nodes. Use the center point for an input tap, or the resource-id / text " +
            "to locate a node. filter keeps nodes whose text, content-desc, resource-id, class " +
            "or package contains it (case-insensitive). include_empty=false (the default) drops " +
            "layout containers that have no text, no content-desc and no id; depth_limit keeps " +
            "only nodes at or above a depth. Fails with a readable reason when the terminal is " +
            "the default one (it can not run uiautomator), when the UI never goes idle, or when " +
            "there is no focused window (locked screen)."

    override val inputSchema: JsonObject = JsonObject().apply {
        addProperty("type", "object")

        add(
            "properties",
            JsonObject().apply {
                add(
                    "filter",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty(
                            "description",
                            "Only nodes whose text, content-desc, resource-id, class or package " +
                                "contains this (case-insensitive). Omit for the whole screen.",
                        )
                    },
                )
                add(
                    "max_nodes",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty(
                            "description",
                            "Maximum number of nodes returned (default $DEFAULT_MAX_NODES, " +
                                "capped at $MAX_NODES_CAP). Narrow it with filter/depth_limit " +
                                "instead of raising this.",
                        )
                        addProperty("default", DEFAULT_MAX_NODES)
                    },
                )
                add(
                    "include_empty",
                    JsonObject().apply {
                        addProperty("type", "boolean")
                        addProperty(
                            "description",
                            "Include layout containers with no text, no content-desc and no id " +
                                "(default false: they are dropped)",
                        )
                        addProperty("default", false)
                    },
                )
                add(
                    "depth_limit",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty(
                            "description",
                            "Only nodes with depth <= this value (0 = the root window only)",
                        )
                    },
                )
            },
        )

        add("required", JsonArray())
    }

    override val outputSchema: JsonObject = objectSchema(
        "count" to prop("integer"),
        "total" to prop("integer"),
        "nodes_total" to prop("integer"),
        "truncated" to prop("boolean"),
        "rotation" to prop("integer"),
        "taken_at" to prop("integer"),
        "filter" to prop("string"),
        "max_nodes" to prop("integer"),
        "include_empty" to prop("boolean"),
        "depth_limit" to prop("integer"),
        "nodes" to arraySchema(),
    )

    override suspend fun call(params: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        try {
            val filter = params.stringOrNull("filter")?.trim()?.takeIf { it.isNotEmpty() }
            val maxNodes = (params.intOrNull("max_nodes") ?: DEFAULT_MAX_NODES)
                .coerceIn(1, MAX_NODES_CAP)
            val includeEmpty = params.booleanOrNull("include_empty", false)
            val depthLimit = params.intOrNull("depth_limit")?.coerceAtLeast(0)

            when (val result = runner.dump()) {
                is UiDumpRunner.Result.Error -> ToolResult.Error(result.message)

                is UiDumpRunner.Result.Success -> render(
                    snapshot = result.snapshot,
                    filter = filter,
                    maxNodes = maxNodes,
                    includeEmpty = includeEmpty,
                    depthLimit = depthLimit,
                )
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (e: IllegalArgumentException) {
            ToolResult.Error(e.message ?: "Invalid arguments", badRequest = true)
        } catch (throwable: Throwable) {
            Timber.e(throwable, "MCP ui_dump failed")

            ToolResult.Error("ui_dump failed: ${throwable.message ?: throwable.javaClass.simpleName}")
        }
    }

    private fun render(
        snapshot: UiSnapshot,
        filter: String?,
        maxNodes: Int,
        includeEmpty: Boolean,
        depthLimit: Int?,
    ): ToolResult {
        val matched = snapshot.nodes.filter { node ->
            (depthLimit == null || node.depth <= depthLimit) &&
                (filter == null || UiSelector.matchesQuery(node, filter)) &&
                (includeEmpty || !node.isEmpty)
        }

        val shown = matched.take(maxNodes)

        val json = JsonObject().apply {
            addProperty("count", shown.size)
            addProperty("total", matched.size)
            addProperty("nodes_total", snapshot.nodes.size)
            addProperty("truncated", shown.size < matched.size)
            addProperty("rotation", snapshot.rotation)
            addProperty("taken_at", snapshot.takenAt)
            filter?.let { addProperty("filter", it) }
            addProperty("max_nodes", maxNodes)
            addProperty("include_empty", includeEmpty)
            depthLimit?.let { addProperty("depth_limit", it) }
            add("nodes", JsonArray().apply { shown.forEach { add(it.toJson()) } })
        }

        return ToolResult.text(summary(snapshot, matched.size, shown, filter), json)
    }

    private fun summary(
        snapshot: UiSnapshot,
        total: Int,
        shown: List<UiNode>,
        filter: String?,
    ): String = buildString {
        append("ui_dump: ").append(shown.size).append(" of ").append(total)
        append(" matching nodes (").append(snapshot.nodes.size).append(" in the hierarchy)")
        append(", rotation=").append(snapshot.rotation)

        if (filter != null) append(", filter=\"").append(filter).append('"')

        if (shown.isEmpty()) {
            append("\n(no node matched - try a wider filter or include_empty=true)")
            return@buildString
        }

        shown.forEach { node ->
            append('\n')

            // Indentation mirrors the tree so the shape is readable in the text answer too
            repeat(node.depth.coerceIn(0, MAX_SUMMARY_INDENT)) { append("  ") }

            append('#').append(node.id)
            append(' ').append(node.simpleClassName.ifEmpty { "?" })

            val id = node.resourceIdName
            if (id.isNotEmpty()) append(" id=").append(id)

            val label = node.text.trim().ifEmpty { node.contentDesc.trim() }
            if (label.isNotEmpty()) append(" text=\"").append(label.takeInLine(TEXT_LIMIT)).append('"')

            append(" bounds=").append(node.boundsText)
            append(" center=(").append(node.centerX).append(',').append(node.centerY).append(')')
            append(" pkg=").append(node.packageName)

            val flags = node.flagsText
            if (flags.isNotEmpty()) append(' ').append(flags)
        }

        if (shown.size < snapshot.nodes.size) {
            append("\n(more nodes are in the structured payload or behind the filter)")
        }
    }

    private fun UiNode.toJson(): JsonObject = JsonObject().apply {
        addProperty("depth", depth)
        addProperty("class", className)
        addProperty("id", resourceId)
        addProperty("text", text.limit(STRUCTURED_TEXT_LIMIT))
        addProperty("desc", contentDesc.limit(STRUCTURED_TEXT_LIMIT))
        addProperty("pkg", packageName)
        add("bounds", JsonArray().apply {
            add(bounds.left)
            add(bounds.top)
            add(bounds.right)
            add(bounds.bottom)
        })
        add("center", JsonArray().apply {
            add(centerX)
            add(centerY)
        })
        addProperty("clickable", clickable)
        addProperty("scrollable", scrollable)
    }

    /** A newline inside a text would break the one-line-per-node summary. */
    private fun String.takeInLine(limit: Int): String {
        val oneLine = replace(WHITESPACE, " ").trim()

        return oneLine.limit(limit)
    }

    /** Truncates for the payload, keeping the text itself (newlines and all) intact. */
    private fun String.limit(limit: Int): String =
        if (length <= limit) this else take(limit - 1) + "\u2026"
}
