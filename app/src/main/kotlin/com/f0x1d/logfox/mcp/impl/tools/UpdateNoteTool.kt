package com.f0x1d.logfox.mcp.impl.tools

import com.f0x1d.logfox.feature.notes.domain.GetNoteOnceUseCase
import com.f0x1d.logfox.feature.notes.domain.SaveNoteUseCase
import com.f0x1d.logfox.mcp.api.McpTool
import com.f0x1d.logfox.mcp.api.ToolResult
import com.f0x1d.logfox.mcp.impl.stringOrNull
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * `update_note`: rewrites a note's title and/or body. Missing fields keep their current value,
 * so a caller can replace just the body without resending the title.
 */
class UpdateNoteTool(
    private val getNoteOnceUseCase: GetNoteOnceUseCase,
    private val saveNoteUseCase: SaveNoteUseCase,
) : McpTool {

    override val name: String = "update_note"

    override val description: String =
        "Update an existing note by id. Fields that are not provided keep their current value."

    override val inputSchema: JsonObject = JsonObject().apply {
        addProperty("type", "object")

        add(
            "properties",
            JsonObject().apply {
                add(
                    "id",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty("description", "Note id (see get_notes)")
                    },
                )
                add(
                    "title",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty("description", "New title (optional)")
                    },
                )
                add(
                    "body",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty("description", "New body (optional)")
                    },
                )
            },
        )

        add("required", JsonArray().apply { add("id") })
    }

    override suspend fun call(params: JsonObject): ToolResult = try {
        val id = params.get("id")?.let { runCatching { it.asLong }.getOrNull() }
            ?: return ToolResult.Error("id is required")

        val existing = withContext(Dispatchers.IO) { getNoteOnceUseCase(id) }
            ?: return ToolResult.Error("No note with id=$id")

        val title = params.stringOrNull("title") ?: existing.title
        val body = params.stringOrNull("body") ?: existing.body

        withContext(Dispatchers.IO) { saveNoteUseCase(id, title, body) }

        Timber.d("MCP update_note: id=$id")

        ToolResult.text("Note $id updated.")
    } catch (e: Exception) {
        Timber.e(e, "MCP update_note failed")
        ToolResult.Error("Failed to update note: ${e.message}")
    }
}
