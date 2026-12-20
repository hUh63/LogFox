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

    /**
     * @param badRequest true when the failure is caused by the arguments / requested resource
     *   (the REST alias should answer 400 instead of 500)
     */
    data class Error(val message: String, val badRequest: Boolean = false) : ToolResult

    companion object {
        fun text(value: String): ToolResult = Value(listOf(ContentBlock.text(value)))

        fun text(value: String, structured: JsonElement): ToolResult =
            Value(listOf(ContentBlock.text(value)), structured)
    }
}
