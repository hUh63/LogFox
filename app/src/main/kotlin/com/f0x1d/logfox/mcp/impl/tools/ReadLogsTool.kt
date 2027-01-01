package com.f0x1d.logfox.mcp.impl.tools

import com.f0x1d.logfox.feature.logging.api.domain.GetLogsFlowUseCase
import com.f0x1d.logfox.feature.logging.api.domain.GetLogsSnapshotUseCase
import com.f0x1d.logfox.feature.logging.api.model.LogLine
import com.f0x1d.logfox.mcp.api.McpTool
import com.f0x1d.logfox.mcp.api.ToolResult
import com.f0x1d.logfox.mcp.api.model.McpLogLine
import com.f0x1d.logfox.mcp.impl.addSourceFilterSchema
import com.f0x1d.logfox.mcp.impl.addTimeRangeSchema
import com.f0x1d.logfox.mcp.impl.batchMatchIndices
import com.f0x1d.logfox.mcp.impl.LOG_TEXT_FORMAT_BUDGET_BYTES
import com.f0x1d.logfox.mcp.impl.LogQuerySpec
import com.f0x1d.logfox.mcp.impl.booleanOrNull
import com.f0x1d.logfox.mcp.impl.intOrNull
import com.f0x1d.logfox.mcp.impl.strictLongOrNull
import com.f0x1d.logfox.mcp.impl.takeLastMatching
import com.f0x1d.logfox.mcp.impl.takeLastMatchingBefore
import com.f0x1d.logfox.mcp.impl.takeMatchingFrom
import com.f0x1d.logfox.mcp.impl.toLogQuerySpec
import com.f0x1d.logfox.mcp.impl.stringOrNull
import com.f0x1d.logfox.mcp.impl.upperBound
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.withContext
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
            "Pass before_id (snapshot mode) to page backwards through older lines. " +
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
                    "before_id",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty(
                            "description",
                            "Snapshot mode only: return up to count matching lines strictly older " +
                                "than this id, in normal order (backwards paging: pass the page's " +
                                "first_id as the next before_id). Mutually exclusive with since_id.",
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
        // strict readers: a malformed cursor ("abc", 1.5) is a bad request, not "no filter" -
        // silently ignoring it used to return the newest rows as if polling had resumed
        val sinceId = params.strictLongOrNull("since_id")
        val beforeId = params.strictLongOrNull("before_id")

        if (beforeId != null) {
            if (sinceId != null) {
                return ToolResult.Error(
                    "since_id and before_id cannot be combined: use since_id to read forwards, before_id to page backwards.",
                    badRequest = true,
                )
            }
            if (mode != MODE_SNAPSHOT) {
                return ToolResult.Error(
                    "before_id is only supported in snapshot mode.",
                    badRequest = true,
                )
            }
        }

        val spec = params.toLogQuerySpec()
        val compact = params.booleanOrNull("compact")
        val waitMs = (params.intOrNull("wait_ms") ?: 0).coerceIn(0, MAX_WAIT_MS)

        // One line + context: what get_log_line used to be. Same snapshot, same formatting, so
        // keeping it here removes a tool without removing any capability.
        val lineId = params.strictLongOrNull("id")

        if (lineId != null) {
            if (beforeId != null) {
                return ToolResult.Error(
                    "id and before_id cannot be combined: id already selects one line.",
                    badRequest = true,
                )
            }

            return readById(
                id = lineId,
                contextLines = (params.intOrNull("context") ?: DEFAULT_CONTEXT).coerceIn(0, MAX_CONTEXT),
                compact = compact,
            )
        }

        // Snapshot filtering (regex per line) and text formatting are CPU work: run them on
        // Dispatchers.Default instead of pinning one of McpHttpServer's 16 work IO slots.
        withContext(Dispatchers.Default) {
            readWindow(
                mode = mode,
                count = count,
                sinceId = sinceId,
                beforeId = beforeId,
                waitMs = waitMs,
                spec = spec,
                compact = compact,
            )
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: IllegalArgumentException) {
        // Bad arguments (unknown level, bad regex, bad time window) are the caller's fault:
        // the REST alias then answers 400 instead of 500, so a gateway does not retry them
        ToolResult.Error(e.message ?: "Invalid arguments", badRequest = true)
    } catch (e: Exception) {
        Timber.e(e, "MCP read_logs failed (mode=${params.stringOrNull("mode")})")
        ToolResult.Error("Failed to read logs: ${e.message}")
    }

    private class FormattedWindow(
        val text: String,
        val keptCount: Int,
        val firstId: Long?,
        val lastId: Long?,
        val truncated: Boolean,
        val lastKeptLine: LogLine?,
    )

    private suspend fun readWindow(
        mode: String,
        count: Int,
        sinceId: Long?,
        beforeId: Long?,
        waitMs: Int,
        spec: LogQuerySpec,
        compact: Boolean,
    ): ToolResult {
        var timedOut = false
        var waitedMs = 0L
        var cursorReset = false
        var generation: Long? = null

        val lines: List<LogLine> = when (mode) {
            MODE_LIVE -> {
                val live = readLive(count, spec)
                cursorReset = live.reset
                generation = live.generation
                live.lines
            }

            MODE_DUMP -> {
                val snapshot = getLogsSnapshotUseCase()
                generation = snapshot.sessionGenerationOrNull()
                snapshot.takeLastMatching(1, spec)
            }

            else -> {
                val snapshot = getLogsSnapshotUseCase()
                generation = snapshot.sessionGenerationOrNull()

                if (sinceId == null && beforeId != null) {
                    snapshot.takeLastMatchingBefore(beforeId, count, spec)
                } else if (sinceId == null) {
                    snapshot.takeLastMatching(count, spec)
                } else if (waitMs > 0) {
                    val awaited = awaitAfter(sinceId, count, spec, waitMs)
                    timedOut = awaited.timedOut
                    waitedMs = awaited.waitedMs
                    cursorReset = awaited.reset
                    generation = awaited.generation
                    awaited.lines
                } else {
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

            return ToolResult.text(
                what,
                JsonObject().apply {
                    addProperty("mode", mode)
                    addProperty("count", 0)
                    if (cursorReset) addProperty("reset", true)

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
        }

        val formatted = formatWindowLines(lines, cursorReset, sinceId, compact)
        formatted.lastKeptLine?.let { rememberCursorLine(it, generation) }

        Timber.d("MCP read_logs formatted: kept=${formatted.keptCount} truncated=${formatted.truncated}")

        return ToolResult.text(
            formatted.text,
            JsonObject().apply {
                addProperty("mode", mode)
                addProperty("filter", spec.describe())
                addProperty("count", formatted.keptCount)
                if (cursorReset) addProperty("reset", true)
                if (formatted.truncated) addProperty("truncated", true)

                // first_id/last_id describe ONLY the lines actually present in text: feeding
                // last_id back as since_id resumes at the exact next line (no loss, no repeat).
                formatted.firstId?.let { addProperty("first_id", it) }
                formatted.lastId?.let { addProperty("last_id", it) }
            },
        )
    }

    private suspend fun formatWindowLines(
        lines: List<LogLine>,
        cursorReset: Boolean,
        sinceId: Long?,
        compact: Boolean,
    ): FormattedWindow {
        val builder = StringBuilder(minOf(lines.size * 96, OUTPUT_PRESIZE_CHARS))
        var usedBytes = 0
        var keptCount = 0
        var truncated = false
        var firstKeptId: Long? = null
        var lastKeptId: Long? = null
        var lastKeptLine: LogLine? = null

        val cursorNote = if (cursorReset) {
            buildString {
                append("Note: since_id #").append(sinceId)
                append(" is stale (the log buffer was cleared or restarted); ")
                append("the window below starts at the oldest buffered line.\n")
            }
        } else {
            null
        }

        if (cursorNote != null) {
            val note = cursorNote

            usedBytes += McpLogLine.jsonEscapedUtf8Length(note)
            builder.append(note)
        }

        var visited = 0

        for (line in lines) {
            if ((visited++ and 0xFF) == 0) currentCoroutineContext().ensureActive()

            val mark = builder.length
            if (keptCount > 0) builder.append('\n')
            val lineStart = builder.length

            if (compact) {
                McpLogLine.appendCompact(builder, line)
            } else {
                McpLogLine.appendFormatted(builder, line)
            }

            val lineBytes = McpLogLine.jsonEscapedUtf8Length(builder, lineStart, builder.length) +
                (if (keptCount > 0) NEWLINE_JSON_BYTES else 0)

            if (usedBytes + lineBytes > LOG_TEXT_FORMAT_BUDGET_BYTES) {
                builder.setLength(mark)
                truncated = true
                break
            }

            usedBytes += lineBytes
            if (keptCount == 0) firstKeptId = line.id
            lastKeptId = line.id
            lastKeptLine = line
            keptCount++
        }

        // Degenerate edge case of one single line larger than the whole text budget: return a
        // budget-sized prefix so the caller sees why, without claiming a complete line was kept.
        if (keptCount == 0 && lines.isNotEmpty()) {
            val single = StringBuilder(512)
            if (compact) {
                McpLogLine.appendCompact(single, lines.first())
            } else {
                McpLogLine.appendFormatted(single, lines.first())
            }

            val full = single.toString()
            val budget = (LOG_TEXT_FORMAT_BUDGET_BYTES - usedBytes).coerceAtLeast(0)
            val fitChars = McpLogLine.prefixFittingEscapedUtf8Budget(full, budget)

            builder.setLength(0)
            // setLength(0) also dropped the stale-cursor note while usedBytes still counted it:
            // keep the note (its bytes are already in usedBytes / subtracted from budget)
            if (cursorNote != null) builder.append(cursorNote)
            builder.append(full.substring(0, fitChars))
            truncated = true
            // The prefix is all the caller will get for this line, but the cursor must still
            // advance past it: leaving last_id null made since_id polling select the same
            // oversized line again and again (a livelock with no progress).
            lastKeptId = lines.first().id
            lastKeptLine = lines.first()
        }

        return FormattedWindow(
            text = builder.toString(),
            keptCount = keptCount,
            firstId = firstKeptId,
            lastId = lastKeptId,
            truncated = truncated,
            lastKeptLine = lastKeptLine,
        )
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
        val generation: Long? = null,
    )

    private suspend fun awaitAfter(
        sinceId: Long,
        count: Int,
        spec: LogQuerySpec,
        waitMs: Int,
    ): AwaitResult {
        val startedAt = System.currentTimeMillis()

        // Ids only grow within a generation, so an update that adds a handful of lines does not
        // have to re-scan the whole window: everything up to `scannedUpToId` was already inspected
        // (and rejected) by an earlier emission. The anchor row identity + sessionGeneration
        // check catches a clear/restart even when the refilled buffer already passed `sinceId`.
        var scannedUpToId = sinceId
        var reset = false
        var windowStart = 0
        var anchor: LogCursorAnchor? = null

        val batch = withTimeoutOrNull(waitMs.toLong()) {
            getLogsFlowUseCase().firstOrNull { lines ->
                if (lines.isEmpty()) return@firstOrNull false

                val gen = lines.sessionGenerationOrNull()
                val resolved = lines.resolveSince(sinceId, anchor = anchor, sessionGeneration = gen)

                if (resolved.second) {
                    // Cross-generation cursor: answer now from the oldest buffered line
                    reset = true
                    windowStart = 0
                    scannedUpToId = -1L
                    anchor = lines.last().toCursorAnchor(gen)
                    return@firstOrNull true
                }

                val start = resolved.first

                if (start >= lines.size) {
                    anchor = lines.last().toCursorAnchor(gen)
                    return@firstOrNull false
                }

                val from = if (scannedUpToId > sinceId) {
                    maxOf(start, lines.firstIndexAfter(scannedUpToId))
                } else {
                    start
                }

                anchor = lines.last().toCursorAnchor(gen)
                val upperExclusive = minOf(lines.size, spec.upperBound(lines))

                if (from >= upperExclusive) {
                    scannedUpToId = lines.last().id
                    return@firstOrNull false
                }

                scannedUpToId = lines.last().id

                // Only an empty spec (no filter at all) can return on backlog size alone. With
                // a non-empty spec, ending the wait on "too many lines arrived" reported
                // "No logs found" with timed_out=false while the client was still supposed to
                // wait; the native batch scan below handles large windows in one call.
                if (spec.isEmpty) {
                    windowStart = start
                    return@firstOrNull true
                }

                // Batch scan over the newly arrived window (limit = 1: only "is there a hit" is
                // asked): one native call instead of one JNI crossing per line. Null keeps the
                // per-line loop below (small window, JDK fast regex, missing library).
                val candidates = spec.batchMatchIndices(lines, from, upperExclusive, limit = 1)

                if (candidates != null) {
                    if (candidates.isNotEmpty()) {
                        windowStart = start
                        return@firstOrNull true
                    }

                    return@firstOrNull false
                }

                var visited = 0

                for (position in from until upperExclusive) {
                    if ((visited++ and 0x3FF) == 0) currentCoroutineContext().ensureActive()

                    if (spec.matches(lines[position])) {
                        windowStart = start
                        return@firstOrNull true
                    }
                }

                false
            }
        }

        val waitedMs = System.currentTimeMillis() - startedAt

        // A timeout must stay distinguishable from "nothing new exists": a client that polls
        // with wait_ms otherwise cannot tell a quiet app from a wait that ran out
        if (batch == null) return AwaitResult(emptyList(), timedOut = true, waitedMs = waitedMs)

        // `batch` is the exact emission whose predicate returned true, so windowStart indexes
        // it directly without a second resolveSince() that could disagree.
        val startIndex = if (reset) 0 else windowStart.coerceIn(0, batch.size)

        return AwaitResult(
            lines = batch.takeMatchingFrom(startIndex, count, spec),
            timedOut = false,
            waitedMs = waitedMs,
            reset = reset,
            generation = batch.sessionGenerationOrNull(),
        )
    }

    private class LiveResult(
        val lines: List<LogLine>,
        val reset: Boolean,
        val generation: Long?,
    )

    /**
     * Collects the next [count] log lines from the logging buffer that is already
     * shared with the app. Starting another terminal/logcat process here would
     * duplicate the logging session, so only new lines are observed.
     */
    private suspend fun readLive(count: Int, spec: LogQuerySpec): LiveResult {
        val collected = ArrayList<LogLine>(minOf(count, 64))
        var liveReset = false
        var lastGen: Long? = null

        withTimeoutOrNull(LIVE_TIMEOUT_MS) {
            var lastId: Long? = null
            var anchor: LogCursorAnchor? = null

            getLogsFlowUseCase()
                .transform { batch ->
                    val gen = batch.sessionGenerationOrNull()

                    if (batch.isEmpty()) {
                        if (lastId != null || anchor != null) liveReset = true
                        lastId = -1L
                        anchor = null
                        lastGen = gen ?: lastGen
                        return@transform
                    }

                    val previousLastId = lastId
                    val previousAnchor = anchor

                    if (previousLastId == null && previousAnchor == null) {
                        // First non-empty snapshot of this live window: remember its tail and
                        // only emit lines that arrive after it (existing live-read semantics).
                        lastId = batch.last().id
                        anchor = batch.last().toCursorAnchor(gen)
                        lastGen = gen
                        return@transform
                    }

                    val resolved = batch.resolveSince(
                        sinceId = previousLastId ?: -1L,
                        anchor = previousAnchor,
                        sessionGeneration = gen,
                    )

                    val start = if (resolved.second) {
                        // Anchor failed identity / generation check or ids restarted: emit the
                        // new buffer from its head instead of silently skipping lines 0..lastId.
                        liveReset = true
                        0
                    } else {
                        resolved.first
                    }

                    lastId = batch.last().id
                    anchor = batch.last().toCursorAnchor(gen)
                    lastGen = gen

                    if (start >= batch.size) return@transform

                    val upperExclusive = minOf(batch.size, spec.upperBound(batch)).coerceAtLeast(start)

                    // Same batch path as search_logs / log_stats: the candidates already passed
                    // the batched predicate and the remaining ones, so they are emitted as is.
                    val candidates = spec.batchMatchIndices(batch, start, upperExclusive)

                    if (candidates != null) {
                        for (index in candidates.indices) {
                            if ((index and 0x3FF) == 0) currentCoroutineContext().ensureActive()

                            emit(batch[candidates[index]])
                        }
                    } else {
                        var visited = 0

                        for (position in start until upperExclusive) {
                            if ((visited++ and 0x3FF) == 0) currentCoroutineContext().ensureActive()

                            val line = batch[position]
                            if (spec.matches(line)) emit(line)
                        }
                    }
                }
                .take(count)
                .collect { collected.add(it) }
        }

        return LiveResult(collected, liveReset, lastGen)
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

        /** Initial StringBuilder size cap for a formatted window (chars). */
        private const val OUTPUT_PRESIZE_CHARS = 32 * 1024

        /** JSON-escaped UTF-8 byte cost of one '\n' separator. */
        private const val NEWLINE_JSON_BYTES = 2
    }
}
