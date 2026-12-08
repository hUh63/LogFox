package com.f0x1d.logfox.mcp.impl.tools

import com.f0x1d.logfox.feature.logging.api.domain.GetLogsSnapshotUseCase
import com.f0x1d.logfox.feature.logging.api.model.LogLevel
import com.f0x1d.logfox.feature.logging.api.model.LogLine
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
            },
        )
    }

    override val outputSchema: JsonObject = statsOutputSchema

    override suspend fun call(params: JsonObject): ToolResult = try {
        val top = (params.intOrNull("top") ?: DEFAULT_TOP).coerceIn(1, MAX_TOP)
        val errors = (params.intOrNull("errors") ?: DEFAULT_ERRORS).coerceIn(0, MAX_ERRORS)
        val sinceId = params.get("since_id")?.let { runCatching { it.asLong }.getOrNull() }
        val levelText = params.stringOrNull("level")?.trim()?.uppercase()?.takeIf { it.isNotEmpty() }

        val levelFilter = levelText?.let { text ->
            com.f0x1d.logfox.feature.logging.api.model.LogLevel.entries
                .firstOrNull { it.letter.equals(text, ignoreCase = true) || it.name == text }
                ?: return ToolResult.Error("Unknown level: $levelText")
        }

        val stats = withContext(Dispatchers.Default) {
            val lines = getLogsSnapshotUseCase()

            val start = if (sinceId == null) 0 else lines.firstIndexAfter(sinceId)

            // One IntArray slot per level instead of a String-keyed map with boxed counters:
            // a 60k-line pass used to do 60k map lookups and (above 127) 60k boxed increments
            val levelCounts = IntArray(LogLevel.entries.size)
            val tags = HashMap<String, Int>()
            val packages = HashMap<String, Int>()
            val errorLines = ArrayDeque<LogLine>(errors)

            for (position in start until lines.size) {
                val line = lines[position]

                if (levelFilter != null && line.level != levelFilter) continue

                levelCounts[line.level.ordinal]++
                if (line.tag.isNotEmpty()) tags.merge(line.tag, 1, Int::plus)

                val packageName = line.packageName
                if (!packageName.isNullOrEmpty()) packages.merge(packageName, 1, Int::plus)

                if (errors > 0 && line.level.isProblem()) {
                    errorLines.addLast(line)
                    if (errorLines.size > errors) errorLines.removeFirst()
                }
            }

            Stats(
                total = lines.size - start,
                buffered = lines.size,
                newestId = lines.lastOrNull()?.id,
                oldestId = if (start < lines.size) lines[start].id else null,
                levels = buildLevelCounts(levelCounts),
                tags = tags.entries.sortedByDescending { it.value }.take(top),
                packages = packages.entries.sortedByDescending { it.value }.take(top),
                errors = errorLines.toList(),
            )
        }

        Timber.d("MCP log_stats: total=${stats.total}")

        val json = JsonObject().apply {
            addProperty("total", stats.total)
            addProperty("buffered", stats.buffered)
            sinceId?.let { addProperty("since_id", it) }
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

        ToolResult.text(json.toString(), json)
    } catch (e: Exception) {
        Timber.e(e, "MCP log_stats failed")
        ToolResult.Error("Failed to build log stats: ${e.message}")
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
    )

    private companion object {
        const val DEFAULT_TOP = 10
        const val MAX_TOP = 50
        const val DEFAULT_ERRORS = 10
        const val MAX_ERRORS = 100
    }
}

/** Levels that deserve to be surfaced by default: errors and fatals. */
private fun LogLevel.isProblem(): Boolean = this == LogLevel.ERROR || this == LogLevel.FATAL
