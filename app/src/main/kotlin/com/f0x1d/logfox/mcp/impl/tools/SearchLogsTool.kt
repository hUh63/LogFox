package com.f0x1d.logfox.mcp.impl.tools

import com.f0x1d.logfox.feature.logging.api.domain.GetLogsSnapshotUseCase
import com.f0x1d.logfox.feature.logging.api.model.LogLine
import com.f0x1d.logfox.mcp.api.McpTool
import com.f0x1d.logfox.mcp.api.ToolResult
import com.f0x1d.logfox.mcp.api.model.McpLogLine
import com.f0x1d.logfox.mcp.impl.LOG_TEXT_FORMAT_BUDGET_BYTES
import com.f0x1d.logfox.mcp.impl.LogQuerySpec
import com.f0x1d.logfox.mcp.impl.addSourceFilterSchema
import com.f0x1d.logfox.mcp.impl.addTimeRangeSchema
import com.f0x1d.logfox.mcp.impl.batchMatchIndices
import com.f0x1d.logfox.mcp.impl.booleanOrNull
import com.f0x1d.logfox.mcp.impl.compileRegexPattern
import com.f0x1d.logfox.mcp.impl.intOrNull
import com.f0x1d.logfox.mcp.impl.strictLongOrNull
import com.f0x1d.logfox.mcp.impl.lowerBound
import com.f0x1d.logfox.mcp.impl.parseLevelField
import com.f0x1d.logfox.mcp.impl.parseLogLevel
import com.f0x1d.logfox.mcp.impl.parseSourceFilters
import com.f0x1d.logfox.mcp.impl.parseTimeRange
import com.f0x1d.logfox.mcp.impl.stringOrNull
import com.f0x1d.logfox.mcp.impl.upperBound
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.util.Locale
import java.util.TreeSet

/**
 * `search_logs`: filters the in-memory buffer by text / level / tag and returns only matches.
 *
 * `read_logs` returns the tail; this returns "everything that mentions X", which is what an
 * assistant usually needs and avoids shipping tens of thousands of irrelevant lines.
 */
