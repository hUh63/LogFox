package com.f0x1d.logfox.mcp.api

import com.google.gson.JsonElement

/**
 * Result of [McpTool.call].
 */
sealed interface ToolResult {

    /**
     * @param structured machine-readable payload exposed as `structuredContent` (protocol
     *   2025-06-18) and reused by the REST endpoints, so a caller never has to parse the
     *   human-readable text back into data.
     */
    data class Value(
        val content: List<ContentBlock>,
        val structured: JsonElement? = null,
    ) : ToolResult

    data class Error(val message: String) : ToolResult

    companion object {
        fun text(value: String): ToolResult = Value(listOf(ContentBlock.text(value)))

        fun text(value: String, structured: JsonElement): ToolResult =
            Value(listOf(ContentBlock.text(value)), structured)
    }
}
