package com.f0x1d.logfox.mcp.impl.tools

import com.f0x1d.logfox.feature.crashes.api.diagnosis.CrashLogAnalyzer
import com.f0x1d.logfox.feature.crashes.api.diagnosis.CrashReportFormatter
import com.f0x1d.logfox.feature.crashes.api.domain.GetAllCrashesFlowUseCase
import com.f0x1d.logfox.feature.crashes.api.domain.GetCrashAndLogByIdFlowUseCase
import com.f0x1d.logfox.mcp.api.McpTool
import com.f0x1d.logfox.mcp.api.ToolResult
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
) : McpTool {

    override val name: String = "crashes"

    override val description: String =
        "Stored crash records and crash diagnosis. action=list (default) returns the newest " +
            "crashes (id, package, type, time); action=get or action=diagnose with id returns " +
            "the parsed exception, per-frame translation and a structured diagnosis (title, " +
            "severity, confidence, root cause, module, evidence, fix steps). Pass report=true " +
            "for the full Markdown report."

    override val inputSchema: JsonObject = JsonObject().apply {
        addProperty("type", "object")
        add(
            "properties",
            JsonObject().apply {
                add(
                    "action",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty("description", "list (default), get or diagnose")
                        add(
                            "enum",
                            JsonArray().apply {
                                add("list")
                                add("get")
                                add("diagnose")
                            },
                        )
                    },
                )
                add(
                    "id",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty("description", "Crash id (required for action=get / diagnose)")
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
    )

    override suspend fun call(params: JsonObject): ToolResult = try {
        when (val action = params.stringOrNull("action")?.trim()?.lowercase(Locale.ROOT) ?: ACTION_LIST) {
            ACTION_LIST -> list(params)
            ACTION_GET, ACTION_DIAGNOSE -> get(params, report = params.booleanOrNull("report", false))
            else -> ToolResult.Error("Unknown action '$action'. Use list, get or diagnose.", badRequest = true)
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

    private fun formatTime(time: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(time))

    private companion object {
        const val ACTION_LIST = "list"
        const val ACTION_GET = "get"
        const val ACTION_DIAGNOSE = "diagnose"
        const val DEFAULT_LIMIT = 10
        const val MAX_LIMIT = 50
        const val MAX_FRAMES = 60
    }
}
