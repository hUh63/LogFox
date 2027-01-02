package com.f0x1d.logfox.mcp.impl.tools

import com.f0x1d.logfox.activitychain.ActivityChainPackageSummary
import com.f0x1d.logfox.activitychain.ActivityChainStore
import com.f0x1d.logfox.activitychain.ActivityHop
import com.f0x1d.logfox.mcp.api.McpTool
import com.f0x1d.logfox.mcp.api.ToolResult
import com.f0x1d.logfox.mcp.impl.intOrNull
import com.f0x1d.logfox.mcp.impl.stringOrNull
import com.google.gson.JsonArray
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * `activity_chain`: the activity launches recognised in the log the app is already collecting.
 *
 * The chains come from [ActivityChainStore], which is fed by the same log buffer the log screen
 * renders - nothing here starts a capture. Without a `package` the tool answers the package
 * summaries (who has a chain, how many steps, what was opened last); with one it answers the
 * chain of that package, oldest hop first. Every hop carries the source line it was recognised
 * from, because a `START` from `ActivityTaskManager` and a `kfzzs=` breadcrumb printed by the app
 * itself are not worth the same trust.
 */
class ActivityChainTool(
    private val store: ActivityChainStore,
) : McpTool {

    override val name: String = "activity_chain"

    override val description: String =
        "Return the activity launch chains recognised in the collected logcat: which package opened " +
            "which activity, in order, with the timestamp and the kind of line it was recognised " +
            "from (START = ActivityTaskManager/ActivityManager 'START u0 {cmp=pkg/.Act}', DISPLAYED " +
            "= 'Displayed pkg/.Act: +123ms', KFZZS = a 'kfzzs=activityName=' breadcrumb printed by " +
            "the app itself). With no parameter it answers one row per package that has a chain, " +
            "most recently updated first. With package=<name> it answers that package's chain, " +
            "oldest hop first (each hop also names the activity it was opened from). Parameters: " +
            "package (exact or substring of a tracked package), limit (default $DEFAULT_LIMIT, max " +
            "$MAX_LIMIT), contains (substring of the activity class name, hops only). The store " +
            "keeps the last $MAX_HOPS hops of at most $MAX_PACKAGES packages; an empty answer " +
            "means nothing was recognised yet (log collection has to be running), not that no " +
            "activity was ever started."

    override val inputSchema: JsonObject = JsonObject().apply {
        addProperty("type", "object")

        add(
            "properties",
            JsonObject().apply {
                add(
                    "package",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty(
                            "description",
                            "Package to read the chain of (exact name, or a substring of a tracked " +
                                "package). Omit it for the package summaries.",
                        )
                    },
                )
                add(
                    "limit",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty(
                            "description",
                            "Maximum number of rows to return (default $DEFAULT_LIMIT, max $MAX_LIMIT)",
                        )
                    },
                )
                add(
                    "contains",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty(
                            "description",
                            "Only hops whose activity class name contains this substring",
                        )
                    },
                )
            },
        )
    }

    override val outputSchema: JsonObject = objectSchema(
        "package" to prop("string"),
        "matched" to prop("boolean"),
        "buffered_packages" to prop("integer"),
        "buffered_hops" to prop("integer"),
        "total" to prop("integer"),
        "packages" to arraySchema(),
        "hops" to arraySchema(),
        "hint" to prop("string"),
    )

    override suspend fun call(params: JsonObject): ToolResult = try {
        val limit = (params.intOrNull("limit") ?: DEFAULT_LIMIT).coerceIn(1, MAX_LIMIT)

        val packageFilter = params.stringOrNull("package")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

        val contains = params.stringOrNull("contains")
            ?.trim()
            ?.lowercase(Locale.ROOT)
            ?.takeIf { it.isNotEmpty() }

        val timeFormat = TIME_FORMAT.get()!!

        val summaries = withContext(Dispatchers.Default) { store.summaries() }
        val totalHops = withContext(Dispatchers.Default) { store.hopCount() }

        val packages = JsonArray()
        val hops = JsonArray()
        var matched: String? = null
        var hint: String? = null

        val wanted = packageFilter?.let { filter -> findPackage(summaries, filter) }

        if (wanted == null) {
            summaries.take(limit).forEach { summary -> packages.add(summary.toJson(timeFormat)) }

            if (packageFilter != null) {
                hint = "No chain recorded for '$packageFilter'. The 'packages' list holds every " +
                    "package that has one; a package only appears once one of its launches was " +
                    "logged while LogFox was collecting."
            } else if (summaries.isEmpty()) {
                hint = "Nothing recognised yet: the chains are built from the log lines LogFox " +
                    "collects, so log collection has to be running for a launch to be seen."
            }
        } else {
            matched = wanted

            val chain = withContext(Dispatchers.Default) { store.chain(wanted) }
            val filtered = if (contains == null) {
                chain
            } else {
                chain.filter { hop -> hop.activity.lowercase(Locale.ROOT).contains(contains) }
            }

            // The chain is chronological, so the newest hops are its tail
            filtered.takeLast(limit).forEach { hop -> hops.add(hop.toJson(timeFormat)) }

            if (filtered.isEmpty()) {
                hint = if (contains == null) {
                    "The package has no hop left in the buffer."
                } else {
                    "No hop of '$wanted' contains '$contains'."
                }
            }
        }

        val json = JsonObject().apply {
            addNullable("package", matched)
            addProperty("matched", matched != null)
            addProperty("buffered_packages", summaries.size)
            addProperty("buffered_hops", totalHops)
            addProperty("total", if (matched == null) packages.size() else hops.size())
            add("packages", packages)
            add("hops", hops)
            addNullable("hint", hint)
        }

        ToolResult.text(describe(matched, summaries.size, totalHops, packages, hops), json)
    } catch (e: CancellationException) {
        throw e
    } catch (e: IllegalArgumentException) {
        // Parameter validation errors are client faults (HTTP 400 on REST, not 500).
        ToolResult.Error(e.message ?: "Invalid arguments", badRequest = true)
    } catch (e: Exception) {
        Timber.e(e, "MCP activity_chain failed")

        ToolResult.Error("Failed to read the activity chains: ${e.message}")
    }

    private fun findPackage(
        summaries: List<ActivityChainPackageSummary>,
        filter: String,
    ): String? {
        val exact = summaries.firstOrNull { summary -> summary.packageName == filter }
        if (exact != null) return exact.packageName

        val partial = summaries.firstOrNull { summary ->
            summary.packageName.contains(filter, ignoreCase = true)
        }

        return partial?.packageName
    }

    private fun describe(
        packageName: String?,
        packages: Int,
        hops: Int,
        summaryRows: JsonArray,
        hopRows: JsonArray,
    ): String {
        return buildString {
            append("Activity chains: ").append(packages).append(" packages with launches, ")
            append(hops).append(" hops buffered\n")

            if (packageName == null) {
                if (summaryRows.size() == 0) {
                    append("Nothing recorded yet.\n")
                }

                summaryRows.forEach { element ->
                    val row = element.asJsonObject
                    val name = row.get("package")?.asString.orEmpty()

                    append(name).append(' ')
                    append(row.get("steps")?.asInt ?: 0).append(" steps, last ")
                    append(row.get("last_activity")?.asString.orEmpty())
                    append(" at ").append(row.get("last_time")?.asString.orEmpty())
                    append('\n')
                }
            } else {
                append("Chain of ").append(packageName).append(":\n")

                if (hopRows.size() == 0) {
                    append("(no hop)\n")
                }

                hopRows.forEach { element ->
                    val row = element.asJsonObject

                    append(' ').append(row.get("time")?.asString.orEmpty()).append(' ')
                    append(row.get("source")?.asString.orEmpty()).append(' ')
                    append(row.get("activity")?.asString.orEmpty())

                    row.get("from")?.let { from ->
                        if (!from.isJsonNull) append(" (from ").append(from.asString).append(')')
                    }

                    if (row.get("same_package")?.asBoolean == false) append(" [other package]")

                    row.get("uid")?.let { uid ->
                        if (!uid.isJsonNull) append(" uid ").append(uid.asInt)
                    }

                    append('\n')
                }
            }
        }.trimEnd()
    }

    private fun ActivityChainPackageSummary.toJson(timeFormat: SimpleDateFormat): JsonObject =
        JsonObject().apply {
            addProperty("package", packageName)
            addProperty("steps", steps)
            addProperty("first_ts", firstTimestampMs)
            addProperty("last_ts", lastTimestampMs)
            addProperty("last_activity", lastActivity)
            addProperty("last_activity_short", lastActivityShort)
            addProperty("last_time", timeFormat.format(Date(lastTimestampMs)))
        }

    private fun ActivityHop.toJson(timeFormat: SimpleDateFormat): JsonObject = JsonObject().apply {
        addProperty("ts", timestampMs)
        addProperty("time", timeFormat.format(Date(timestampMs)))
        addProperty("activity", activity)
        addProperty("short_name", shortName)
        addProperty("activity_package", activityPackage)
        addProperty("same_package", samePackage)
        addNullable("from", fromActivity)
        addProperty("source", source.name)
        add("uid", if (uid == null) JsonNull.INSTANCE else JsonPrimitive(uid))
        addProperty("error_count", errorCount)
        addProperty("crash_count", crashCount)
        add("last_error_ts", if (lastErrorTimestampMs == null) JsonNull.INSTANCE else JsonPrimitive(lastErrorTimestampMs))
    }

    /**
     * Gson's `addProperty(key, null)` behaviour depends on its nullability annotations, which is
     * not something to bet a build on: an explicit [JsonNull] is always written.
     */
    private fun JsonObject.addNullable(key: String, value: String?) {
        add(key, if (value == null) JsonNull.INSTANCE else JsonPrimitive(value))
    }

    private companion object {
        /** Thread-local: SimpleDateFormat is expensive to build and not thread-safe. */
        val TIME_FORMAT: ThreadLocal<SimpleDateFormat> = ThreadLocal.withInitial {
            SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault())
        }

        const val DEFAULT_LIMIT = 100
        const val MAX_LIMIT = 500
        const val MAX_HOPS = 200
        const val MAX_PACKAGES = 200
    }
}