class SearchLogsTool(
    private val getLogsSnapshotUseCase: GetLogsSnapshotUseCase,
) : McpTool {

    override val name: String = "search_logs"

    override val description: String =
        "Search the buffered logs. Filters by case-insensitive substring (or regex when regex=true), " +
            "optionally by exact level (V/D/I/W/E/F/S), tag substring, min_level, time range " +
            "(from_ms / to_ms / span_ms) and source (package / pid / tid / uid) - the same " +
            "filters read_logs and log_stats accept. " +
            "Pass since_id to search only lines newer than what you have already seen. " +
            "Pass context=1..3 to include the lines surrounding each match (indented, so a " +
            "single call is enough to see what led up to an error instead of reading line by line). " +
            "Returns matching lines (each prefixed with #id, usable with read_logs id=) plus how " +
            "many lines were scanned and how many matched."

    override val inputSchema: JsonObject = JsonObject().apply {
        addProperty("type", "object")

        add(
            "properties",
            JsonObject().apply {
                add(
                    "query",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty("description", "Text to look for. Empty is allowed if level or tag is set.")
                    },
                )
                add(
                    "level",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty("description", "Only lines with this level letter (V, D, I, W, E, F, S)")
                    },
                )
                add(
                    "tag",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty("description", "Only lines whose tag contains this text (case-insensitive)")
                    },
                )
                add(
                    "regex",
                    JsonObject().apply {
                        // Accepted as a boolean flag or as a pattern string (the sibling tools
                        // take a string); a strict client that only sees "boolean" would drop
                        // the string form from its generated schema
                        add(
                            "oneOf",
                            JsonArray().apply {
                                add(JsonObject().apply { addProperty("type", "boolean") })
                                add(JsonObject().apply { addProperty("type", "string") })
                            },
                        )
                        addProperty(
                            "description",
                            "Treat query as a Kotlin/Java regular expression. A string value is " +
                                "accepted as a regex pattern (same meaning as in search_logs' " +
                                "sibling tools read_logs / log_stats / log_timeline).",
                        )
                        addProperty("default", false)
                    },
                )
                add(
                    "use_regex",
                    JsonObject().apply {
                        addProperty("type", "boolean")
                        addProperty("description", "Same as regex=true: treat query as an expression")
                        addProperty("default", false)
                    },
                )
                add(
                    "count",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty("description", "Maximum number of matches (default 100, max $MAX_COUNT)")
                        addProperty("default", 100)
                    },
                )
                add(
                    "count_all",
                    JsonObject().apply {
                        addProperty("type", "boolean")
                        addProperty(
                            "description",
                            "Scan the whole buffer so 'matched' is the exact total (slower: " +
                                "default stops after count+1 matches and reports truncated=true)",
                        )
                        addProperty("default", false)
                    },
                )
                add(
                    "since_id",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty(
                            "description",
                            "Only search lines with an id greater than this. Use the last id you " +
                                "already saw to search incrementally instead of rescanning the buffer.",
                        )
                    },
                )
                add(
                    "context",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty(
                            "description",
                            "Lines of context around each match (0-3, default 0). Context lines " +
                                "are indented by two spaces; matches are not.",
                        )
                        addProperty("default", 0)
                    },
                )
            },
        )

        // query is not required: level and/or tag alone are a valid search
        addTimeRangeSchema()
        addSourceFilterSchema()
    }

    override val outputSchema: JsonObject = searchOutputSchema

    override suspend fun call(params: JsonObject): ToolResult = try {
        val query = params.stringOrNull("query").orEmpty()
        val levelText = params.stringOrNull("level")?.trim()?.uppercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
        val tagQuery = params.stringOrNull("tag")?.trim()?.takeIf { it.isNotEmpty() }
        // regex as a boolean is this tool's original flag; a string is a pattern, like in the
        // other log tools. use_regex spells the flag unambiguously.
        val regexElement = params.get("regex")
        val regexString = regexElement
            ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
            ?.let { runCatching { it.asString }.getOrNull() }
            ?.takeIf { it.isNotEmpty() }
        val legacyRegex = runCatching { regexElement?.asBoolean }.getOrNull() ?: false
        val useRegex = (params.booleanOrNull("use_regex", false) || legacyRegex) || regexString != null
        if (regexString != null && query.isNotBlank()) {
            return ToolResult.Error(
                "Pass either 'query' (text) or 'regex' (pattern), not both",
                badRequest = true,
            )
        }
        val pattern = regexString ?: query
        val count = (params.intOrNull("count") ?: DEFAULT_COUNT).coerceIn(1, MAX_COUNT)
        val countAll = params.booleanOrNull("count_all", false)
        val sinceId = params.strictLongOrNull("since_id")
        val contextLines = (params.intOrNull("context") ?: 0).coerceIn(0, MAX_CONTEXT)

        val level = levelText?.let { text ->
            parseLogLevel(text) ?: return ToolResult.Error("Unknown level: $levelText", badRequest = true)
        }

        // Parse the shared filters first (min_level, strict time range, sources). Invalid values
        // throw IllegalArgumentException which the outer catch maps to badRequest=true (HTTP 400).
        val minLevel = params.parseLevelField("min_level")
        val (fromMs, toMs) = params.parseTimeRange()
        val source = params.parseSourceFilters()

        // One pattern compiler for every tool: the length cap and the linear-engine choice live
        // in LogQuerySpec, so search_logs cannot drift from read_logs / log_stats.
        val compiledRegex = if (useRegex) compileRegexPattern(pattern) else null

        val spec = LogQuerySpec(
            level = level,
            tag = tagQuery,
            // A blank query with level/tag set is a valid search: no content predicate at all
            contains = if (useRegex) null else pattern.takeIf { it.isNotEmpty() },
            regex = compiledRegex,
            minLevel = minLevel,
            fromTime = fromMs,
            toTime = toMs,
            packageName = source.packageName,
            pid = source.pid,
            tid = source.tid,
            uid = source.uid,
        )

        // Guard on the parsed spec, not raw JSON key presence: "package": "   ", "min_level": " "
        // or "from_ms": null all parse to no filter and must never become a full-buffer scan.
        if (spec.isEmpty) {
            return ToolResult.Error("Provide at least one of query, level or tag", badRequest = true)
        }

        var cursorReset = false

        // No more candidates than the answer can use (+1 to detect truncation): the batch scan
        // used to allocate an IntArray as long as the whole window even for count=20
        val batchLimit = if (countAll) Int.MAX_VALUE else count + 1

        val result = withContext(Dispatchers.Default) {
            val lines = getLogsSnapshotUseCase()

            // Incremental search: skip everything the caller has already seen instead of
            // scanning the whole buffer again on every poll (O(log n) start index).
            val resolved = if (sinceId == null) 0 to false else lines.resolveSince(sinceId)
            val start = resolved.first
            cursorReset = resolved.second

            var matched = 0
            var returnedMatches = 0
            var truncated = false
            var budgetExceeded = false
            var usedBytes = 0

            val builder = StringBuilder(minOf(count * 120, OUTPUT_PRESIZE_CHARS) + HEADER_RESERVE_CHARS)

            // With context the rows must come out in buffer order and without duplicates, so
            // positions are collected and emitted afterwards instead of appending inline
            val picked: TreeSet<Int>? = if (contextLines > 0) TreeSet() else null
            val matchIds: HashSet<Long>? = if (contextLines > 0) HashSet() else null

            val lower = spec.lowerBound(lines, start)
            val upperExclusive = minOf(lines.size, spec.upperBound(lines))

            // One native batch scan over the whole window when the filter has a linear regex:
            // the candidates are selected in a single JNI call and only those are checked
            // against the remaining predicates, instead of one JNI match call per line.
            // Null (fast JDK pattern, missing library, small window) keeps the per-line path.
            val candidates = spec.batchMatchIndices(lines, lower, upperExclusive, limit = batchLimit)
            val candidateRest = if (candidates != null) spec.withoutBatched() else null
            var candidateCursor = 0

            var visited = 0

            for (position in lower until upperExclusive) {
                if ((position and CANCEL_CHECK_MASK) == 0) currentCoroutineContext().ensureActive()

                if (candidates != null) {
                    while (candidateCursor < candidates.size && candidates[candidateCursor] < position) {
                        candidateCursor++
                    }

                    // The native batch scan stopped at its limit: once every candidate has been
                    // consumed no later position can match. Without this the loop kept spinning
                    // over the rest of the window (tens of thousands of rows) whenever some
                    // candidates were rejected by the remaining predicates.
                    if (candidateCursor >= candidates.size) break
                }

                visited++
                val line = lines[position]

                val matchedLine = if (candidates != null) {
                    if (candidates[candidateCursor] == position) {
                        candidateRest!!.matches(line)
                    } else {
                        false
                    }
                } else {
                    spec.matches(line)
                }

                if (!matchedLine) continue

                matched++

                if (picked != null) {
                    // Context mode: collect positions for the first `count` matches (bounded),
                    // text is emitted and budget-checked below.
                    if (matched <= count) {
                        matchIds?.add(line.id)

                        val from = (position - contextLines).coerceAtLeast(lower)
                        val to = (position + contextLines).coerceAtMost(upperExclusive - 1)

                        for (index in from..to) picked.add(index)
                    } else if (!countAll) {
                        truncated = true
                        matched = count + 1
                        break
                    }
                } else if (matched <= count && !budgetExceeded) {
                    // contextLines == 0: format inline with per-line rollback on byte budget
                    val mark = builder.length
                    appendLine(builder, line)
                    val cost = McpLogLine.jsonEscapedUtf8Length(builder, mark, builder.length)

                    if (usedBytes + cost > LOG_TEXT_FORMAT_BUDGET_BYTES) {
                        builder.setLength(mark)
                        budgetExceeded = true
                        truncated = true

                        if (!countAll) {
                            // `matched` is now returnedMatches + 1 (the extra match that did not
                            // fit); truncated=true tells the client the scan stopped early.
                            break
                        }
                    } else {
                        usedBytes += cost
                        returnedMatches++
                    }
                } else if (!countAll && matched > count) {
                    // Everything the caller asked for is already found: no need to pay O(N) for
                    // the rest of the buffer (search_logs is the most-polled tool)
                    truncated = true
                    matched = count + 1
                    break
                }
                // count_all == true and (matched > count or budgetExceeded): keep counting
                // `matched` exactly over the whole window without allocating any more text.
            }

            var emittedContext = 0

            if (picked != null) {
                var visitedPicked = 0

                for (position in picked) {
                    if ((visitedPicked++ and 0xFF) == 0) currentCoroutineContext().ensureActive()

                    // Belt and braces: no context line may ever escape the to_ms window
                    if (position !in lower until upperExclusive) continue

                    val line = lines[position]
                    val mark = builder.length

                    // The indent is the only difference between a match and its surroundings
                    if (matchIds?.contains(line.id) != true) builder.append(CONTEXT_INDENT)

                    appendLine(builder, line)
                    val cost = McpLogLine.jsonEscapedUtf8Length(builder, mark, builder.length)

                    if (usedBytes + cost > LOG_TEXT_FORMAT_BUDGET_BYTES) {
                        builder.setLength(mark)
                        budgetExceeded = true
                        truncated = true
                        break
                    }

                    usedBytes += cost
                    emittedContext++
                }
            }

            // What was actually visited: the loop stops early once the answer is full, and
            // reporting the whole window there overstated the work (and hid the early exit)
            val scanned = visited
            // `returned` counts the rows actually present in text, matching `returned` to text.
            val returned = if (picked != null) emittedContext else returnedMatches

            // Trim the last newline in place and prepend the header into the SAME StringBuilder:
            // no `toString().trimEnd()` copy and no outer `buildString` full-body copy - only one
            // `toString()` at the very end.
            if (builder.isNotEmpty() && builder[builder.length - 1] == '\n') {
                builder.setLength(builder.length - 1)
            }

            val header = StringBuilder(HEADER_RESERVE_CHARS).apply {
                append("scanned=").append(scanned)
                append(" matched=").append(matched)
                append(" returned=").append(returned)
                if (truncated) append(" truncated=true (pass count_all=true for the exact total)")
            }

            // StringBuilder.insert(int, CharSequence) reads the header directly: the old
            // "$header\n" interpolation allocated a second copy of the whole header on every call
            if (builder.isNotEmpty()) header.append('\n')

            builder.insert(0, header)

            SearchResult(
                scanned = scanned,
                matched = matched,
                returned = returned,
                text = builder.toString(),
                truncated = truncated,
            )
        }

        val (scanned, matched, returned, text, truncated) = result

        Timber.d("MCP search_logs: scanned=$scanned matched=$matched returned=$returned truncated=$truncated")

        val structured = JsonObject().apply {
            addProperty("scanned", scanned)
            addProperty("matched", matched)
            addProperty("returned", returned)
            addProperty("truncated", truncated)
            sinceId?.let { addProperty("since_id", it) }
            if (cursorReset) addProperty("reset", true)
            if (contextLines > 0) addProperty("context", contextLines)
        }

        if (matched == 0) {
            val what = if (cursorReset) {
                "No matches (scanned $scanned buffered lines). since_id #$sinceId is stale: " +
                    "the log buffer was cleared or restarted, so the search was run over the " +
                    "current buffer instead (reset=true)."
            } else {
                "No matches (scanned $scanned buffered lines)."
            }

            return ToolResult.text(what, structured)
        }

        ToolResult.text(text, structured)
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: IllegalArgumentException) {
        ToolResult.Error(e.message ?: "Invalid arguments", badRequest = true)
    } catch (e: Exception) {
        Timber.e(e, "MCP search_logs failed")
        ToolResult.Error("Failed to search logs: ${e.message}")
    }

    private data class SearchResult(
        val scanned: Int,
        val matched: Int,
        val returned: Int,
        val text: String,
        val truncated: Boolean,
    )

    private fun appendLine(builder: StringBuilder, line: LogLine) {
        McpLogLine.appendId(builder, line.id)
        builder.append('[').append(line.level.letter).append("] ")

        if (line.tag.isNotEmpty()) {
            builder.append(line.tag).append(": ")
        }

        builder.append(line.content).append('\n')
    }

    private companion object {
        /** Lines between two cancellation checks (a mask: 2048). */
        const val CANCEL_CHECK_MASK = 2047

        const val DEFAULT_COUNT = 100
        const val MAX_COUNT = 2_000

        const val MAX_CONTEXT = 3
        const val CONTEXT_INDENT = "  "

        /** Start of the output builder; it grows only when the answer is actually large. */
        const val OUTPUT_PRESIZE_CHARS = 8 * 1024

        private const val HEADER_RESERVE_CHARS = 128
    }
}
