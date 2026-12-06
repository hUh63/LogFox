package com.f0x1d.logfox.mcp.impl.tools

import com.f0x1d.logfox.feature.logging.api.domain.GetLogsFlowUseCase
import com.f0x1d.logfox.feature.logging.api.domain.GetLogsSnapshotUseCase
import com.f0x1d.logfox.feature.logging.api.model.LogLine
import com.f0x1d.logfox.mcp.api.McpTool
import com.f0x1d.logfox.mcp.api.ToolResult
import com.f0x1d.logfox.mcp.api.model.McpLogLine
import com.f0x1d.logfox.mcp.impl.intOrNull
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber

/**
 * `wait_for_logs`: one request instead of a polling loop.
 *
 * An assistant that wants to see what happens "next" had to call `read_logs` every second;
 * each call is a full HTTP request plus a JSON round trip and, on the client side, another
 * model turn. This tool blocks server-side until a line newer than `since_id` shows up (or
 * the timeout expires) and returns just that window, so the whole wait costs one request.
 *
 * The implementation observes the buffer the app already fills: it never starts a second
 * logcat process, and it reuses the same O(log n) id lookup as `read_logs`.
 */
class WaitForLogsTool(
    private val getLogsSnapshotUseCase: GetLogsSnapshotUseCase,
    private val getLogsFlowUseCase: GetLogsFlowUseCase,
) : McpTool {

    override val name: String = "wait_for_logs"

    override val description: String =
        "Long-poll for new log lines: returns as soon as a line with id > since_id arrives, " +
            "or after timeout_ms. Saves a polling loop of read_logs calls - one request covers " +
            "the whole wait. Pass the previous last_id as since_id."

    override val inputSchema: JsonObject = JsonObject().apply {
        addProperty("type", "object")

        add(
            "properties",
            JsonObject().apply {
                add(
                    "since_id",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty(
                            "description",
                            "Only return lines with an id greater than this. Use the last_id " +
                                "returned by read_logs or a previous wait_for_logs.",
                        )
                    },
                )
                add(
                    "timeout_ms",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty(
                            "description",
                            "How long to wait for new lines (default: $DEFAULT_TIMEOUT_MS, max: $MAX_TIMEOUT_MS)",
                        )
                        addProperty("default", DEFAULT_TIMEOUT_MS)
                    },
                )
                add(
                    "count",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty("description", "Maximum number of lines to return (default: $DEFAULT_COUNT, max: $MAX_COUNT)")
                        addProperty("default", DEFAULT_COUNT)
                    },
                )
            },
        )
        add("required", JsonArray().apply { add("since_id") })
    }

    override val outputSchema: JsonObject = logWindowOutputSchema

    override suspend fun call(params: JsonObject): ToolResult = try {
        val sinceId = params.get("since_id")?.let { runCatching { it.asLong }.getOrNull() }
            ?: return ToolResult.Error("'since_id' is required and must be an integer.")

        val timeoutMs = (params.intOrNull("timeout_ms") ?: DEFAULT_TIMEOUT_MS).coerceIn(0, MAX_TIMEOUT_MS)
        val count = (params.intOrNull("count") ?: DEFAULT_COUNT).coerceIn(1, MAX_COUNT)

        val startedAt = System.currentTimeMillis()

        // A line may already be waiting - answer without subscribing at all
        var lines = window(getLogsSnapshotUseCase(), sinceId, count)
        var timedOut = false

        if (lines.isEmpty() && timeoutMs > 0) {
            // The flow is the same snapshot stream the UI uses, so this resolves on the next
            // buffer update instead of waking up on its own timer. firstOrNull (not first)
            // so an upstream that ends quietly is reported as a timeout, not as an error.
            val batch = withTimeoutOrNull(timeoutMs.toLong()) {
                getLogsFlowUseCase().firstOrNull { batch -> batch.isNotEmpty() && batch.last().id > sinceId }
            }

            if (batch != null) {
                lines = window(batch, sinceId, count)
            } else {
                timedOut = true
            }
        }

        val waitedMs = System.currentTimeMillis() - startedAt

        Timber.d("MCP wait_for_logs: since=$sinceId lines=${lines.size} waited=${waitedMs}ms timedOut=$timedOut")

        val structured = JsonObject().apply {
            addProperty("mode", "wait")
            addProperty("count", lines.size)
            lines.firstOrNull()?.let { addProperty("first_id", it.id) }
            lines.lastOrNull()?.let { addProperty("last_id", it.id) }
            addProperty("timed_out", timedOut)
            addProperty("waited_ms", waitedMs)
        }

        ToolResult.text(
            if (lines.isEmpty()) {
                "No new log lines after #$sinceId within ${waitedMs}ms."
            } else {
                buildString {
                    lines.forEachIndexed { index, line ->
                        if (index > 0) append('\n')

                        McpLogLine.appendFormatted(this, line)
                    }
                }
            },
            structured,
        )
    } catch (e: Exception) {
        Timber.e(e, "MCP wait_for_logs failed")
        ToolResult.Error("Failed to wait for logs: ${e.message}")
    }

    /** The last [count] lines newer than [sinceId]; a view of [lines], never a copy. */
    private fun window(lines: List<LogLine>, sinceId: Long, count: Int): List<LogLine> {
        val start = lines.firstIndexAfter(sinceId)

        if (start >= lines.size) return emptyList()

        val tail = lines.subList(start, lines.size)

        return if (tail.size <= count) tail else tail.subList(tail.size - count, tail.size)
    }

    private companion object {
        const val DEFAULT_TIMEOUT_MS = 5_000
        const val MAX_TIMEOUT_MS = 20_000

        const val DEFAULT_COUNT = 200
        const val MAX_COUNT = 1_000
    }
}
