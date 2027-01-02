package com.f0x1d.logfox.mcp.impl.tools

import android.content.Context
import com.f0x1d.logfox.dex.ApkAnalyzer
import com.f0x1d.logfox.dex.DexApkIndex
import com.f0x1d.logfox.mcp.api.McpTool
import com.f0x1d.logfox.mcp.api.ToolResult
import com.f0x1d.logfox.mcp.impl.intOrNull
import com.f0x1d.logfox.mcp.impl.stringOrNull
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * `dex_api` tool: who references an API in an installed APK.
 *
 * The answers come from an index built while walking the instruction stream of every method
 * body: an `invoke-*` records `owner#name`, an `sget` / `iget` records the field, and
 * `const-class` / `new-instance` / `check-cast` record the type itself. That is a reference
 * index, not a call graph: it says "this class mentions `Class.forName`", which is what the
 * SuperAnalysis rules and a human reading a log both need. Read only.
 */
class DexApiTool(
    private val context: Context,
    private val index: DexApkIndex,
    private val analyzer: ApkAnalyzer,
) : McpTool {

    override val name: String = "dex_api"

    override val description: String =
        "Find the references to an API in an installed APK: which classes mention it and how the " +
            "reference is spelled. query is an owner (java.lang.Class - every member plus the type " +
            "itself), an owner#member pair (java.lang.Class#forName, java.net.Socket) or a glob " +
            "(*Socket*, java.net.*). The index is built from the invoke-*, field access and type " +
            "instructions of every method body, so it sees members a string scan cannot. Read only."

    override val inputSchema: JsonObject = JsonObject().apply {
        addProperty("type", "object")

        add(
            "properties",
            JsonObject().apply {
                add(
                    "package",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty("description", "Package name of an installed app, e.g. com.example.app")
                    },
                )
                add(
                    "query",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty("description", "owner, owner#member, or a * / ? glob of either")
                    },
                )
                add(
                    "limit",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty("description", "References to return (default $DEFAULT_LIMIT, max $MAX_LIMIT)")
                    },
                )
            },
        )
        add(
            "required",
            JsonArray().apply {
                add("package")
                add("query")
            },
        )
    }

    override val outputSchema: JsonObject = objectSchema(
        "package" to prop("string"),
        "query" to prop("string"),
        "matched" to prop("integer"),
        "returned" to prop("integer"),
        "truncated" to prop("boolean"),
        "references" to arraySchema("object"),
    )

    override suspend fun call(params: JsonObject): ToolResult = try {
        val packageName = params.stringOrNull("package")?.trim().orEmpty()

        if (packageName.isEmpty()) {
            return ToolResult.Error("'package' is required", badRequest = true)
        }

        val query = params.stringOrNull("query")?.trim().orEmpty()

        if (query.isEmpty()) {
            return ToolResult.Error("'query' is required", badRequest = true)
        }

        val limit = (params.intOrNull("limit") ?: DEFAULT_LIMIT).coerceIn(1, MAX_LIMIT)

        val snapshot = withContext(Dispatchers.IO) { load(packageName) }
            ?: return ToolResult.Error("Package '$packageName' is not installed", badRequest = true)

        val matches = index.apiMatches(snapshot, query, limit)

        val structured = JsonObject().apply {
            addProperty("package", packageName)
            addProperty("query", query)
            addProperty("matched", matches.size)
            addProperty("returned", matches.size)
            addProperty("truncated", snapshot.truncated)
            add(
                "references",
                JsonArray().apply {
                    matches.forEach { match ->
                        add(
                            JsonObject().apply {
                                addProperty("api", match.api)
                                addProperty("caller_count", match.callers.size)
                                add(
                                    "callers",
                                    JsonArray().apply {
                                        match.callers.take(CALLER_LIMIT).forEach { caller ->
                                            add(caller.take(CALLER_LENGTH))
                                        }
                                    },
                                )
                            },
                        )
                    }
                },
            )
        }

        val text = buildString {
            append(packageName).append(": ").append(matches.size).append(" references match '")
            append(query).append("'\n")

            if (matches.isEmpty()) {
                append("No class of this APK mentions it.\n")
            }

            matches.forEach { match ->
                append("  ").append(match.api).append(" — ").append(match.callers.size).append(" callers")

                if (match.callers.isNotEmpty()) {
                    append(": ").append(match.callers.take(CALLER_LIMIT).joinToString(", ") { it.take(CALLER_LENGTH) })
                }

                append('\n')
            }
        }

        ToolResult.text(text, structured)
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (e: IllegalArgumentException) {
        ToolResult.Error(e.message ?: "Invalid arguments", badRequest = true)
    } catch (throwable: Throwable) {
        if (throwable is CancellationException) throw throwable

        Timber.e(throwable, "MCP dex_api failed")

        ToolResult.Error("Failed to look up references: ${throwable.message ?: throwable.javaClass.simpleName}")
    }

    private fun load(packageName: String) =
        analyzer.apkFile(context, packageName)?.let { apkFile -> index.snapshot(apkFile) }

    private companion object {
        const val DEFAULT_LIMIT = 50
        const val MAX_LIMIT = 200
        const val CALLER_LIMIT = 10
        const val CALLER_LENGTH = 120
    }
}
