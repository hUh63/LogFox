package com.f0x1d.logfox.mcp.impl.tools

import com.f0x1d.logfox.feature.crashes.api.diagnosis.CrashLogAnalyzer
import com.f0x1d.logfox.feature.crashes.api.diagnosis.CrashReportFormatter
import com.f0x1d.logfox.feature.crashes.api.domain.GetAllCrashesFlowUseCase
import com.f0x1d.logfox.feature.crashes.api.domain.GetCrashAndLogByIdFlowUseCase
import com.f0x1d.logfox.feature.crashes.api.domain.SyncDropboxCrashesUseCase
import com.f0x1d.logfox.feature.crashes.api.model.AppCrashesQuery
import com.f0x1d.logfox.feature.crashes.api.model.CrashType
import com.f0x1d.logfox.feature.crashes.api.model.DropboxSyncResult
import com.f0x1d.logfox.feature.logging.api.domain.GetLogsSnapshotUseCase
import com.f0x1d.logfox.feature.logging.api.model.LogLevel
import com.f0x1d.logfox.feature.logging.api.model.LogLine
import com.f0x1d.logfox.mcp.api.McpTool
import com.f0x1d.logfox.mcp.api.ToolResult
import com.f0x1d.logfox.mcp.api.model.McpLogLine
import com.f0x1d.logfox.mcp.impl.LogQuerySpec
import com.f0x1d.logfox.mcp.impl.booleanOrNull
import com.f0x1d.logfox.mcp.impl.intOrNull
import com.f0x1d.logfox.mcp.impl.lowerBound
import com.f0x1d.logfox.mcp.impl.stringOrNull
import com.f0x1d.logfox.mcp.impl.upperBound
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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
    /**
     * Dropbox import. Nullable with a default so the tool table can be built without it: the
     * importer lives in the app module (it needs a terminal), and `action=dropbox_refresh`
     * answers with a clear message instead of failing to construct when it is not wired.
     */
    private val syncDropboxCrashesUseCase: SyncDropboxCrashesUseCase? = null,
) : McpTool {

    override val name: String = "crashes"

    override val description: String =
        "Stored crash records and crash diagnosis. action=list (default) returns the newest " +
            "crashes (id, package, type, time), filterable by package (substring), type " +
            "(JAVA/JNI/ANR), since_ms/until_ms and order (newest or oldest); action=get or " +
            "action=diagnose with id returns " +
            "the parsed exception, per-frame translation and a structured diagnosis (title, " +
            "severity, confidence, root cause, module, evidence, fix steps). Pass report=true " +
            "for the full Markdown report. action=context with id returns the crash plus the " +
            "log window around it (crash time +/- span_ms, default $DEFAULT_CONTEXT_SPAN_MS ms): " +
            "level histogram, top tags and a sample of the buffered lines. " +
            "action=dropbox_refresh pulls the crashes the system itself kept in its dropbox " +
            "(dumpsys dropbox, through the terminal the user selected) and stores the ones that " +
            "are not in the crash list yet: it WRITES to the crash database and may post a crash " +
            "notification, and needs a Root/Shizuku/ADB terminal (with the unprivileged default " +
            "terminal the call fails with a permission error)."

    override val inputSchema: JsonObject = JsonObject().apply {
        addProperty("type", "object")
        add(
            "properties",
            JsonObject().apply {
                add(
                    "action",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty("description", "list (default), get, diagnose, context or dropbox_refresh")
                        add(
                            "enum",
                            JsonArray().apply {
                                add("list")
                                add("get")
                                add("diagnose")
                                add("context")
                                add(ACTION_DROPBOX_REFRESH)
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
                    "package",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty("description", "action=list: only crashes whose package contains this text")
                    },
                )
                add(
                    "type",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty("description", "action=list: only this crash type")
                        add(
                            "enum",
                            JsonArray().apply {
                                CrashType.entries.forEach { add(it.name) }
                            },
                        )
                    },
                )
                add(
                    "since_ms",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty("description", "action=list: only crashes at or after this epoch-millisecond time")
                    },
                )
                add(
                    "until_ms",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty("description", "action=list: only crashes at or before this epoch-millisecond time")
                    },
                )
                add(
                    "order",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty("description", "action=list: newest (default) or oldest first")
                        add(
                            "enum",
                            JsonArray().apply {
                                add(ORDER_NEWEST)
                                add(ORDER_OLDEST)
                            },
                        )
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
        "stored" to prop("integer"),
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
        // action=dropbox_refresh: what the system dropbox kept and what was imported
        "found" to prop("integer"),
        "imported" to prop("integer"),
        "duplicates" to prop("integer"),
        "skipped" to prop("integer"),
        "failed" to prop("integer"),
        "truncated" to prop("boolean"),
        "failures" to arraySchema("string"),
    )

    override suspend fun call(params: JsonObject): ToolResult = try {
        when (val action = params.stringOrNull("action")?.trim()?.lowercase(Locale.ROOT) ?: ACTION_LIST) {
            ACTION_LIST -> list(params)
            ACTION_GET, ACTION_DIAGNOSE -> get(params, report = params.booleanOrNull("report", false))
            ACTION_CONTEXT -> context(params)
            ACTION_DROPBOX_REFRESH -> refreshDropbox()
            else -> ToolResult.Error(
                "Unknown action '$action'. Use list, get, diagnose, context or $ACTION_DROPBOX_REFRESH.",
                badRequest = true,
            )
        }
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (throwable: Throwable) {
        // Cancellation is rethrown above; one bad log file / row must not kill the request
        if (throwable is CancellationException) throw throwable

        if (throwable is IllegalArgumentException) {
            return ToolResult.Error(throwable.message ?: "Invalid arguments", badRequest = true)
        }

        Timber.e(throwable, "MCP crashes failed")
        ToolResult.Error("Failed to read crashes: ${throwable.message ?: throwable.javaClass.simpleName}")
    }

    private suspend fun list(params: JsonObject): ToolResult {
        val limit = (params.intOrNull("limit") ?: DEFAULT_LIMIT).coerceIn(1, MAX_LIMIT)

        val packageFilter = params.stringOrNull("package")?.trim()?.takeIf { it.isNotEmpty() }

        val typeText = params.stringOrNull("type")?.trim()?.takeIf { it.isNotEmpty() }
        val type = when (typeText) {
            null -> null
            else -> CrashType.entries.firstOrNull { entry ->
                entry.name.equals(typeText, ignoreCase = true) ||
                    entry.readableName.equals(typeText, ignoreCase = true)
            } ?: return ToolResult.Error(
                "Unknown crash type '$typeText'. Use ${CrashType.entries.joinToString(", ") { it.name }}.",
                badRequest = true,
            )
        }

        // A malformed bound is refused instead of being dropped: a filter that silently does
        // nothing returns the whole history and looks like the filter matched everything
        val sinceElement = params.get("since_ms")
        val sinceMs = if (sinceElement == null || sinceElement.isJsonNull) {
            null
        } else {
            runCatching { sinceElement.asLong }.getOrNull()
                ?: return ToolResult.Error("since_ms must be an epoch-millisecond number.", badRequest = true)
        }

        val untilElement = params.get("until_ms")
        val untilMs = if (untilElement == null || untilElement.isJsonNull) {
            null
        } else {
            runCatching { untilElement.asLong }.getOrNull()
                ?: return ToolResult.Error("until_ms must be an epoch-millisecond number.", badRequest = true)
        }

        if (sinceMs != null && untilMs != null && sinceMs > untilMs) {
            return ToolResult.Error("since_ms must not be after until_ms.", badRequest = true)
        }

        val orderText = params.stringOrNull("order")?.trim()?.lowercase(Locale.ROOT)
        val oldestFirst = when (orderText) {
            null, "", ORDER_NEWEST -> false
            ORDER_OLDEST -> true
            else -> return ToolResult.Error(
                "Unknown order '$orderText'. Use $ORDER_NEWEST or $ORDER_OLDEST.",
                badRequest = true,
            )
        }

        // Filtered and capped in SQLite: the tool used to read every stored crash and filter,
        // sort and cut the result in memory just to report `limit` of them
        val result = withContext(Dispatchers.IO) {
            getAllCrashesFlowUseCase.query(
                AppCrashesQuery(
                    packageQuery = packageFilter,
                    crashType = type,
                    sinceMs = sinceMs,
                    untilMs = untilMs,
                    oldestFirst = oldestFirst,
                    limit = limit,
                    offset = 0,
                ),
            )
        }

        val selected = result.crashes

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
            append("Crashes: ").append(selected.size).append(" of ").append(result.matched)

            if (result.matched != result.stored) {
                append(" matching (").append(result.stored).append(" stored)")
            }

            append('\n')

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
            // `total` is what the filters matched; `stored` is everything the device has, so a
            // filtered list can still say "3 of 12" instead of looking like the whole history
            addProperty("total", result.matched)
            addProperty("stored", result.stored)
            add("crashes", array)
        }

        return ToolResult.text(text, structured)
    }

    private suspend fun get(params: JsonObject, report: Boolean): ToolResult {
        val id = params.intOrNull("id")
            ?: return ToolResult.Error("'id' is required for action=get", badRequest = true)

        val bundle = withContext(Dispatchers.IO) {
            getCrashAndLogByIdFlowUseCase(id.toLong()).first()
        } ?: return ToolResult.Error("No crash with id $id", badRequest = true)

        val crash = bundle.crash
        // Diagnose the original log text: the display-formatted log may start every line with
        // the tag only (`AndroidRuntime: ...`) depending on the user's log display settings.
        val rawLog = bundle.rawLog ?: bundle.log.orEmpty()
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

        val bundle = withContext(Dispatchers.IO) {
            getCrashAndLogByIdFlowUseCase(id.toLong()).first()
        } ?: return ToolResult.Error("No crash with id $id", badRequest = true)

        val crash = bundle.crash
        val fromMs = crash.dateAndTime - spanMs
        val toMs = crash.dateAndTime + spanMs

        val spec = LogQuerySpec(fromTime = fromMs, toTime = toMs)

        val window = withContext(Dispatchers.Default) {
            val lines = getLogsSnapshotUseCase()

            // The time window is a contiguous range in the time-ordered buffer: two binary
            // searches bound the walk instead of linearly scanning all 60k buffered lines
            val lower = spec.lowerBound(lines, 0)
            val upperExclusive = spec.upperBound(lines)

            val levelCounts = IntArray(LogLevel.entries.size)
            val tags = HashMap<String, Int>()
            // Ring buffer: keep only the last MAX_SAMPLE_LINES matches (the part closest to
            // the crash) instead of collecting the entire window and slicing afterwards
            val sample = ArrayDeque<LogLine>(
                minOf(MAX_SAMPLE_LINES, (upperExclusive - lower).coerceAtLeast(0)),
            )

            var matched = 0

            for (position in lower until upperExclusive) {
                if ((position and 0x3F) == 0) currentCoroutineContext().ensureActive()

                val line = lines[position]
                if (!spec.matches(line)) continue

                matched++

                val ordinal = line.level.ordinal

                if (ordinal in levelCounts.indices) levelCounts[ordinal]++

                tags[line.tag] = (tags[line.tag] ?: 0) + 1

                if (sample.size >= MAX_SAMPLE_LINES) sample.removeFirst()
                sample.addLast(line)
            }

            WindowStats(
                matched = matched,
                buffered = lines.size,
                levelCounts = levelCounts,
                // O(K log TOP_TAGS) selection instead of sorting every distinct tag
                tags = topEntries(tags, TOP_TAGS).map { it.key to it.value },
                sample = sample.toList(),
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

    /**
     * `action=dropbox_refresh`: import what the system dropbox kept.
     *
     * This is the one action of this tool that writes. It is idempotent (entries already in the
     * crash list are counted as duplicates and not inserted again), so a client may retry it,
     * but it does add rows and may post a crash notification - which is why `crashes` is not in
     * the read-only tool set.
     */
    private suspend fun refreshDropbox(): ToolResult {
        val useCase = syncDropboxCrashesUseCase
            ?: return ToolResult.Error(
                "dropbox_refresh is not available: the dropbox import is not wired to the MCP " +
                    "server in this build.",
            )

        // The reader runs dumpsys through the terminal and the import writes rows: both are
        // blocking / IO bound
        return when (val result = withContext(Dispatchers.IO) { useCase() }) {
            is DropboxSyncResult.Failure -> ToolResult.Error(
                "Could not read the system dropbox (${result.reason}): ${result.message}",
            )

            is DropboxSyncResult.Success -> {
                val summary = result.summary

                val structured = JsonObject().apply {
                    addProperty("action", ACTION_DROPBOX_REFRESH)
                    addProperty("found", summary.found)
                    addProperty("imported", summary.stored)
                    addProperty("duplicates", summary.duplicates)
                    addProperty("skipped", summary.skipped)
                    addProperty("failed", summary.failed)
                    addProperty("truncated", summary.truncated)
                    add(
                        "failures",
                        JsonArray().apply { summary.failures.forEach { add(it) } },
                    )
                }

                val text = buildString {
                    append("System dropbox: ").append(summary.found).append(" crash entry(ies) read")
                    append(", ").append(summary.stored).append(" imported")
                    append(", ").append(summary.duplicates).append(" already stored")
                    append(", ").append(summary.skipped).append(" skipped")
                    append(", ").append(summary.failed).append(" failed\n")

                    if (summary.truncated) {
                        append("The dropbox output was capped; older entries were not read.\n")
                    }

                    if (summary.failures.isNotEmpty()) {
                        append("Some tags failed: ")
                        append(summary.failures.joinToString("; "))
                        append('\n')
                    }

                    if (summary.found == 0) {
                        append("The dropbox holds no crash LogFox can import.\n")
                    }

                    if (summary.stored == 0 && summary.duplicates > 0) {
                        append("Nothing new: these crashes are already in the crash list.\n")
                    }
                }

                ToolResult.text(text, structured)
            }
        }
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
        TIME_FORMAT.get()!!.format(Date(time))

    private companion object {
        /** Thread-local: SimpleDateFormat is expensive to build and not thread-safe. */
        val TIME_FORMAT: ThreadLocal<SimpleDateFormat> = ThreadLocal.withInitial {
            SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        }

        const val ACTION_LIST = "list"
        const val ACTION_GET = "get"
        const val ACTION_DIAGNOSE = "diagnose"
        const val ACTION_CONTEXT = "context"
        const val ACTION_DROPBOX_REFRESH = "dropbox_refresh"
        const val DEFAULT_LIMIT = 10
        const val MAX_LIMIT = 50
        const val MAX_FRAMES = 60

        const val DEFAULT_CONTEXT_SPAN_MS = 5_000
        const val MAX_CONTEXT_SPAN_MS = 60_000
        const val MAX_SAMPLE_LINES = 60
        const val TOP_TAGS = 8

        const val ORDER_NEWEST = "newest"
        const val ORDER_OLDEST = "oldest"
    }
}
