package com.f0x1d.logfox.mcp.impl.tools

import com.f0x1d.logfox.feature.logging.api.domain.GetLogsSnapshotUseCase
import com.f0x1d.logfox.feature.logging.api.model.LogLevel
import com.f0x1d.logfox.feature.logging.api.model.LogLine
import com.f0x1d.logfox.mcp.api.McpTool
import com.f0x1d.logfox.mcp.api.ToolResult
import com.f0x1d.logfox.mcp.impl.addSourceFilterSchema
import com.f0x1d.logfox.mcp.impl.addTimeRangeSchema
import com.f0x1d.logfox.mcp.impl.LogQuerySpec
import com.f0x1d.logfox.mcp.impl.intOrNull
import com.f0x1d.logfox.mcp.impl.strictLongOrNull
import com.f0x1d.logfox.mcp.impl.toLogQuerySpec
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * `log_timeline`: when did it start, and how is it spread over time?
 *
 * Answering "when did this start spamming" with `read_logs` means pulling thousands of rows and
 * letting the model count them - expensive on both sides and easy to get wrong. This tool does
 * the aggregation once, on the device, and returns a dozen buckets: line count, level split and
 * the last id of each bucket (so the interesting one can be read with `since_id`).
 *
 * One pass to find the time range and the total, one pass to fill the buckets. Both passes apply
 * the same [com.f0x1d.logfox.mcp.impl.LogQuerySpec] as every other tool, so `level=E` shows the
 * timeline of errors only.
 */
