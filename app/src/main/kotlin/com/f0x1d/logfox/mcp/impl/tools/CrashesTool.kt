package com.f0x1d.logfox.mcp.impl.tools

import com.f0x1d.logfox.feature.crashes.api.diagnosis.CrashLogAnalyzer
import com.f0x1d.logfox.feature.crashes.api.diagnosis.CrashReportFormatter
import com.f0x1d.logfox.feature.crashes.api.domain.GetAllCrashesFlowUseCase
import com.f0x1d.logfox.feature.crashes.api.domain.GetCrashAndLogByIdFlowUseCase
import com.f0x1d.logfox.feature.logging.api.domain.GetLogsSnapshotUseCase
import com.f0x1d.logfox.feature.logging.api.model.LogLevel
import com.f0x1d.logfox.feature.logging.api.model.LogLine
import com.f0x1d.logfox.mcp.api.McpTool
import com.f0x1d.logfox.mcp.api.ToolResult
import com.f0x1d.logfox.mcp.api.model.McpLogLine
import com.f0x1d.logfox.mcp.impl.LogQuerySpec
import com.f0x1d.logfox.mcp.impl.booleanOrNull
import com.f0x1d.logfox.mcp.impl.intOrNull
import com.f0x1d.logfox.mcp.impl.stringOrNull
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * `crashes` tool: the stored crash records and the structured crash diagnosis.
 *
 * The diagnosis engine (CrashLens port: parser, translator, diagnoser, report formatter) had no
 * MCP surface. This tool pairs it with the crash list: an assistant can find the newest crash,
 * read the parsed frames, get the root cause / module / evidence / steps and (optionally) the
 * full Markdown report - all without scraping a UI screenshot.
 */
