package com.f0x1d.logfox.mcp.impl.tools

import com.f0x1d.logfox.feature.logging.api.domain.GetLogsSnapshotUseCase
import com.f0x1d.logfox.feature.logging.api.model.LogLine
import com.f0x1d.logfox.mcp.api.McpTool
import com.f0x1d.logfox.mcp.api.ToolResult
import com.f0x1d.logfox.mcp.api.model.McpLogLine
import com.f0x1d.logfox.mcp.impl.LogQuerySpec
import com.f0x1d.logfox.mcp.impl.addSourceFilterSchema
import com.f0x1d.logfox.mcp.impl.addTimeRangeSchema
import com.f0x1d.logfox.mcp.impl.booleanOrNull
import com.f0x1d.logfox.mcp.impl.compileRegexPattern
import com.f0x1d.logfox.mcp.impl.intOrNull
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
        val sinceId = params.get("since_id")?.let { runCatching { it.asLong }.getOrNull() }
        val contextLines = (params.intOrNull("context") ?: 0).coerceIn(0, MAX_CONTEXT)

        // A search with no filter at all is a mistake, not a request for the whole buffer. The
        // guard counts the filters added with the shared spec (time range, source) so asking
        // "only com.example.app" is a valid search on its own.
        if (pattern.isBlank() && levelText == null && tagQuery == null &&
            params.stringOrNull("min_level") == null &&
            params.get("from_ms") == null && params.get("to_ms") == null && params.get("span_ms") == null &&
            params.get("package") == null && params.get("pid") == null &&
            params.get("tid") == null && params.get("uid") == null
        ) {
            return ToolResult.Error("Provide at least one of query, level or tag")
        }

        val level = levelText?.let { text ->
            parseLogLevel(text) ?: return ToolResult.Error("Unknown level: $levelText", badRequest = true)
        }

        val minLevel = try {
            params.parseLevelField("min_level")
        } catch (e: IllegalArgumentException) {
            return ToolResult.Error(e.message ?: "Invalid min_level", badRequest = true)
        }

        // One pattern compiler for every tool: the length cap and the linear-engine choice live
        // in LogQuerySpec, so search_logs cannot drift from read_logs / log_stats.
        val compiledRegex = if (useRegex) {
            runCatching { compileRegexPattern(pattern) }.getOrElse { error ->
                return ToolResult.Error("Invalid regex: ${error.message }")
            }
        } else {
            null
        }

        // The same predicate every other filtering tool uses. search_logs re-implemented the
        // level/tag/text rules inside its own scan loop, so the two drifted apart (and it could
        // not be given the time range / source filters at all).
        val (fromMs, toMs) = params.parseTimeRange()
        val source = params.parseSourceFilters()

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

        var cursorReset = false

        val result = withContext(Dispatchers.Default) {
            val lines = getLogsSnapshotUseCase()

            // Incremental search: skip everything the caller has already seen instead of
            // scanning the whole buffer again on every poll (O(log n) start index).
            // A cursor above the newest id means the buffer was cleared/restarted: search from
            // the oldest buffered line and report it instead of "no matches" forever.
            val resolved = if (sinceId == null) 0 to false else lines.resolveSince(sinceId)
            val start = resolved.first
            cursorReset = resolved.second

            var matched = 0
            var truncated = false

            // Grows on demand: pre-sizing to count * 120 allocated ~240 KB for a request that
            // ends up matching three lines, and search_logs is polled in loops
            val builder = StringBuilder(minOf(count * 120, OUTPUT_PRESIZE_CHARS))

            // With context the rows must come out in buffer order and without duplicates, so
            // positions are collected and emitted afterwards instead of appending inline
            val picked: TreeSet<Int>? = if (contextLines > 0) TreeSet() else null
            val matchIds: HashSet<Long>? = if (contextLines > 0) HashSet() else null

            // A time range is a *range* in a time-ordered buffer: two binary searches bound the
            // walk instead of rejecting every older/newer line one at a time
            val lower = spec.lowerBound(lines, start)
            val upperExclusive = spec.upperBound(lines)

            for (position in lower until upperExclusive) {
                // A cancelled call must stop burning a core: this is one pass over up to 60 000
                // lines with a regex per line, and nothing here used to look at the coroutine -
                // a client that timed out left the scan running to its end
                if ((position and CANCEL_CHECK_MASK) == 0) currentCoroutineContext().ensureActive()

                val line = lines[position]

                if (!spec.matches(line)) continue

                matched++

                if (matched <= count) {
                    if (picked == null) {
                        appendLine(builder, line)
                    } else {
                        matchIds?.add(line.id)

                        val from = (position - contextLines).coerceAtLeast(lower)
                        // Context must stay inside the same to_ms window: upperExclusive is the
                        // first index past it, not lines.lastIndex
                        val to = (position + contextLines).coerceAtMost(upperExclusive - 1)

                        for (index in from..to) picked.add(index)
                    }
                } else if (!countAll) {
                    // Everything the caller asked for is already found: no need to pay O(N) for
                    // the rest of the buffer (search_logs is the most-polled tool)
                    truncated = true
                    matched = count + 1
                    break
                }
            }

            if (picked != null) {
                for (position in picked) {
                    // Belt and braces: no context line may ever escape the to_ms window
                    if (position !in lower until upperExclusive) continue

                    val line = lines[position]

                    // The indent is the only difference between a match and its surroundings
                    if (matchIds?.contains(line.id) != true) builder.append(CONTEXT_INDENT)

                    appendLine(builder, line)
                }
            }

            // With context the text holds every picked position, which can be several times
            // `count`; reporting `count` there made the structured payload disagree with the
            // text (and with any token estimate derived from it)
            SearchResult(
                scanned = lines.size - start,
                matched = matched,
                returned = picked?.size ?: minOf(matched, count),
                builder = builder,
                truncated = truncated,
            )
        }

        val (scanned, matched, returned, builder, truncated) = result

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

        ToolResult.text(
            buildString {
                append("scanned=").append(scanned)
                append(" matched=").append(matched)
                append(" returned=").append(returned)
                if (truncated) append(" truncated=true (pass count_all=true for the exact total)")
                append('\n')
                append(builder.toString().trimEnd('\n'))
            },
            structured,
        )
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        Timber.e(e, "MCP search_logs failed")
        ToolResult.Error("Failed to search logs: ${e.message}")
    }

    private data class SearchResult(
        val scanned: Int,
        val matched: Int,
        val returned: Int,
        val builder: StringBuilder,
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
    }
}
