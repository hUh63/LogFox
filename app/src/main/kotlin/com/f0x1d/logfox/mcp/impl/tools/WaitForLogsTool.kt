package com.f0x1d.logfox.mcp.impl.tools

import com.f0x1d.logfox.feature.logging.api.domain.GetLogsFlowUseCase
import com.f0x1d.logfox.feature.logging.api.domain.GetLogsSnapshotUseCase
import com.f0x1d.logfox.feature.logging.api.model.LogLine
import com.f0x1d.logfox.mcp.api.McpTool
import com.f0x1d.logfox.mcp.api.ToolResult
import com.f0x1d.logfox.mcp.api.model.McpLogLine
import com.f0x1d.logfox.mcp.impl.countAfter
import com.f0x1d.logfox.mcp.impl.intOrNull
import com.f0x1d.logfox.mcp.impl.takeMatchingAfter
import com.f0x1d.logfox.mcp.impl.toLogQuerySpec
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
            "the whole wait. Pass the previous last_id as since_id. " +
            "Add level/tag/contains/regex to wait for a *matching* line instead of any line: " +
            "e.g. level=E to block until an error appears. The result reports how many new lines " +
            "were scanned and whether the wait timed out."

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
                add(
                    "level",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty("description", "Only wake up for this severity (letter V/D/I/W/E/F/S or the name)")
                    },
                )
                add(
                    "tag",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty("description", "Only wake up for lines whose tag contains this text (case-insensitive)")
                    },
                )
                add(
                    "contains",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty("description", "Only wake up for lines whose message contains this text (case-insensitive)")
                    },
                )
                add(
                    "regex",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty("description", "Only wake up for lines whose message matches this regex (case-insensitive, max $MAX_REGEX_LENGTH chars)")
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
        val spec = params.toLogQuerySpec()

        val startedAt = System.currentTimeMillis()

        // A matching line may already be waiting - answer without subscribing at all
        var snapshot = getLogsSnapshotUseCase()
        var lines = snapshot.takeMatchingAfter(sinceId, count, spec)
        var scanned = snapshot.countAfter(sinceId)
        var timedOut = false

        if (lines.isEmpty() && timeoutMs > 0) {
            // The flow is the same snapshot stream the UI uses, so this resolves on the next
            // buffer update instead of waking up on its own timer. firstOrNull (not first)
            // so an upstream that ends quietly is reported as a timeout, not as an error.
            val batch = withTimeoutOrNull(timeoutMs.toLong()) {
                getLogsFlowUseCase().firstOrNull { batch ->
                    if (batch.isEmpty()) return@firstOrNull false
                    if (batch.last().id <= sinceId) return@firstOrNull false

                    val start = batch.firstIndexAfter(sinceId)

                    // A huge backlog (the caller waited long, or ids were reset) is answered
                    // immediately instead of scanning the whole buffer here: the client asked
                    // for "what happened after #id", and holding the request would only make
                    // the answer older
                    if (batch.size - start > MAX_SCAN_PER_WAIT) return@firstOrNull true

                    // An unfiltered wait keeps the old behaviour: any new line wakes it up
                    if (spec.isEmpty) return@firstOrNull true

                    for (position in start until batch.size) {
                        if (spec.matches(batch[position])) return@firstOrNull true
                    }

                    false
                }
            }

            if (batch != null) {
                snapshot = batch
                lines = batch.takeMatchingAfter(sinceId, count, spec)
                scanned = batch.countAfter(sinceId)
            } else {
                timedOut = true
            }
        }

        val waitedMs = System.currentTimeMillis() - startedAt

        Timber.d(
            "MCP wait_for_logs: since=$sinceId filter=${spec.describe()} " +
                "lines=${lines.size} scanned=$scanned waited=${waitedMs}ms timedOut=$timedOut",
        )

        val structured = JsonObject().apply {
            addProperty("mode", "wait")
            addProperty("filter", spec.describe())
            addProperty("count", lines.size)
            addProperty("scanned", scanned)
            lines.firstOrNull()?.let { addProperty("first_id", it.id) }
            lines.lastOrNull()?.let { addProperty("last_id", it.id) }
            addProperty("timed_out", timedOut)
            addProperty("waited_ms", waitedMs)
        }

        val text = when {
            lines.isNotEmpty() -> buildString {
                lines.forEachIndexed { index, line ->
                    if (index > 0) append('\n')

                    McpLogLine.appendFormatted(this, line)
                }
            }

            timedOut -> {
                val what = if (spec.isEmpty) "No new log lines" else "No line matching ${spec.describe()}"

                "$what after #$sinceId within ${waitedMs}ms ($scanned new lines scanned)."
            }

            else -> "No line matching ${spec.describe()} after #$sinceId ($scanned new lines scanned)."
        }

        ToolResult.text(text, structured)
    } catch (e: Exception) {
        Timber.e(e, "MCP wait_for_logs failed")
        ToolResult.Error("Failed to wait for logs: ${e.message}")
    }

    private companion object {
        const val DEFAULT_TIMEOUT_MS = 5_000
        const val MAX_TIMEOUT_MS = 20_000

        /** Upper bound on backlog scanned inside a wait before answering immediately. */
        const val MAX_SCAN_PER_WAIT = 20_000

        const val MAX_REGEX_LENGTH = 512

        const val DEFAULT_COUNT = 200
        const val MAX_COUNT = 1_000
    }
}
