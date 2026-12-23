package com.f0x1d.logfox.mcp.impl.tools

import com.f0x1d.logfox.feature.logging.api.domain.GetLogsFlowUseCase
import com.f0x1d.logfox.feature.logging.api.domain.GetLogsSnapshotUseCase
import com.f0x1d.logfox.feature.logging.api.model.LogLine
import com.f0x1d.logfox.mcp.api.McpTool
import com.f0x1d.logfox.mcp.api.ToolResult
import com.f0x1d.logfox.mcp.api.model.McpLogLine
import com.f0x1d.logfox.mcp.impl.addSourceFilterSchema
import com.f0x1d.logfox.mcp.impl.addTimeRangeSchema
import com.f0x1d.logfox.mcp.impl.LogQuerySpec
import com.f0x1d.logfox.mcp.impl.intOrNull
import com.f0x1d.logfox.mcp.impl.takeLastMatching
import com.f0x1d.logfox.mcp.impl.takeMatchingAfter
import com.f0x1d.logfox.mcp.impl.takeMatchingFrom
import com.f0x1d.logfox.mcp.impl.toLogQuerySpec
import com.f0x1d.logfox.mcp.impl.stringOrNull
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.util.Locale

/**
 * `read_logs` tool: reads Android logcat logs.
 */
