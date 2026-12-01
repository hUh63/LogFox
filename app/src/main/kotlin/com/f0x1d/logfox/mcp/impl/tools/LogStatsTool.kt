package com.f0x1d.logfox.mcp.impl.tools

import com.f0x1d.logfox.feature.logging.api.domain.GetLogsSnapshotUseCase
import com.f0x1d.logfox.mcp.api.McpTool
import com.f0x1d.logfox.mcp.api.ToolResult
import com.f0x1d.logfox.mcp.impl.intOrNull
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * `log_stats`: a single pass over the buffer → level histogram + top tags + package histogram.
 *
 * Cheaper and far more informative than letting the assistant pull thousands of lines just to
 * count them itself.
 */
class LogStatsTool(
    private val getLogsSnapshotUseCase: GetLogsSnapshotUseCase,
) : McpTool {

    override val name: String = "log_stats"

    override val description: String =
        "Summarise the buffered logs in one pass: total lines, count per level, top tags and top packages. " +
            "Use it before reading lines to decide where to look."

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
            },
        )
    }

    override suspend fun call(params: JsonObject): ToolResult = try {
        val top = (params.intOrNull("top") ?: DEFAULT_TOP).coerceIn(1, 50)

        val stats = withContext(Dispatchers.Default) {
            val lines = getLogsSnapshotUseCase()

            val levels = LinkedHashMap<String, Int>()
            val tags = HashMap<String, Int>()
            val packages = HashMap<String, Int>()

            for (line in lines) {
                levels.merge(line.level.letter, 1, Int::plus)
                if (line.tag.isNotEmpty()) tags.merge(line.tag, 1, Int::plus)

                val packageName = line.packageName
                if (!packageName.isNullOrEmpty()) packages.merge(packageName, 1, Int::plus)
            }

            Stats(
                total = lines.size,
                levels = levels,
                tags = tags.entries.sortedByDescending { it.value }.take(top),
                packages = packages.entries.sortedByDescending { it.value }.take(top),
            )
        }

        Timber.d("MCP log_stats: total=${stats.total}")

        val json = JsonObject().apply {
            addProperty("total", stats.total)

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
        }

        ToolResult.text(json.toString())
    } catch (e: Exception) {
        Timber.e(e, "MCP log_stats failed")
        ToolResult.Error("Failed to build log stats: ${e.message}")
    }

    private class Stats(
        val total: Int,
        val levels: Map<String, Int>,
        val tags: List<Map.Entry<String, Int>>,
        val packages: List<Map.Entry<String, Int>>,
    )

    private companion object {
        const val DEFAULT_TOP = 10
    }
}
