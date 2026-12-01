package com.f0x1d.logfox.mcp.impl.tools

import com.f0x1d.logfox.feature.notes.domain.DeleteNoteByIdUseCase
import com.f0x1d.logfox.mcp.api.McpTool
import com.f0x1d.logfox.mcp.api.ToolResult
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber

/** `delete_note`: removes a note by id. */
class DeleteNoteTool(
    private val deleteNoteByIdUseCase: DeleteNoteByIdUseCase,
) : McpTool {

    override val name: String = "delete_note"

    override val description: String = "Delete a note by id (see get_notes)."

    override val inputSchema: JsonObject = JsonObject().apply {
        addProperty("type", "object")

        add(
            "properties",
            JsonObject().apply {
                add(
                    "id",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty("description", "Note id")
                    },
                )
            },
        )

        add("required", JsonArray().apply { add("id") })
    }

    override suspend fun call(params: JsonObject): ToolResult = try {
        val id = params.get("id")?.let { runCatching { it.asLong }.getOrNull() }
            ?: return ToolResult.Error("id is required")

        withContext(Dispatchers.IO) { deleteNoteByIdUseCase(id) }

        Timber.d("MCP delete_note: id=$id")

        ToolResult.text("Note $id deleted.")
    } catch (e: Exception) {
        Timber.e(e, "MCP delete_note failed")
        ToolResult.Error("Failed to delete note: ${e.message}")
    }
}
