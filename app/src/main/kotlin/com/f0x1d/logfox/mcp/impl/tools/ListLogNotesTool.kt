package com.f0x1d.logfox.mcp.impl.tools

import com.f0x1d.logfox.feature.notes.domain.LogNotesFlowUseCase
import com.f0x1d.logfox.mcp.api.McpTool
import com.f0x1d.logfox.mcp.api.ToolResult
import com.f0x1d.logfox.mcp.impl.intOrNull
import com.google.gson.JsonObject
import kotlinx.coroutines.flow.first
import timber.log.Timber

/**
 * `list_log_notes`: the lines the *user* flagged as interesting, with their notes.
 *
 * Those are usually the best starting point for an investigation - a human already decided
 * they matter, which no statistical filter can reproduce.
 */
class ListLogNotesTool(
    private val logNotesFlowUseCase: LogNotesFlowUseCase,
) : McpTool {

    override val name: String = "list_log_notes"

    override val description: String =
        "List notes the user attached to specific log lines (newest first). " +
            "Each item starts with #id (the id of the original log line, usable with " +
            "get_log_line), then the line and the user's note."

    override val inputSchema: JsonObject = JsonObject().apply {
        addProperty("type", "object")

        add(
            "properties",
            JsonObject().apply {
                add(
                    "count",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty("description", "Maximum number of notes (default 50, max 500)")
                        addProperty("default", 50)
                    },
                )
            },
        )
    }

    override suspend fun call(params: JsonObject): ToolResult = try {
        val count = (params.intOrNull("count") ?: DEFAULT_COUNT).coerceIn(1, 500)

        val notes = logNotesFlowUseCase().first().take(count)

        Timber.d("MCP list_log_notes: ${notes.size}")

        if (notes.isEmpty()) {
            return ToolResult.text("No log notes yet.")
        }

        ToolResult.text(
            notes.joinToString("\n") { note ->
                buildString {
                    // #id is the id of the log line the note was taken from, so it can be
                    // passed straight to get_log_line for the surrounding context
                    append('#').append(note.logId).append(' ')
                    append('[').append(note.level.letter).append("] ")

                    if (note.tag.isNotEmpty()) append(note.tag).append(": ")

                    append(note.content)
                    append("\n    note: ").append(note.note)
                }
            },
        )
    } catch (e: Exception) {
        Timber.e(e, "MCP list_log_notes failed")
        ToolResult.Error("Failed to list log notes: ${e.message}")
    }

    private companion object {
        const val DEFAULT_COUNT = 50
    }
}
