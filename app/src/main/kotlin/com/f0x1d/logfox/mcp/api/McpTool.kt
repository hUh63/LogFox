package com.f0x1d.logfox.mcp.api

import com.google.gson.JsonObject

/**
 * A single tool exposed through MCP.
 */
interface McpTool {

    val name: String

    val description: String

    val inputSchema: JsonObject

    /**
     * Optional JSON Schema for the `structuredContent` payload (protocol 2025-06-18).
     *
     * Advertised in `tools/list` so a client knows the shape of the machine-readable result
     * and never has to guess by parsing the human-readable text back into data.
     */
    val outputSchema: JsonObject?
        get() = null

    /**
     * True when a call may block for many seconds waiting for device output instead of doing
     * work (long polling).
     *
     * The HTTP server admits such a call against its long-poll budget instead of the request
     * budget: 8 `read_logs(wait_ms=20000)` calls used to take every request permit for 20 s and
     * the next `tools/call` (or the tools that answer `/health`) got a 503.
     */
    val isLongPolling: Boolean
        get() = false

    suspend fun call(params: JsonObject): ToolResult

    /**
     * Called when the server is stopped. Tools that own background work (a repeating virtual
     * display replay, ...) cancel it here so nothing keeps running without a server.
     */
    fun close() {}
}
