package com.f0x1d.logfox.mcp.impl.tools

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
 * `create_note`: writes an investigation note.
 *
 * Lets an assistant leave its conclusions inside the app, where the user will actually look,
 * instead of ending the conversation with a wall of text.
 */
class CreateNoteTool(
    private val saveNoteUseCase: SaveNoteUseCase,
) : McpTool {

    override val name: String = "create_note"

    override val description: String =
        "Create a note in LogFox (visible in the Notes screen). Use it to persist investigation " +
            "conclusions, reproduction steps or follow-ups."

    override val inputSchema: JsonObject = JsonObject().apply {
        addProperty("type", "object")

        add(
            "properties",
            JsonObject().apply {
                add(
                    "title",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty("description", "Short title")
                    },
                )
                add(
                    "body",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty("description", "Note body (plain text, newlines allowed)")
                    },
                )
            },
        )

        add(
            "required",
            JsonArray().apply {
                add("title")
                add("body")
            },
        )
    }

    override suspend fun call(params: JsonObject): ToolResult = try {
        val title = params.stringOrNull("title").orEmpty().trim()
        val body = params.stringOrNull("body").orEmpty()

        if (title.isEmpty() && body.isBlank()) {
            return ToolResult.Error("title or body is required")
        }

        val id = withContext(Dispatchers.IO) {
            saveNoteUseCase(id = null, title = title, body = body)
        }

        Timber.d("MCP create_note: id=$id")

        ToolResult.text("Note created (id=$id).")
    } catch (e: Exception) {
        Timber.e(e, "MCP create_note failed")
        ToolResult.Error("Failed to create note: ${e.message}")
    }
}