class ReadLogsTool(
    private val getLogsSnapshotUseCase: GetLogsSnapshotUseCase,
    private val getLogsFlowUseCase: GetLogsFlowUseCase,
) : McpTool {

    override val name: String = "read_logs"

    override val description: String =
        "Read Android logcat logs. Use mode='snapshot' to get buffered logs, " +
            "mode='live' to capture new logs for a few seconds, or mode='dump' for the last single log line. " +
            "Returns formatted log lines as text, one per line, each starting with #id " +
            "(pass the highest #id back as since_id to poll incrementally). " +
            "To wait for new output, pass since_id together with wait_ms: the call long-polls " +
            "server-side, so one request replaces a polling loop. " +
            "With since_id, a backlog larger than count is returned from its oldest unseen line, " +
            "so repeated polls see every line in order (use the returned last_id as the next since_id). " +
            "Pass id (+context) to read one specific line with its surroundings instead of a window. " +
            "level/tag/contains/regex filter server-side; compact drops uid/pid/tid/package from the text. " +
            "Line format: #id UID PID TID Package Level/Tag: Content"

    override val inputSchema: JsonObject = JsonObject().apply {
        addProperty("type", "object")
        add(
            "properties",
            JsonObject().apply {
                add(
                    "mode",
                    JsonObject().apply {
                        addProperty("type", "string")
                        add(
                            "enum",
                            JsonArray().apply {
                                add("snapshot")
                                add("live")
                                add("dump")
                            },
                        )
                        addProperty(
                            "description",
                            "snapshot: get recent buffered logs (default); " +
                                "live: capture new logs for a few seconds; dump: last single log line",
                        )
                        addProperty("default", "snapshot")
                    },
                )
                add(
                    "count",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty("description", "Maximum number of log lines to return (default: 100, max: $MAX_COUNT)")
                        addProperty("default", 100)
                    },
                )
                add(
                    "since_id",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty(
                            "description",
                            "Only return lines with an id greater than this. Pass the highest id you " +
                                "have already seen to poll incrementally instead of re-reading the tail.",
                        )
                    },
                )
                add(
                    "level",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty("description", "Only return this severity (letter V/D/I/W/E/F/S or the name)")
                    },
                )
                add(
                    "wait_ms",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty(
                            "description",
                            "With since_id: long-poll server-side until a line newer than since_id " +
                                "appears (max $MAX_WAIT_MS ms). Replaces polling loops and the old " +
                                "wait_for_logs tool.",
                        )
                        addProperty("default", 0)
                    },
                )
                add(
                    "tag",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty("description", "Only return lines whose tag contains this text (case-insensitive)")
                    },
                )
                add(
                    "contains",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty("description", "Only return lines whose message contains this text (case-insensitive)")
                    },
                )
                add(
                    "regex",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty("description", "Only return lines whose message matches this regex (case-insensitive)")
                    },
                )
                add(
                    "id",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty(
                            "description",
                            "Read one specific line by id (with 'context' lines on each side, the " +
                                "line itself prefixed with '>') instead of a window. Ids come from " +
                                "read_logs, search_logs or notes.",
                        )
                    },
                )
                add(
                    "context",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty("description", "Lines of context around 'id' (default $DEFAULT_CONTEXT, max $MAX_CONTEXT)")
                        addProperty("default", DEFAULT_CONTEXT)
                    },
                )
                add(
                    "compact",
                    JsonObject().apply {
                        addProperty("type", "boolean")
                        addProperty(
                            "description",
                            "Omit uid/pid/tid/package from the text output (structured rows keep " +
                                "every field). Cuts the response size by roughly a third when only " +
                                "tag and message matter.",
                        )
                        addProperty("default", false)
                    },
                )
            },
        )
        addTimeRangeSchema()
        addSourceFilterSchema()
    }

    override val outputSchema: JsonObject = logWindowOutputSchema

    /** `wait_ms` / `mode=live` block for seconds: admitted against the long-poll budget. */
    override val isLongPolling: Boolean = true

    override suspend fun call(params: JsonObject): ToolResult = try {
        // An unknown mode used to fall into the snapshot branch silently: a client that asked
        // for "stream" got one snapshot and no hint that its argument was ignored
        val modeText = params.stringOrNull("mode")?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
        val mode = when (modeText) {
            null -> MODE_SNAPSHOT
            MODE_SNAPSHOT, MODE_LIVE, MODE_DUMP -> modeText
            else -> return ToolResult.Error(
                "Unknown mode '$modeText'. Use $MODE_SNAPSHOT, $MODE_LIVE or $MODE_DUMP.",
                badRequest = true,
            )
        }
        val count = (params.intOrNull("count") ?: DEFAULT_COUNT).coerceIn(1, MAX_COUNT)
        val sinceId = params.get("since_id")?.let { runCatching { it.asLong }.getOrNull() }
        val spec = params.toLogQuerySpec()
        val compact = params.get("compact")?.let { runCatching { it.asBoolean }.getOrNull() } ?: false
        val waitMs = (params.intOrNull("wait_ms") ?: 0).coerceIn(0, MAX_WAIT_MS)

        // One line + context: what get_log_line used to be. Same snapshot, same formatting, so
        // keeping it here removes a tool without removing any capability.
        val lineId = params.get("id")?.let { runCatching { it.asLong }.getOrNull() }

        if (lineId != null) {
            return readById(
                id = lineId,
                contextLines = (params.intOrNull("context") ?: DEFAULT_CONTEXT).coerceIn(0, MAX_CONTEXT),
                compact = compact,
            )
        }

        var timedOut = false
        var waitedMs = 0L

        // True when the caller's since_id belongs to a previous buffer (clear_logs or a
        // collection restart renumbers the buffer from 0). The answer then starts at the oldest
        // buffered line and says so, instead of claiming that nothing is new.
        var cursorReset = false

        val lines = when (mode) {
            MODE_LIVE -> readLive(count, spec)
            MODE_DUMP -> getLogsSnapshotUseCase().takeLastMatching(1, spec)
            else -> {
                val snapshot = getLogsSnapshotUseCase()

                // Incremental polling: ids are strictly increasing, so a caller can pass the
                // last id it saw and only get what arrived since. A binary search keeps the
                // cost at O(log n) instead of filtering (copying) the buffer.
                //
                // A backlog larger than `count` is delivered from its *beginning*
                // (`start until start + count`). Taking the tail of the unseen window - what
                // takeLast did here - silently skipped everything in the middle whenever more
                // than `count` lines arrived between two polls, so a polling client lost logs
                // and could never catch up.
                // Both directions walk only the rows they return: newest-first from the tail
                // for a plain read, and from the unseen start for a poll. Filtering (level/tag/
                // message) happens inside the same pass, so a "only errors" request never
                // materialises the lines it rejects.
                if (sinceId == null) {
                    snapshot.takeLastMatching(count, spec)
                } else if (waitMs > 0) {
                    // Long poll: answer immediately when a backlog already matches, otherwise
                    // block on the buffer flow until a matching line arrives or the wait expires
                    awaitAfter(sinceId, count, spec, waitMs).also { awaited ->
                        timedOut = awaited.timedOut
                        waitedMs = awaited.waitedMs
                        cursorReset = awaited.reset
                    }.lines
                } else {
                    // The cursor is resolved once and tells us whether it is still valid: after a
                    // clear the ids restart at 0, so `id > since_id` matched nothing forever and
                    // the tool answered "No logs found" for a buffer full of unseen lines
                    val resolved = snapshot.resolveSince(sinceId)
                    cursorReset = resolved.second

                    snapshot.takeMatchingFrom(resolved.first, count, spec)
                }
            }
        }

        Timber.d("MCP read_logs: mode=$mode, count=${lines.size}")

        if (lines.isEmpty()) {
            val anchorId = sinceId?.toString() ?: "-"

            val what = when {
                // Never report "no new logs" for a cursor that cannot match anything any more
                cursorReset -> "Cursor #$anchorId is stale: the log buffer was cleared or " +
                    "restarted, so no buffered line is newer than it (reset=true). " +
                    "Re-read without since_id to get the current buffer."

                timedOut -> {
                    val filtered = if (spec.isEmpty) "No new log lines" else "No line matching ${spec.describe()}"

                    "$filtered after #$anchorId within ${waitedMs}ms."
                }

                else -> "No logs found (mode=$mode)."
            }

            ToolResult.text(
                what,
                JsonObject().apply {
                    addProperty("mode", mode)
                    addProperty("count", 0)
                    if (cursorReset) addProperty("reset", true)

                    // Without the current window a client cannot tell "nothing new yet" from
                    // "your since_id was evicted", which is the usual reason a poll looks stuck
                    val buffer = getLogsSnapshotUseCase()

                    addProperty("buffer_size", buffer.size)

                    buffer.firstOrNull()?.let { addProperty("buffer_first_id", it.id) }
                    buffer.lastOrNull()?.let { addProperty("buffer_last_id", it.id) }

                    if (waitMs > 0) {
                        addProperty("timed_out", timedOut)
                        addProperty("waited_ms", waitedMs)
                    }
                },
            )
        } else {
            // Building one StringBuilder beats a McpLogLine + a formatted String per line:
            // a 2000-line response used to allocate ~4000 short-lived objects
            ToolResult.text(
                buildString {
                    if (cursorReset) {
                        append("Note: since_id #").append(sinceId)
                        append(" is stale (the log buffer was cleared or restarted); ")
                        append("the window below starts at the oldest buffered line.\n")
                    }

                    lines.forEachIndexed { index, line ->
                        if (index > 0) append('\n')

                        if (compact) {
                            McpLogLine.appendCompact(this, line)
                        } else {
                            McpLogLine.appendFormatted(this, line)
                        }
                    }
                },
                JsonObject().apply {
                    addProperty("mode", mode)
                    addProperty("filter", spec.describe())
                    addProperty("count", lines.size)
                    if (cursorReset) addProperty("reset", true)

                    // Lets a client poll incrementally with since_id without parsing text
                    addProperty("first_id", lines.first().id)
                    addProperty("last_id", lines.last().id)
                },
            )
        }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: IllegalArgumentException) {
        // Bad arguments (unknown level, bad regex) are the caller's fault: the REST alias then
        // answers 400 instead of 500, so a gateway does not retry them
        ToolResult.Error(e.message ?: "Invalid arguments", badRequest = true)
    } catch (e: Exception) {
        Timber.e(e, "MCP read_logs failed (mode=${params.stringOrNull("mode")})")
        ToolResult.Error("Failed to read logs: ${e.message}")
    }

    /**
     * Waits up to [waitMs] for a line newer than [sinceId] that matches [spec], then returns the
     * matching window from there.
     *
     * This is the old `wait_for_logs` tool folded into `read_logs`: same buffer, same id lookup,
     * same filter, one code path and one schema instead of two.
     */
    private class AwaitResult(
        val lines: List<LogLine>,
        val timedOut: Boolean,
        val waitedMs: Long,
        val reset: Boolean = false,
    )

    private suspend fun awaitAfter(
        sinceId: Long,
        count: Int,
        spec: LogQuerySpec,
        waitMs: Int,
    ): AwaitResult {
        val startedAt = System.currentTimeMillis()

        // Ids only grow, so an update that adds a handful of lines does not have to re-scan the
        // whole window: everything up to `scannedUpToId` was already inspected (and rejected) by
        // an earlier emission. Without this, a filtered wait re-walked up to MAX_SCAN_PER_WAIT
        // lines on every single buffer update - several times per second on a busy device.
        var scannedUpToId = sinceId
        var reset = false

        val batch = withTimeoutOrNull(waitMs.toLong()) {
            // The flow is the same snapshot stream the UI uses, so this resolves on the next
            // buffer update instead of polling on a timer. firstOrNull (not first) so an
            // upstream that ends quietly is reported as a timeout rather than an error.
            getLogsFlowUseCase().firstOrNull { lines ->
                if (lines.isEmpty()) return@firstOrNull false

                val resolved = lines.resolveSince(sinceId)

                if (resolved.second) {
                    // The buffer was cleared / restarted: the cursor belongs to the previous
                    // buffer and every buffered line is new for the caller, so answer now
                    // instead of waiting out the whole wait_ms for a line that can never arrive
                    reset = true
                    return@firstOrNull true
                }

                val start = resolved.first

                // Nothing newer than what an earlier update already inspected
                if (start >= lines.size) return@firstOrNull false

                val from = if (scannedUpToId > sinceId) lines.firstIndexAfter(scannedUpToId) else start

                if (from >= lines.size) return@firstOrNull false

                scannedUpToId = lines.last().id

                // A huge backlog is answered immediately instead of scanning it here: the
                // caller asked for "what happened after #id", and holding the request would only
                // make the answer older. With a filter, only the bounded window is checked: a
                // backlog without any match must not answer "done" (empty result, timed_out=false
                // made a polling client retry in a tight loop)
                // A huge backlog is answered immediately for filtered requests too. The old
                // filtered branch returned false when nothing matched inside the first 20k
                // lines, so with a match only beyond that window every poll timed out and the
                // caller re-sent the same since_id forever
                if (lines.size - start > MAX_SCAN_PER_WAIT) return@firstOrNull true

                if (spec.isEmpty) return@firstOrNull true

                for (position in from until lines.size) {
                    if (spec.matches(lines[position])) return@firstOrNull true
                }

                false
            }
        }

        val waitedMs = System.currentTimeMillis() - startedAt

        // A timeout must stay distinguishable from "nothing new exists": a client that polls
        // with wait_ms otherwise cannot tell a quiet app from a wait that ran out
        if (batch == null) return AwaitResult(emptyList(), timedOut = true, waitedMs = waitedMs)

        return AwaitResult(
            // takeMatchingAfter resolves the same stale cursor to index 0, so a reset window
            // starts at the oldest buffered line
            lines = batch.takeMatchingAfter(sinceId, count, spec),
            timedOut = false,
            waitedMs = waitedMs,
            reset = reset,
        )
    }

    /**
     * Collects the next [count] log lines from the logging buffer that is already
     * shared with the app. Starting another terminal/logcat process here would
     * duplicate the logging session, so only new lines are observed.
     */
    private suspend fun readLive(count: Int, spec: LogQuerySpec): List<LogLine> {
        // The timeout only ends the wait: the lines collected so far are the answer.
        // `withTimeoutOrNull { ...take(count).toList() } ?: emptyList()` threw them away, and
        // since `take(count)` only completes when `count` matches arrived, a quiet 5 s window
        // with the default count=100 practically always returned an empty list.
        val collected = ArrayList<LogLine>(minOf(count, 64))

        withTimeoutOrNull(LIVE_TIMEOUT_MS) {
            // Line ids are strictly increasing, so "new" means "id > the last id we saw". The
            // previous implementation built a Set of every id on every tick (tens of thousands of
            // longs, several times per second while a live read is open); walking the tail is O(new).
            var lastId: Long? = null

            getLogsFlowUseCase()
                .map { lines ->
                    val last = lastId

                    if (last == null) {
                        lastId = lines.lastOrNull()?.id

                        emptyList()
                    } else {
                        // A clear + restart resets ids to 0, so "id > last" would never match again
                        // and a live read would silently return nothing for its whole window
                        if (lines.isNotEmpty() && lines.last().id < last) lastId = lines.first().id - 1

                        val floor = lastId ?: last
                        val fresh = lines.takeLastWhile { it.id > floor }

                        if (fresh.isNotEmpty()) lastId = fresh.last().id

                        fresh
                    }
                }
                .filter { it.isNotEmpty() }
                .transform { lines ->
                    lines.forEach { line -> if (spec.matches(line)) emit(line) }
                }
                .take(count)
                .collect { collected.add(it) }
        }

        return collected
    }

    /** One buffered line plus [contextLines] around it, the target marked with `>`. */
    private suspend fun readById(id: Long, contextLines: Int, compact: Boolean): ToolResult {
        val lines = getLogsSnapshotUseCase()
        val index = lines.indexOfLogId(id)

        if (index < 0) {
            return ToolResult.text(
                "No log line with id=$id in the current buffer (it may have been evicted).",
                JsonObject().apply {
                    addProperty("found", false)
                    addProperty("id", id)
                },
            )
        }

        val from = (index - contextLines).coerceAtLeast(0)
        val to = (index + contextLines).coerceAtMost(lines.lastIndex)

        return ToolResult.text(
            buildString {
                for (position in from..to) {
                    if (position > from) append('\n')
                    if (position == index) append("> ")

                    if (compact) {
                        McpLogLine.appendCompact(this, lines[position])
                    } else {
                        McpLogLine.appendFormatted(this, lines[position])
                    }
                }
            },
            JsonObject().apply {
                addProperty("found", true)
                addProperty("id", id)
                addProperty("from_id", lines[from].id)
                addProperty("to_id", lines[to].id)
                addProperty("count", to - from + 1)
            },
        )
    }

    companion object {
        private const val DEFAULT_CONTEXT = 5
        private const val MAX_CONTEXT = 50

        private const val MODE_SNAPSHOT = "snapshot"
        private const val MODE_LIVE = "live"
        private const val MODE_DUMP = "dump"

        private const val DEFAULT_COUNT = 100
        private const val MAX_COUNT = 2_000

        private const val LIVE_TIMEOUT_MS = 5000L

        /** Upper bound for wait_ms: a tool call must not outlive the client's own timeout. */
        private const val MAX_WAIT_MS = 20_000

        /** Upper bound on backlog inspected inside a wait before answering immediately. */
        private const val MAX_SCAN_PER_WAIT = 20_000
    }
}
