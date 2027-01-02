package com.f0x1d.logfox.mcp.impl.tools

import com.f0x1d.logfox.mcp.api.McpTool
import com.f0x1d.logfox.mcp.api.ToolResult
import com.f0x1d.logfox.mcp.impl.McpRuntimeStats
import com.google.gson.JsonObject
import kotlinx.coroutines.CancellationException

/**
 * `server_diagnostics`: the MCP server's own runtime metrics, read-only.
 *
 * The same payload as `GET /health`, but reachable from a client that only speaks JSON-RPC (an
 * agent should not have to guess a REST endpoint to answer "is the server queueing, are requests
 * failing, is it leaking heap"). It answers from the counters the server already keeps and adds
 * no sampling of its own: no PSS/procfs read, no GC trigger, no thread dump - polling this tool
 * in a loop must stay free.
 *
 * "What is this server" (name, port, filters, buffer) stays in `server_info`, which reads the
 * device side; this one is about the transport.
 */
class ServerDiagnosticsTool : McpTool {

    override val name: String = "server_diagnostics"

    override val description: String =
        "Read-only runtime diagnostics of the MCP server itself (the payload of GET /health): " +
            "request/connection counters, queue wait time, active requests and streams, free " +
            "execution slots, error and rejection counters, JVM heap and uptime. Cheap enough to " +
            "poll. Answers running=false when no server is bound to this process."

    override val inputSchema: JsonObject = JsonObject().apply {
        addProperty("type", "object")
        add("properties", JsonObject())
    }

    override val outputSchema: JsonObject = serverDiagnosticsOutputSchema

    override suspend fun call(params: JsonObject): ToolResult = try {
        val metrics = McpRuntimeStats.snapshot()

        if (metrics == null) {
            // Not an error: the tool can be registered by a client before the server starts
            ToolResult.text(
                "No MCP server is running in this process.",
                JsonObject().apply {
                    addProperty("running", false)
                    addProperty("bound", McpRuntimeStats.isBound())
                },
            )
        } else {
            ToolResult.text(describe(metrics), metrics)
        }
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (e: IllegalArgumentException) {
        ToolResult.Error(e.message ?: "Invalid arguments", badRequest = true)
    } catch (throwable: Throwable) {
        if (throwable is CancellationException) throw throwable

        ToolResult.Error("Failed to read the server diagnostics: ${throwable.message ?: throwable.javaClass.simpleName}")
    }

    private fun describe(metrics: JsonObject): String = buildString {
        append("Server ").append(metrics.string("status") ?: "?")
        append(" on port ").append(metrics.string("port") ?: "?")
        append(", protocol ").append(metrics.string("protocol_version") ?: "?")
        append(", uptime ").append(metrics.string("uptime_s") ?: "?")
        append(" s, ").append(metrics.string("tools") ?: "?").append(" tools\n")

        append("requests=").append(metrics.string("requests"))
        append(" connections=").append(metrics.string("connections"))
        append(" active=").append(metrics.string("active_connections"))
        append(" active_requests=").append(metrics.string("active_requests"))
        append(" active_streams=").append(metrics.string("active_streams"))
        append(" long_polls=").append(metrics.string("long_polls_active")).append('\n')

        append("avg_response_ms=").append(metrics.string("avg_response_ms"))
        append(" avg_queue_ms=").append(metrics.string("avg_queue_ms"))
        append(" free_request_slots=").append(metrics.string("free_request_slots"))
        append(" free_client_slots=").append(metrics.string("free_client_slots")).append('\n')

        // The failure counters answer "is anything wrong" without reading logcat
        append("errors=").append(metrics.string("errors"))
        append(" rejected_busy=").append(metrics.string("rejected_busy"))
        append(" rejected_streams=").append(metrics.string("rejected_streams"))
        append(" write_timeouts=").append(metrics.string("write_timeouts"))
        append(" stream_stalls=").append(metrics.string("stream_stalls")).append('\n')

        append("buffer_lines=").append(metrics.string("buffer_lines"))
        append(" heap_used_kb=").append(metrics.string("heap_used_kb"))
        append(" heap_max_kb=").append(metrics.string("heap_max_kb"))
        append(" threads=").append(metrics.string("threads"))
        append(" gzip=").append(metrics.string("gzip") ?: "?")
    }

    /** Primitive fields are numbers, strings or booleans - `asString` renders all three. */
    private fun JsonObject.string(key: String): String? =
        runCatching { get(key)?.takeIf { element -> element.isJsonPrimitive }?.asString }.getOrNull()
}
