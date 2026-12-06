package com.f0x1d.logfox.mcp.impl.tools

import com.f0x1d.logfox.feature.logging.api.domain.GetLogsSnapshotUseCase
import com.f0x1d.logfox.mcp.api.McpTool
import com.f0x1d.logfox.mcp.api.ToolResult
import com.f0x1d.logfox.mcp.api.model.McpLogLine
import com.f0x1d.logfox.mcp.impl.intOrNull
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import timber.log.Timber

/**
 * `get_log_line` tool: reads one buffered line plus its surroundings by id.
 *
 * A search result is often just a line id; asking a model to reuse `read_logs` and count rows
 * by hand is where "the log says X" hallucinations come from. This returns the exact line,
 * marked with `>`, so the caller always quotes something that really exists.
 */
class GetLogLineTool(
    private val getLogsSnapshotUseCase: GetLogsSnapshotUseCase,
) : McpTool {

    override val name: String = "get_log_line"

    override val description: String =
        "Read a single buffered log line by id, together with up to 'context' lines before and " +
            "after it (the requested line is prefixed with '>'). Use ids returned by read_logs " +
            "or search_logs."

    override val inputSchema: JsonObject = JsonObject().apply {
        addProperty("type", "object")
        add(
            "properties",
            JsonObject().apply {
                add(
                    "id",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty("description", "Id of the log line to read")
                    },
                )
                add(
                    "context",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty("description", "Number of surrounding lines on each side (default: 5, max: 50)")
                        addProperty("default", DEFAULT_CONTEXT)
                    },
                )
            },
        )
        add("required", JsonArray().apply { add("id") })
    }

    override val outputSchema: JsonObject = logLineOutputSchema

    override suspend fun call(params: JsonObject): ToolResult = try {
        val id = params.get("id")?.let { runCatching { it.asLong }.getOrNull() }

        if (id == null) {
            return ToolResult.Error("'id' is required and must be an integer.")
        }

        val contextLines = (params.intOrNull("context") ?: DEFAULT_CONTEXT).coerceIn(0, MAX_CONTEXT)

        val lines = getLogsSnapshotUseCase()
        val index = lines.indexOfLogId(id)

        if (index < 0) {
            ToolResult.text(
                "No log line with id=$id in the current buffer (it may have been evicted).",
                JsonObject().apply {
                    addProperty("found", false)
                    addProperty("id", id)
                },
            )
        } else {
            val from = (index - contextLines).coerceAtLeast(0)
            val to = (index + contextLines).coerceAtMost(lines.lastIndex)

            ToolResult.text(
                buildString {
                    for (position in from..to) {
                        if (position > from) append('\n')
                        if (position == index) append("> ")

                        McpLogLine.appendFormatted(this, lines[position])
                    }
                },
                JsonObject().apply {
                    addProperty("found", true)
                    addProperty("id", id)
                    addProperty("from_id", lines[from].id)
                    addProperty("to_id", lines[to].id)
                    addProperty("count", to - from + 1)
                },
            )
        }
    } catch (e: Exception) {
        Timber.e(e, "MCP get_log_line failed")
        ToolResult.Error("Failed to read log line: ${e.message}")
    }

    private companion object {
        const val DEFAULT_CONTEXT = 5
        const val MAX_CONTEXT = 50
    }
}