class CrashesTool(
    private val getAllCrashesFlowUseCase: GetAllCrashesFlowUseCase,
    private val getCrashAndLogByIdFlowUseCase: GetCrashAndLogByIdFlowUseCase,
    private val getLogsSnapshotUseCase: GetLogsSnapshotUseCase,
) : McpTool {

    override val name: String = "crashes"

    override val description: String =
        "Stored crash records and crash diagnosis. action=list (default) returns the newest " +
            "crashes (id, package, type, time); action=get or action=diagnose with id returns " +
            "the parsed exception, per-frame translation and a structured diagnosis (title, " +
            "severity, confidence, root cause, module, evidence, fix steps). Pass report=true " +
            "for the full Markdown report. action=context with id returns the crash plus the " +
            "log window around it (crash time +/- span_ms, default $DEFAULT_CONTEXT_SPAN_MS ms): " +
            "level histogram, top tags and a sample of the buffered lines."

    override val inputSchema: JsonObject = JsonObject().apply {
        addProperty("type", "object")
        add(
            "properties",
            JsonObject().apply {
                add(
                    "action",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty("description", "list (default), get, diagnose or context")
                        add(
                            "enum",
                            JsonArray().apply {
                                add("list")
                                add("get")
                                add("diagnose")
                                add("context")
                            },
                        )
                    },
                )
                add(
                    "id",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty("description", "Crash id (required for action=get / diagnose / context)")
                    },
                )
                add(
                    "span_ms",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty(
                            "description",
                            "action=context: half-window around the crash time in milliseconds " +
                                "(default $DEFAULT_CONTEXT_SPAN_MS, max $MAX_CONTEXT_SPAN_MS)",
                        )
                        addProperty("default", DEFAULT_CONTEXT_SPAN_MS)
                    },
                )
                add(
                    "limit",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty("description", "Maximum records for action=list (default 10, max $MAX_LIMIT)")
                        addProperty("default", 10)
                    },
                )
                add(
                    "report",
                    JsonObject().apply {
                        addProperty("type", "boolean")
                        addProperty("description", "Include the full Markdown report in action=get (default false)")
                        addProperty("default", false)
                    },
                )
            },
        )
    }

    override val outputSchema: JsonObject = objectSchema(
        "action" to prop("string"),
        "count" to prop("integer"),
        "total" to prop("integer"),
        "id" to prop("integer"),
        "package" to prop("string"),
        "app_name" to prop("string"),
        "type" to prop("string"),
        "time" to prop("string"),
        "time_ms" to prop("integer"),
        "headline" to prop("string"),
        "message" to prop("string"),
        "headline_text" to prop("string"),
        "summary" to prop("string"),
        "crashes" to arraySchema("object"),
        "diagnosis" to prop("object"),
        "frames" to arraySchema("object"),
        "causes" to arraySchema("object"),
        "report" to prop("string"),
        // action=context: the log window around the crash
        "window" to prop("object"),
        "lines" to prop("integer"),
        "buffered" to prop("integer"),
        "levels" to prop("object"),
        "top_tags" to arraySchema("object"),
        "sample" to prop("string"),
    )

    override suspend fun call(params: JsonObject): ToolResult = try {
        when (val action = params.stringOrNull("action")?.trim()?.lowercase(Locale.ROOT) ?: ACTION_LIST) {
            ACTION_LIST -> list(params)
            ACTION_GET, ACTION_DIAGNOSE -> get(params, report = params.booleanOrNull("report", false))
            ACTION_CONTEXT -> context(params)
            else -> ToolResult.Error(
                "Unknown action '$action'. Use list, get, diagnose or context.",
                badRequest = true,
            )
        }
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (throwable: Throwable) {
        // Cancellation is rethrown above; one bad log file / row must not kill the request
        if (throwable is CancellationException) throw throwable

        Timber.e(throwable, "MCP crashes failed")
        ToolResult.Error("Failed to read crashes: ${throwable.message ?: throwable.javaClass.simpleName}")
    }

    private suspend fun list(params: JsonObject): ToolResult {
        val limit = (params.intOrNull("limit") ?: DEFAULT_LIMIT).coerceIn(1, MAX_LIMIT)

        val all = withContext(Dispatchers.IO) {
            getAllCrashesFlowUseCase().first()
        }.sortedByDescending { it.dateAndTime }

        val selected = all.take(limit)

        val array = JsonArray().apply {
            selected.forEach { crash ->
                add(
                    JsonObject().apply {
                        addProperty("id", crash.id)
                        addProperty("package", crash.packageName)
                        addProperty("app_name", crash.appName ?: "")
                        addProperty("type", crash.crashType.name)
                        addProperty("time_ms", crash.dateAndTime)
                        addProperty("time", formatTime(crash.dateAndTime))
                        addProperty("has_log", crash.logFile?.isFile == true)
                    },
                )
            }
        }

        val text = buildString {
            append("Crashes: ").append(selected.size).append(" of ").append(all.size).append('\n')

            if (selected.isEmpty()) {
                append("No stored crashes.")
            } else {
                selected.forEach { crash ->
                    append("  #").append(crash.id).append(' ')
                    append(formatTime(crash.dateAndTime)).append(' ')
                    append(crash.crashType.name).append(' ')
                    append(crash.packageName)
                    append('\n')
                }
            }
        }

        val structured = JsonObject().apply {
            addProperty("action", ACTION_LIST)
            addProperty("count", selected.size)
            addProperty("total", all.size)
            add("crashes", array)
        }

        return ToolResult.text(text, structured)
    }

    private suspend fun get(params: JsonObject, report: Boolean): ToolResult {
        val id = params.intOrNull("id")
            ?: return ToolResult.Error("'id' is required for action=get", badRequest = true)

        val pair = withContext(Dispatchers.IO) {
            getCrashAndLogByIdFlowUseCase(id.toLong()).first()
        } ?: return ToolResult.Error("No crash with id $id", badRequest = true)

        val (crash, log) = pair
        val rawLog = log.orEmpty()
        val analysis = withContext(Dispatchers.Default) { CrashLogAnalyzer.analyze(rawLog) }
        val diagnosis = analysis.diagnosis

        val structured = JsonObject().apply {
            addProperty("action", ACTION_GET)
            addProperty("id", crash.id)
            addProperty("package", crash.packageName)
            addProperty("app_name", crash.appName ?: "")
            addProperty("type", crash.crashType.name)
            addProperty("time_ms", crash.dateAndTime)
            addProperty("time", formatTime(crash.dateAndTime))
            addProperty("headline", analysis.headline)
            addProperty("message", analysis.message)
            addProperty("headline_text", analysis.headlineText)
            addProperty("summary", analysis.summary)

            add(
                "diagnosis",
                JsonObject().apply {
                    addProperty("title", diagnosis.title)
                    addProperty("severity", diagnosis.severity)
                    addProperty("severity_text", diagnosis.severityText)
                    addProperty("confidence", diagnosis.confidence)
                    addProperty("root_cause", diagnosis.rootCause)
                    addProperty("module", diagnosis.module)
                    addProperty("evidence", diagnosis.evidence)
                    add("steps", JsonArray().apply { diagnosis.steps.forEach { add(it) } })
                },
            )

            add(
                "frames",
                JsonArray().apply {
                    analysis.frames.take(MAX_FRAMES).forEach { frame ->
                        add(
                            JsonObject().apply {
                                addProperty("index", frame.index)
                                addProperty("frame", frame.frame)
                                addProperty("semantics", frame.semantics ?: "")
                                addProperty("module", frame.module ?: "")
                                addProperty("user_code", frame.userCode)
                            },
                        )
                    }
                },
            )

            add(
                "causes",
                JsonArray().apply {
                    analysis.causes.forEach { cause ->
                        add(
                            JsonObject().apply {
                                addProperty("cause", cause.cause)
                                addProperty("cn", cause.cn ?: "")
                            },
                        )
                    }
                },
            )

            if (report) {
                addProperty("report", CrashReportFormatter.markdown(analysis))
            }
        }

        val text = buildString {
            append(diagnosis.toReportText())

            if (analysis.summary.isNotBlank()) {
                append("\n\n").append(analysis.summary)
            }

            if (report) {
                append("\n\n").append(CrashReportFormatter.markdown(analysis))
            }
        }

        return ToolResult.text(text, structured)
    }

    /**
     * `action=context`: one crash plus the log window around it.
     *
     * The crash record already says *what* failed; "what was the device doing 5 s before and
     * after" is what usually explains it. The window is scanned with the same [LogQuerySpec]
     * predicate the log tools use, so the sample matches what `read_logs` would return for that
     * time range - no second filtering implementation.
     */
    private suspend fun context(params: JsonObject): ToolResult {
        val id = params.intOrNull("id")
            ?: return ToolResult.Error("'id' is required for action=context", badRequest = true)

        val spanMs = (params.intOrNull("span_ms") ?: DEFAULT_CONTEXT_SPAN_MS)
            .coerceIn(1, MAX_CONTEXT_SPAN_MS)

        val pair = withContext(Dispatchers.IO) {
            getCrashAndLogByIdFlowUseCase(id.toLong()).first()
        } ?: return ToolResult.Error("No crash with id $id", badRequest = true)

        val crash = pair.first
        val fromMs = crash.dateAndTime - spanMs
        val toMs = crash.dateAndTime + spanMs

        val spec = LogQuerySpec(fromTime = fromMs, toTime = toMs)

        val window = withContext(Dispatchers.Default) {
            val lines = getLogsSnapshotUseCase()

            val levelCounts = IntArray(LogLevel.entries.size)
            val tags = HashMap<String, Int>()
            val sample = ArrayList<LogLine>()

            var matched = 0

            for (line in lines) {
                if (!spec.matches(line)) continue

                matched++

                val ordinal = line.level.ordinal

                if (ordinal in levelCounts.indices) levelCounts[ordinal]++

                tags[line.tag] = (tags[line.tag] ?: 0) + 1

                sample.add(line)
            }

            WindowStats(
                matched = matched,
                buffered = lines.size,
                levelCounts = levelCounts,
                tags = tags.entries
                    .sortedByDescending { it.value }
                    .take(TOP_TAGS)
                    .map { it.key to it.value },
                // The tail is the part closest to the crash: the last lines before/after it
                sample = if (sample.size > MAX_SAMPLE_LINES) sample.subList(sample.size - MAX_SAMPLE_LINES, sample.size) else sample,
            )
        }

        val structured = JsonObject().apply {
            addProperty("action", ACTION_CONTEXT)
            addProperty("id", crash.id)
            addProperty("package", crash.packageName)
            addProperty("app_name", crash.appName ?: "")
            addProperty("type", crash.crashType.name)
            addProperty("time_ms", crash.dateAndTime)
            addProperty("time", formatTime(crash.dateAndTime))

            add(
                "window",
                JsonObject().apply {
                    addProperty("from_ms", fromMs)
                    addProperty("to_ms", toMs)
                    addProperty("span_ms", spanMs)
                },
            )

            addProperty("lines", window.matched)
            addProperty("buffered", window.buffered)

            add(
                "levels",
                JsonObject().apply {
                    LogLevel.entries.forEach { level ->
                        val count = window.levelCounts.getOrNull(level.ordinal) ?: 0

                        if (count > 0) addProperty(level.letter, count)
                    }
                },
            )

            add(
                "top_tags",
                JsonArray().apply {
                    window.tags.forEach { (tag, count) ->
                        add(
                            JsonObject().apply {
                                addProperty("tag", tag)
                                addProperty("count", count)
                            },
                        )
                    }
                },
            )

            if (window.sample.isNotEmpty()) {
                addProperty(
                    "sample",
                    buildString {
                        window.sample.forEachIndexed { index, line ->
                            if (index > 0) append('\n')
                            McpLogLine.appendFormatted(this, line)
                        }
                    },
                )
            }
        }

        val text = buildString {
            append("Crash #").append(crash.id).append(' ').append(formatTime(crash.dateAndTime))
            append(' ').append(crash.crashType.name).append(' ').append(crash.packageName).append('\n')
            append("Window ").append(formatTime(fromMs)).append(" .. ").append(formatTime(toMs))
            append(" (+/-").append(spanMs).append(" ms): ")
            append(window.matched).append(" of ").append(window.buffered).append(" buffered lines\n")

            if (window.sample.isNotEmpty()) {
                append(structured.get("sample")?.asString.orEmpty())
            } else {
                append("No buffered line falls into this window.")
            }
        }

        return ToolResult.text(text, structured)
    }

    /** Level histogram + top tags + sample of the lines inside one crash window. */
    private class WindowStats(
        val matched: Int,
        val buffered: Int,
        val levelCounts: IntArray,
        val tags: List<Pair<String, Int>>,
        val sample: List<LogLine>,
    )

    private fun formatTime(time: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(time))

    private companion object {
        const val ACTION_LIST = "list"
        const val ACTION_GET = "get"
        const val ACTION_DIAGNOSE = "diagnose"
        const val ACTION_CONTEXT = "context"
        const val DEFAULT_LIMIT = 10
        const val MAX_LIMIT = 50
        const val MAX_FRAMES = 60

        const val DEFAULT_CONTEXT_SPAN_MS = 5_000
        const val MAX_CONTEXT_SPAN_MS = 60_000
        const val MAX_SAMPLE_LINES = 60
        const val TOP_TAGS = 8
    }
}
