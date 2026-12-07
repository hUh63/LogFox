package com.f0x1d.logfox.mcp.impl.tools

import com.f0x1d.logfox.feature.logging.api.domain.GetLogsSnapshotUseCase
import com.f0x1d.logfox.feature.logging.api.model.LogLevel
import com.f0x1d.logfox.mcp.api.McpTool
import com.f0x1d.logfox.mcp.api.ToolResult
import com.f0x1d.logfox.mcp.api.model.McpLogLine
import com.f0x1d.logfox.mcp.impl.intOrNull
import com.f0x1d.logfox.mcp.impl.stringOrNull
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber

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
            "optionally by exact level (V/D/I/W/E/F/S) and by tag substring. " +
            "Pass since_id to search only lines newer than what you have already seen. " +
            "Returns matching lines (each prefixed with #id, usable with get_log_line) plus how " +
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
                        addProperty("type", "boolean")
                        addProperty("description", "Treat query as a Kotlin/Java regular expression")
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
            },
        )

        add("required", JsonArray().apply { add("query") })
    }

    override val outputSchema: JsonObject = searchOutputSchema

    override suspend fun call(params: JsonObject): ToolResult = try {
        val query = params.stringOrNull("query").orEmpty()
        val levelText = params.stringOrNull("level")?.trim()?.uppercase()?.takeIf { it.isNotEmpty() }
        val tagQuery = params.stringOrNull("tag")?.trim()?.takeIf { it.isNotEmpty() }
        val regex = runCatching { params.get("regex")?.asBoolean }.getOrNull() ?: false
        val count = (params.intOrNull("count") ?: DEFAULT_COUNT).coerceIn(1, MAX_COUNT)
        val sinceId = params.get("since_id")?.let { runCatching { it.asLong }.getOrNull() }

        if (query.isBlank() && levelText == null && tagQuery == null) {
            return ToolResult.Error("Provide at least one of query, level or tag")
        }

        val level = levelText?.let { text ->
            LogLevel.entries.firstOrNull { it.letter.equals(text, ignoreCase = true) || it.name == text }
                ?: return ToolResult.Error("Unknown level: $levelText")
        }

        val matcher: (String) -> Boolean

        if (regex) {
            // A pathological pattern (nested quantifiers) can take minutes on a 60k-line
            // buffer and pins a request permit the whole time. Cap the pattern length and
            // keep the compile failure readable.
            if (query.length > MAX_REGEX_LENGTH) {
                return ToolResult.Error("Regex too long (max $MAX_REGEX_LENGTH characters)")
            }

            // compile() throws on a bad pattern: turn a broken request into a readable error
            // instead of a failed tool call
            val compiled = runCatching { Regex(query, RegexOption.IGNORE_CASE) }.getOrElse { error ->
                return ToolResult.Error("Invalid regex: ${error.message}")
            }

            matcher = { content -> compiled.containsMatchIn(content) }
        } else {
            val needle = query.lowercase()

            // contains(ignoreCase = true) does not allocate a lower-cased copy per line,
            // which matters when scanning 60k buffered lines
            matcher = { content -> needle.isEmpty() || content.contains(needle, ignoreCase = true) }
        }

        val result = withContext(Dispatchers.Default) {
            val lines = getLogsSnapshotUseCase()

            // Incremental search: skip everything the caller has already seen instead of
            // scanning the whole buffer again on every poll (O(log n) start index)
            val start = if (sinceId == null) 0 else lines.firstIndexAfter(sinceId)

            var matched = 0

            // Pre-size: a match line is ~100-150 chars, so this avoids most of the
            // reallocations a growing builder would do on a 2000-line answer
            val builder = StringBuilder(minOf(count * 120, MAX_OUTPUT_CHARS_GUESS))

            for (position in start until lines.size) {
                val line = lines[position]

                if (level != null && line.level != level) continue
                if (tagQuery != null && !line.tag.contains(tagQuery, ignoreCase = true)) continue
                if (!matcher(line.content)) continue

                matched++

                if (matched <= count) {
                    McpLogLine.appendId(builder, line.id)
                    builder.append('[').append(line.level.letter).append("] ")
                    builder.append(line.tag)
                    appendSep(builder)
                    builder.append(line.content).append('\n')
                }
            }

            Triple(lines.size - start, matched, builder)
        }

        val (scanned, matched, builder) = result

        Timber.d("MCP search_logs: scanned=$scanned matched=$matched")

        val returned = minOf(matched, count)

        val structured = JsonObject().apply {
            addProperty("scanned", scanned)
            addProperty("matched", matched)
            addProperty("returned", returned)
            sinceId?.let { addProperty("since_id", it) }
        }

        if (matched == 0) {
            return ToolResult.text("No matches (scanned $scanned buffered lines).", structured)
        }

        ToolResult.text(
            buildString {
                append("scanned=").append(scanned)
                append(" matched=").append(matched)
                append(" returned=").append(returned)
                append('\n')
                append(builder.toString().trimEnd('\n'))
            },
            structured,
        )
    } catch (e: Exception) {
        Timber.e(e, "MCP search_logs failed")
        ToolResult.Error("Failed to search logs: ${e.message}")
    }

    private fun appendSep(builder: StringBuilder) {
        if (builder.isNotEmpty()) builder.append(": ")
    }

    private companion object {
        const val DEFAULT_COUNT = 100
        const val MAX_COUNT = 2_000
        const val MAX_REGEX_LENGTH = 512

        /** Upper bound for the pre-sized output builder (chars). */
        const val MAX_OUTPUT_CHARS_GUESS = 256 * 1024
    }
}
