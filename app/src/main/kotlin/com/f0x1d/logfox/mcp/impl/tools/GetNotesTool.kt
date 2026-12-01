package com.f0x1d.logfox.mcp.impl.tools

import com.f0x1d.logfox.feature.notes.domain.NotesFlowUseCase
import com.f0x1d.logfox.mcp.api.McpTool
import com.f0x1d.logfox.mcp.api.ToolResult
import com.f0x1d.logfox.mcp.impl.intOrNull
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.flow.first
import timber.log.Timber

/**
 * `get_notes`: the free-form notes written in the app (with ids, so they can be updated or
 * deleted through the other note tools).
 */
class GetNotesTool(
    private val notesFlowUseCase: NotesFlowUseCase,
) : McpTool {

    override val name: String = "get_notes"

    override val description: String =
        "List free-form notes stored in LogFox (newest first), each with its id so it can be " +
            "updated with update_note or removed with delete_note."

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

        val notes = notesFlowUseCase().first().take(count)

        Timber.d("MCP get_notes: ${notes.size}")

        ToolResult.text(
            JsonArray().apply {
                notes.forEach { note ->
                    add(
                        JsonObject().apply {
                            addProperty("id", note.id)
                            addProperty("title", note.title)
                            addProperty("body", note.body)
                            addProperty("created_at", note.createdAt)
                            addProperty("updated_at", note.updatedAt)
                        },
                    )
                }
            }.toString(),
        )
    } catch (e: Exception) {
        Timber.e(e, "MCP get_notes failed")
        ToolResult.Error("Failed to list notes: ${e.message}")
    }

    private companion object {
        const val DEFAULT_COUNT = 50
    }
}
