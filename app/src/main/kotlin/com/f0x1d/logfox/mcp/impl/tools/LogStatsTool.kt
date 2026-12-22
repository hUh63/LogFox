package com.f0x1d.logfox.mcp.impl.tools

import java.util.Locale

import com.f0x1d.logfox.feature.logging.api.domain.GetLogsSnapshotUseCase
import com.f0x1d.logfox.feature.logging.api.model.LogLevel
import com.f0x1d.logfox.feature.logging.api.model.LogLine
import com.f0x1d.logfox.mcp.api.McpTool
import com.f0x1d.logfox.mcp.api.ToolResult
import com.f0x1d.logfox.mcp.api.model.McpLogLine
import com.f0x1d.logfox.mcp.impl.addTimeRangeSchema
import com.f0x1d.logfox.mcp.impl.LogQuerySpec
import com.f0x1d.logfox.mcp.impl.intOrNull
import com.f0x1d.logfox.mcp.impl.stringOrNull
import com.f0x1d.logfox.mcp.impl.toLogQuerySpec
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * `log_stats`: a single pass over the buffer → level histogram + top tags + package histogram
 * + the most recent errors/crashes.
 *
 * Cheaper and far more informative than letting the assistant pull thousands of lines just to
 * count them itself. Including the recent error lines means one call is usually enough to
 * answer "what is broken" instead of a stats call followed by a search call.
 */