class LogTimelineTool(
    private val getLogsSnapshotUseCase: GetLogsSnapshotUseCase,
) : McpTool {

    override val name: String = "log_timeline"

    override val description: String =
        "Aggregate the buffer into a few time buckets (adaptive width) and return, per bucket, " +
            "the line count, the level split and its last #id. Use it to see *when* something " +
            "started (a burst of errors, a spam loop) without reading thousands of lines. " +
            "Optional level/tag/contains narrow the timeline itself; since_id limits it to lines " +
            "newer than an id; span_ms limits it to the recent past."

    override val inputSchema: JsonObject = JsonObject().apply {
        addProperty("type", "object")

        add(
            "properties",
            JsonObject().apply {
                add(
                    "buckets",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty("description", "How many buckets to produce (default: $DEFAULT_BUCKETS, max: $MAX_BUCKETS)")
                        addProperty("default", DEFAULT_BUCKETS)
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
                    "span_ms",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty("description", "Only consider the last N milliseconds of lines")
                    },
                )
                add(
                    "level",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty("description", "Only count this severity (letter V/D/I/W/E/F/S or the name)")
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
            },
        )
        addTimeRangeSchema()
        addSourceFilterSchema()
    }

    override val outputSchema: JsonObject = timelineOutputSchema

    override suspend fun call(params: JsonObject): ToolResult = try {
        val buckets = (params.intOrNull("buckets") ?: DEFAULT_BUCKETS).coerceIn(1, MAX_BUCKETS)
        val sinceId = params.strictLongOrNull("since_id")
        val spec = params.toLogQuerySpec()

        val snapshot = getLogsSnapshotUseCase()
        // A cursor from before a clear/restart matches nothing any more: resolve it so the
        // window starts at the oldest buffered line and the caller is told about it
        val resolved = if (sinceId == null) 0 to false else snapshot.resolveSince(sinceId)
        val start = resolved.first
        val reset = resolved.second

        if (start >= snapshot.size) {
            return emptyResult(sinceId = sinceId, scanned = 0, describe = spec.describe(), reset = reset)
        }

        // span_ms is parsed into the spec already (one clock read): reading the clock again
        // here made the timeline window disagree with the spec by a few milliseconds
        val floorTime = spec.fromTime

        val result = withContext(Dispatchers.Default) {
            aggregate(snapshot, start, floorTime, spec, buckets)
        }

        if (result.total == 0) {
            return emptyResult(sinceId = sinceId, scanned = result.scanned, describe = spec.describe(), reset = reset)
        }

        ToolResult.text(
            result.render(spec.describe()),
            result.toJson().apply { if (reset) addProperty("reset", true) },
        )
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: IllegalArgumentException) {
        ToolResult.Error(e.message ?: "Invalid arguments", badRequest = true)
    } catch (e: Exception) {
        Timber.e(e, "MCP log_timeline failed")
        ToolResult.Error("Failed to build the timeline: ${e.message}")
    }

    private suspend fun aggregate(
        lines: List<LogLine>,
        start: Int,
        floorTime: Long?,
        spec: LogQuerySpec,
        requestedBuckets: Int,
    ): Timeline {
        // Shared with log_stats: the line predicate runs once, and the bucket pass below only
        // touches flat arrays instead of visiting every LogLine a second time
        val scan = LogSnapshotScan.of(lines, start, spec, floorTime, detail = ScanDetail.TIME_ONLY)

        if (scan.matched == 0) return Timeline(0, 0, 0, 0, scan.scanned, emptyList())

        var minTime = Long.MAX_VALUE
        var maxTime = Long.MIN_VALUE

        for (index in 0 until scan.matched) {
            val time = scan.times[index]

            if (time < minTime) minTime = time
            if (time > maxTime) maxTime = time
        }

        val span = (maxTime - minTime).coerceAtLeast(1)
        val bucketMs = ceilDiv(span + 1, requestedBuckets.toLong()).coerceAtLeast(1)
        val used = ((span / bucketMs) + 1).toInt().coerceIn(1, requestedBuckets)

        val counts = IntArray(used)
        val levels = Array(used) { IntArray(LEVELS.size) }
        val lastIds = LongArray(used) { -1L }

        for (index in 0 until scan.matched) {
            val bucket = ((scan.times[index] - minTime) / bucketMs).toInt().coerceIn(0, used - 1)

            counts[bucket]++

            val level = scan.levels[index].toInt()

            if (level in levels[bucket].indices) levels[bucket][level]++

            lastIds[bucket] = scan.ids[index]
        }

        val bucketList = ArrayList<Bucket>(used)

        for (index in 0 until used) {
            bucketList.add(
                Bucket(
                    startMs = minTime + index * bucketMs,
                    count = counts[index],
                    levels = levels[index],
                    lastId = lastIds[index],
                ),
            )
        }

        return Timeline(
            fromMs = minTime,
            toMs = maxTime,
            bucketMs = bucketMs,
            total = scan.matched,
            scanned = scan.scanned,
            buckets = bucketList,
            // The scan stopped early: the buckets describe what it managed to look at
            truncated = scan.truncated,
        )
    }

    private fun emptyResult(sinceId: Long?, scanned: Int, describe: String, reset: Boolean = false): ToolResult =
        ToolResult.text(
            "No lines in the requested range ($describe, scanned $scanned" +
                (sinceId?.let { ", since_id=$it" } ?: "") +
                (if (reset) ", since_id is stale: the buffer was cleared or restarted" else "") + ").",
            JsonObject().apply {
                addProperty("from_ms", 0L)
                addProperty("to_ms", 0L)
                addProperty("bucket_ms", 0L)
                addProperty("total", 0)
                addProperty("scanned", scanned)
                if (reset) addProperty("reset", true)
                add("buckets", JsonArray())
            },
        )

    private class Bucket(
        val startMs: Long,
        val count: Int,
        val levels: IntArray,
        val lastId: Long,
    )

    private class Timeline(
        val fromMs: Long,
        val toMs: Long,
        val bucketMs: Long,
        val total: Int,
        val scanned: Int,
        val buckets: List<Bucket>,
        val truncated: Boolean = false,
    ) {
        fun render(describe: String): String {
            val format = DateTimeFormatter.ofPattern("HH:mm:ss.SSS", Locale.US)
                .withZone(java.time.ZoneId.systemDefault())
            val peak = buckets.maxOfOrNull { it.count } ?: 1

            return buildString {
                append("Timeline: ").append(total).append(" lines in ").append(buckets.size)
                append(" buckets of ").append(bucketMs).append("ms")
                append(" (").append(describe).append(")\n")
                append(format.format(java.time.Instant.ofEpochMilli(fromMs))).append(" .. ").append(format.format(java.time.Instant.ofEpochMilli(toMs)))
                append('\n')

                for (bucket in buckets) {
                    if (bucket.count == 0) continue

                    append(format.format(java.time.Instant.ofEpochMilli(bucket.startMs))).append("  ")
                    append(bar(bucket.count, peak)).append(' ')
                    append(bucket.count).append("  ")
                    append(levelSummary(bucket.levels))

                    if (bucket.lastId >= 0) append("  #").append(bucket.lastId)

                    append('\n')
                }
            }
        }

        fun toJson(): JsonObject = JsonObject().apply {
            addProperty("from_ms", fromMs)
            addProperty("to_ms", toMs)
            addProperty("bucket_ms", bucketMs)
            addProperty("total", total)
            addProperty("scanned", scanned)
            if (truncated) addProperty("truncated", true)

            add(
                "buckets",
                JsonArray().apply {
                    buckets.forEach { bucket ->
                        add(
                            JsonObject().apply {
                                addProperty("start_ms", bucket.startMs)
                                addProperty("count", bucket.count)
                                addProperty("last_id", bucket.lastId)

                                add(
                                    "levels",
                                    JsonObject().apply {
                                        LEVELS.forEachIndexed { index, level ->
                                            val value = bucket.levels[index]

                                            if (value > 0) addProperty(level.letter, value)
                                        }
                                    },
                                )
                            },
                        )
                    }
                },
            )
        }

        private fun levelSummary(counts: IntArray): String = buildString {
            LEVELS.forEachIndexed { index, level ->
                if (counts[index] == 0) return@forEachIndexed

                if (isNotEmpty()) append(' ')

                append(level.letter).append(':').append(counts[index])
            }
        }

        /** A compact bar, capped so a single peak cannot blow up the line width. */
        private fun bar(count: Int, peak: Int): String {
            val width = ((count.toLong() * MAX_BAR_WIDTH) / peak.coerceAtLeast(1)).toInt()

            return "#".repeat(width.coerceAtLeast(1))
        }
    }

    private companion object {
        const val DEFAULT_BUCKETS = 12
        const val MAX_BUCKETS = 60

        const val MAX_BAR_WIDTH = 20

        val LEVELS = LogLevel.entries

        fun ceilDiv(value: Long, divisor: Long): Long = (value + divisor - 1) / divisor
    }
}
