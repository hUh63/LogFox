package com.f0x1d.logfox.mcp.impl.tools

import com.f0x1d.logfox.feature.logging.api.domain.GetLogsSnapshotUseCase
import com.f0x1d.logfox.feature.logging.api.model.LogLevel
import com.f0x1d.logfox.feature.logging.api.model.LogLine
import com.f0x1d.logfox.mcp.api.McpTool
import com.f0x1d.logfox.mcp.api.ToolResult
import com.f0x1d.logfox.mcp.api.model.McpLogLine
import com.f0x1d.logfox.mcp.impl.intOrNull
import com.f0x1d.logfox.mcp.impl.stringOrNull
import com.f0x1d.logfox.mcp.impl.toLogQuerySpec
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.util.Locale

/**
 * `search_and_stats` tool: one pass over the buffer that answers both "what is spamming" and
 * "show me a few matching lines".
 *
 * An assistant triaging a crash usually calls search_logs, then log_stats, then read_logs to
 * see context - three full scans and three round trips. This single traversal computes the
 * statistics and collects the sample at the same time.
 */
class SearchAndStatsTool(
    private val getLogsSnapshotUseCase: GetLogsSnapshotUseCase,
) : McpTool {

    override val name: String = "search_and_stats"

    override val description: String =
        "Single pass over the buffered logs: counts matches for a filter (level, min_level, tag, " +
            "contains, regex, time range, since_id), returns the level histogram, top tags and " +
            "packages, recent error lines and a sample of the matching lines. Replaces " +
            "search_logs + log_stats (+ read_logs) for triage; 'matched' is the exact total."

    override val inputSchema: JsonObject = JsonObject().apply {
        addProperty("type", "object")

        add(
            "properties",
            JsonObject().apply {
                add(
                    "level",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty("description", "Only count lines with this exact level (V, D, I, W, E, F, S)")
                    },
                )
                add(
                    "min_level",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty("description", "Only count lines at or above this level (e.g. W = warnings and worse)")
                    },
                )
                add(
                    "tag",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty("description", "Only count lines whose tag contains this text (case-insensitive)")
                    },
                )
                add(
                    "contains",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty("description", "Only count lines whose message contains this text (case-insensitive)")
                    },
                )
                add(
                    "regex",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty("description", "Only count lines whose message matches this regular expression")
                    },
                )
                add(
                    "sample",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty("description", "Number of matching lines to include as a sample (default $DEFAULT_SAMPLE, max $MAX_SAMPLE)")
                        addProperty("default", DEFAULT_SAMPLE)
                    },
                )
                add(
                    "errors",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty("description", "How many of the most recent error/fatal lines to include (default $DEFAULT_ERRORS, max $MAX_ERRORS)")
                        addProperty("default", DEFAULT_ERRORS)
                    },
                )
                add(
                    "top",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty("description", "How many top tags/packages to list (default $DEFAULT_TOP, max $MAX_TOP)")
                        addProperty("default", DEFAULT_TOP)
                    },
                )
                add(
                    "since_id",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty("description", "Only consider lines with an id greater than this")
                    },
                )
                add(
                    "from_ms",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty("description", "Only lines with timestamp >= this epoch-millisecond value")
                    },
                )
                add(
                    "to_ms",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty("description", "Only lines with timestamp <= this epoch-millisecond value")
                    },
                )
                add(
                    "span_ms",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty("description", "Only lines from the last N milliseconds (e.g. 60000 = last minute)")
                    },
                )
            },
        )
    }

    override val outputSchema: JsonObject = objectSchema(
        "since_id" to prop("integer"),
        "scanned" to prop("integer"),
        "matched" to prop("integer"),
        "buffered" to prop("integer"),
        "newest_id" to prop("integer"),
        "oldest_id" to prop("integer"),
        "levels" to prop("object"),
        "top_tags" to arraySchema(),
        "top_packages" to arraySchema(),
        "recent_errors" to prop("string"),
        "sample" to prop("string"),
        "sample_truncated" to prop("boolean"),
        "filter" to prop("string"),
        // since_id belonged to a buffer that was cleared/restarted: the scan started at the
        // oldest buffered line. The payload has always carried it, the schema did not say so
        "reset" to prop("boolean"),
    )

    override suspend fun call(params: JsonObject): ToolResult = try {
        val spec = try {
            params.toLogQuerySpec()
        } catch (e: IllegalArgumentException) {
            return ToolResult.Error(e.message ?: "Invalid filter", badRequest = true)
        }

        val levelText = params.stringOrNull("level")?.trim()?.uppercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
        if (levelText != null && spec.level == null) {
            return ToolResult.Error("Unknown level: $levelText", badRequest = true)
        }

        val minLevelText = params.stringOrNull("min_level")?.trim()?.uppercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
        if (minLevelText != null && spec.minLevel == null) {
            return ToolResult.Error("Unknown min_level: $minLevelText", badRequest = true)
        }

        val sampleLimit = (params.intOrNull("sample") ?: DEFAULT_SAMPLE).coerceIn(0, MAX_SAMPLE)
        val errorLimit = (params.intOrNull("errors") ?: DEFAULT_ERRORS).coerceIn(0, MAX_ERRORS)
        val topLimit = (params.intOrNull("top") ?: DEFAULT_TOP).coerceIn(1, MAX_TOP)
        val sinceId = params.get("since_id")?.let { runCatching { it.asLong }.getOrNull() }

        var cursorReset = false

        val result = withContext(Dispatchers.Default) {
            val lines = getLogsSnapshotUseCase()
            // Stale cursor (buffer cleared/restarted): start at the oldest buffered line and
            // report it, instead of scanning an empty window forever
            val resolved = if (sinceId == null) 0 to false else lines.resolveSince(sinceId)
            val start = resolved.first
            cursorReset = resolved.second

            val levelCounts = IntArray(LogLevel.entries.size)
            val tags = HashMap<String, Int>()
            val packages = HashMap<String, Int>()
            val errors = ArrayDeque<LogLine>(maxOf(1, errorLimit))

            val sample = StringBuilder(minOf(sampleLimit * 120, 8 * 1024))

            var scanned = 0
            var matched = 0
            var sampled = 0
            var newestId: Long? = null
            var oldestId: Long? = null

            for (position in start until lines.size) {
                // Cancellation is checked between batches: this scan runs a regex per line over
                // up to 60 000 lines and used to ignore a cancelled call to the very end
                if ((position and CANCEL_CHECK_MASK) == 0) currentCoroutineContext().ensureActive()

                val line = lines[position]

                scanned++

                if (!spec.matches(line)) continue

                matched++

                if (newestId == null) oldestId = line.id
                newestId = line.id

                levelCounts[line.level.ordinal]++

                if (line.tag.isNotEmpty()) tags.merge(line.tag, 1) { a, b -> a + b }

                val packageName = line.packageName
                if (!packageName.isNullOrEmpty()) packages.merge(packageName, 1) { a, b -> a + b }

                if (line.level == LogLevel.ERROR || line.level == LogLevel.FATAL) {
                    if (errorLimit > 0) {
                        errors.addLast(line)
                        if (errors.size > errorLimit) errors.removeFirst()
                    }
                }

                if (sampled < sampleLimit) {
                    McpLogLine.appendId(sample, line.id)
                    sample.append('[').append(line.level.letter).append("] ")
                    if (line.tag.isNotEmpty()) sample.append(line.tag).append(": ")
                    sample.append(line.content).append('\n')
                    sampled++
                }
            }

            ScanResult(
                buffered = lines.size,
                scanned = scanned,
                matched = matched,
                newestId = newestId,
                oldestId = oldestId,
                levels = buildLevelCounts(levelCounts),
                tags = topEntries(tags, topLimit),
                packages = topEntries(packages, topLimit),
                errors = errors.toList(),
                sample = sample.toString().trimEnd('\n'),
                sampleTruncated = matched > sampled,
            )
        }

        Timber.d("MCP search_and_stats: scanned=${result.scanned} matched=${result.matched}")

        val json = JsonObject().apply {
            addProperty("buffered", result.buffered)
            addProperty("scanned", result.scanned)
            addProperty("matched", result.matched)
            addProperty("filter", spec.describe())
            sinceId?.let { addProperty("since_id", it) }
            if (cursorReset) addProperty("reset", true)
            result.newestId?.let { addProperty("newest_id", it) }
            result.oldestId?.let { addProperty("oldest_id", it) }
            addProperty("sample_truncated", result.sampleTruncated)

            add(
                "levels",
                JsonObject().apply { result.levels.forEach { (level, count) -> addProperty(level, count) } },
            )

            add(
                "top_tags",
                JsonArray().apply {
                    result.tags.forEach { (tag, count) ->
                        add(
                            JsonObject().apply {
                                addProperty("tag", tag)
                                addProperty("count", count)
                            },
                        )
                    }
                },
            )

            add(
                "top_packages",
                JsonArray().apply {
                    result.packages.forEach { (name, count) ->
                        add(
                            JsonObject().apply {
                                addProperty("package", name)
                                addProperty("count", count)
                            },
                        )
                    }
                },
            )

            if (result.errors.isNotEmpty()) {
                val builder = StringBuilder()
                result.errors.forEach { line ->
                    if (builder.isNotEmpty()) builder.append('\n')
                    McpLogLine.appendFormatted(builder, line)
                }

                addProperty("recent_errors", builder.toString())
            }

            if (result.sample.isNotEmpty()) addProperty("sample", result.sample)
        }

        val text = buildString {
            append("scanned=").append(result.scanned)
            append(" matched=").append(result.matched)
            append(" buffered=").append(result.buffered)
            append(" (").append(spec.describe()).append(")\n")

            val levels = result.levels.filterValues { it > 0 }.entries.joinToString(" ") { "${it.key}=${it.value}" }
            if (levels.isNotEmpty()) append("levels: ").append(levels).append('\n')

            if (result.tags.isNotEmpty()) {
                append("top_tags: ").append(result.tags.joinToString(", ") { "${it.first}(${it.second})" }).append('\n')
            }

            if (result.packages.isNotEmpty()) {
                append("top_packages: ").append(result.packages.joinToString(", ") { "${it.first}(${it.second})" }).append('\n')
            }

            if (result.errors.isNotEmpty()) {
                append("recent_errors:\n")
                result.errors.forEach { append("  ").append(it.level.letter).append(' ').append(it.tag).append(": ").append(it.content).append('\n') }
            }

            if (result.sample.isNotEmpty()) {
                append("sample").append(if (result.sampleTruncated) " (first ${result.sample.count { it == '\n' } + 1} of ${result.matched})" else "")
                append(":\n").append(result.sample)
            }
        }

        ToolResult.text(text, json)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Timber.e(e, "MCP search_and_stats failed")
        ToolResult.Error("Failed to search and summarise logs: ${e.message}")
    }

    private data class ScanResult(
        val buffered: Int,
        val scanned: Int,
        val matched: Int,
        val newestId: Long?,
        val oldestId: Long?,
        val levels: Map<String, Int>,
        val tags: List<Pair<String, Int>>,
        val packages: List<Pair<String, Int>>,
        val errors: List<LogLine>,
        val sample: String,
        val sampleTruncated: Boolean,
    )

    private fun topEntries(map: Map<String, Int>, n: Int): List<Pair<String, Int>> =
        map.entries
            .asSequence()
            .sortedByDescending { it.value }
            .take(n)
            .map { it.key to it.value }
            .toList()

    private fun buildLevelCounts(counts: IntArray): Map<String, Int> {
        val levels = LinkedHashMap<String, Int>(LogLevel.entries.size)

        for (level in LogLevel.entries) {
            val count = counts[level.ordinal]
            if (count > 0) levels[level.letter] = count
        }

        return levels
    }

    private companion object {
        /** Lines between two cancellation checks (a mask: 2048). */
        const val CANCEL_CHECK_MASK = 2047

        const val DEFAULT_SAMPLE = 20
        const val MAX_SAMPLE = 100
        const val DEFAULT_ERRORS = 5
        const val MAX_ERRORS = 30
        const val DEFAULT_TOP = 5
        const val MAX_TOP = 20
    }
}