class LogStatsTool(
    private val getLogsSnapshotUseCase: GetLogsSnapshotUseCase,
) : McpTool {

    override val name: String = "log_stats"

    override val description: String =
        "Summarise the buffered logs in one pass: total lines, per-level counts, top tags and " +
            "packages, the newest/oldest #id (usable with since_id), and the most recent " +
            "error/fatal lines. Pass since_id to summarise only new lines, or level to focus on " +
            "one severity. Use it before reading lines to decide where to look."

    override val inputSchema: JsonObject = JsonObject().apply {
        addProperty("type", "object")

        add(
            "properties",
            JsonObject().apply {
                add(
                    "top",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty("description", "How many tags and packages to list (default 10, max 50)")
                        addProperty("default", 10)
                    },
                )
                add(
                    "errors",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty(
                            "description",
                            "How many of the most recent error/fatal lines to include (default 10, 0 disables)",
                        )
                        addProperty("default", 10)
                    },
                )
                add(
                    "since_id",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty(
                            "description",
                            "Only summarise lines with an id greater than this (incremental stats).",
                        )
                    },
                )
                add(
                    "level",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty("description", "Only summarise lines with this level letter (V/D/I/W/E/F/S)")
                    },
                )
                add(
                    "tag",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty("description", "Only summarise lines whose tag contains this text (case-insensitive)")
                    },
                )
                add(
                    "contains",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty("description", "Only summarise lines whose message contains this text (case-insensitive)")
                    },
                )
                add(
                    "regex",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty("description", "Only summarise lines whose message matches this regular expression")
                    },
                )
            },
        )
        addTimeRangeSchema()
    }

    override val outputSchema: JsonObject = statsOutputSchema

    override suspend fun call(params: JsonObject): ToolResult = try {
        val top = (params.intOrNull("top") ?: DEFAULT_TOP).coerceIn(1, MAX_TOP)
        val errors = (params.intOrNull("errors") ?: DEFAULT_ERRORS).coerceIn(0, MAX_ERRORS)
        val sinceId = params.get("since_id")?.let { runCatching { it.asLong }.getOrNull() }
        val levelText = params.stringOrNull("level")?.trim()?.uppercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }

        val spec = try {
            params.toLogQuerySpec()
        } catch (e: IllegalArgumentException) {
            return ToolResult.Error(e.message ?: "Invalid filter", badRequest = true)
        }

        // An unknown level name used to be rejected with a clear message; keep that while the
        // spec itself parses every filter field (tag/contains/regex used to be ignored here
        // even though the docs promise every filtering tool accepts them)
        if (levelText != null && spec.level == null) {
            return ToolResult.Error("Unknown level: $levelText", badRequest = true)
        }

        var cursorReset = false

        val stats = withContext(Dispatchers.Default) {
            val lines = getLogsSnapshotUseCase()

            // A since_id from before a clear/restart matches nothing: the window starts at the
            // oldest buffered line and the answer says so instead of reporting zero rows
            val resolved = if (sinceId == null) 0 to false else lines.resolveSince(sinceId)
            val start = resolved.first
            cursorReset = resolved.second

            // One shared pass over the window; log_timeline reads the same scan instead of
            // walking the buffer again
            val scan = LogSnapshotScan.of(lines, start, spec)

            Stats(
                // With a filter the totals describe the same population as the level histogram;
                // before, total/newest/oldest counted the whole window while `levels` counted
                // only the matches, so the numbers contradicted each other
                total = if (spec.isEmpty) lines.size - start else scan.matched,
                buffered = lines.size,
                // With no lines after since_id the "newest" line must not be older than it
                newestId = if (spec.isEmpty) {
                    if (start < lines.size) lines.last().id else null
                } else {
                    scan.newestId
                },
                oldestId = if (spec.isEmpty) {
                    if (start < lines.size) lines[start].id else null
                } else {
                    scan.oldestId
                },
                levels = buildLevelCounts(scan.levelCounts),
                tags = topEntries(scan.tags, top),
                packages = topEntries(scan.packages, top),
                errors = if (errors == 0) emptyList() else scan.errorLines.takeLast(errors),
                truncated = scan.truncated,
            )
        }

        Timber.d("MCP log_stats: total=${stats.total}")

        val json = JsonObject().apply {
            addProperty("total", stats.total)
            addProperty("buffered", stats.buffered)
            // A partial scan says so: the caller must not read `total` as the whole window
            if (stats.truncated) addProperty("truncated", true)
            sinceId?.let { addProperty("since_id", it) }
            if (cursorReset) addProperty("reset", true)
            levelText?.let { addProperty("level", it) }
            stats.newestId?.let { addProperty("newest_id", it) }
            stats.oldestId?.let { addProperty("oldest_id", it) }

            add(
                "levels",
                JsonObject().apply { stats.levels.forEach { (level, count) -> addProperty(level, count) } },
            )

            add(
                "top_tags",
                JsonArray().apply {
                    stats.tags.forEach { (tag, count) ->
                        add(JsonObject().apply {
                            addProperty("tag", tag)
                            addProperty("count", count)
                        })
                    }
                },
            )

            add(
                "top_packages",
                JsonArray().apply {
                    stats.packages.forEach { (name, count) ->
                        add(JsonObject().apply {
                            addProperty("package", name)
                            addProperty("count", count)
                        })
                    }
                },
            )

            if (stats.errors.isNotEmpty()) {
                val builder = StringBuilder()
                stats.errors.forEach { line ->
                    if (builder.isNotEmpty()) builder.append('\n')
                    McpLogLine.appendFormatted(builder, line)
                }

                addProperty("recent_errors", builder.toString())
            }
        }

        // The text block used to be the very same JSON as structuredContent: every stats
        // response was serialized and shipped twice (token cost doubled)
        val summary = buildString {
            append("total=").append(stats.total).append(", buffered=").append(stats.buffered)
            val nonZeroLevels = stats.levels.filterValues { it > 0 }
            if (nonZeroLevels.isNotEmpty()) {
                append(", levels=")
                append(nonZeroLevels.entries.joinToString(" ") { "${it.key}:${it.value}" })
            }
            if (stats.tags.isNotEmpty()) {
                append(", top_tags=")
                append(stats.tags.take(5).joinToString(" ") { "${it.key}:${it.value}" })
            }
        }

        ToolResult.text(summary, json)
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        Timber.e(e, "MCP log_stats failed")
        ToolResult.Error("Failed to build log stats: ${e.message}")
    }

    /** O(K log N) top-N selection: a full sort over tens of thousands of tags was wasteful. */
    private fun topEntries(map: Map<String, Int>, n: Int): List<Map.Entry<String, Int>> {
        if (n <= 0 || map.isEmpty()) return emptyList()
        if (map.size <= n) return map.entries.sortedByDescending { it.value }

        val heap = java.util.PriorityQueue<Map.Entry<String, Int>>(n + 1, compareBy { it.value })

        for (entry in map.entries) {
            if (heap.size < n) {
                heap.add(entry)
            } else if (entry.value > heap.peek().value) {
                heap.poll()
                heap.add(entry)
            }
        }

        return heap.toList().sortedByDescending { it.value }
    }

    private fun buildLevelCounts(counts: IntArray): Map<String, Int> {
        val levels = LinkedHashMap<String, Int>(LogLevel.entries.size)

        for (level in LogLevel.entries) {
            val count = counts[level.ordinal]
            if (count > 0) levels[level.letter] = count
        }

        return levels
    }

    private class Stats(
        val total: Int,
        val buffered: Int,
        val newestId: Long?,
        val oldestId: Long?,
        val levels: Map<String, Int>,
        val tags: List<Map.Entry<String, Int>>,
        val packages: List<Map.Entry<String, Int>>,
        val errors: List<LogLine>,
        /** The scan stopped early: the numbers describe the lines it managed to look at. */
        val truncated: Boolean,
    )

    private companion object {
        const val DEFAULT_TOP = 10
        const val MAX_TOP = 50
        const val DEFAULT_ERRORS = 10
        const val MAX_ERRORS = 100
    }
}
