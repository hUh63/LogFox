package com.f0x1d.logfox.mcp.impl.tools

import android.content.Context
import com.f0x1d.logfox.dex.ApkAnalyzer
import com.f0x1d.logfox.dex.DexApkIndex
import com.f0x1d.logfox.dex.DexClassInfo
import com.f0x1d.logfox.dex.DexWildcard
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
 * `dex_classes` tool: the class list of an installed APK, straight from its `class_defs`.
 *
 * No decompiler is involved - a class row is the descriptor turned into `java.lang.String` plus
 * the superclass, the source file name and the method / field counts the `class_data_item`
 * declares. Read only.
 */
class DexClassesTool(
    private val context: Context,
    private val index: DexApkIndex,
    private val analyzer: ApkAnalyzer,
) : McpTool {

    override val name: String = "dex_classes"

    override val description: String =
        "List the classes of an installed APK, parsed out of the dex files: javaName, the dex it " +
            "lives in, method and field counts, superclass and source file. 'query' filters by a " +
            "substring of the class name or by a simple glob (*Activity, com.example.*). Paged with " +
            "limit/offset; 'total' is the number of matching classes in the whole APK. Read only."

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
                        addProperty("description", "Substring of the class name, or a * / ? glob (empty lists from the first class)")
                    },
                )
                add(
                    "limit",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty("description", "Classes to return (default $DEFAULT_LIMIT, max $MAX_LIMIT)")
                    },
                )
                add(
                    "offset",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty("description", "Index of the first match to return (default 0)")
                    },
                )
            },
        )
        add("required", JsonArray().apply { add("package") })
    }

    override val outputSchema: JsonObject = objectSchema(
        "package" to prop("string"),
        "query" to prop("string"),
        "total" to prop("integer"),
        "offset" to prop("integer"),
        "limit" to prop("integer"),
        "truncated" to prop("boolean"),
        "classes" to arraySchema("object"),
    )

    override suspend fun call(params: JsonObject): ToolResult = try {
        val packageName = params.stringOrNull("package")?.trim().orEmpty()

        if (packageName.isEmpty()) {
            return ToolResult.Error("'package' is required", badRequest = true)
        }

        val query = params.stringOrNull("query")?.trim().orEmpty()
        val limit = (params.intOrNull("limit") ?: DEFAULT_LIMIT).coerceIn(1, MAX_LIMIT)
        val offset = (params.intOrNull("offset") ?: 0).coerceAtLeast(0)

        val snapshot = withContext(Dispatchers.IO) { load(packageName) }
            ?: return ToolResult.Error("Package '$packageName' is not installed", badRequest = true)

        var total = 0
        val page = ArrayList<DexClassInfo>(limit)

        for (info in snapshot.classes) {
            if (!matches(info, query)) continue

            if (total >= offset && page.size < limit) page.add(info)

            total += 1
        }

        val structured = JsonObject().apply {
            addProperty("package", packageName)
            addProperty("query", query)
            addProperty("total", total)
            addProperty("offset", offset)
            addProperty("limit", limit)
            addProperty("truncated", snapshot.truncated)
            add(
                "classes",
                JsonArray().apply {
                    page.forEach { info ->
                        add(
                            JsonObject().apply {
                                addProperty("java_name", info.javaName)
                                addProperty("dex", info.dexName)
                                addProperty("method_count", info.methodCount)
                                addProperty("field_count", info.fieldCount)
                                addProperty("superclass", info.superclass ?: "")
                                addProperty("source_file", info.sourceFile ?: "")
                            },
                        )
                    }
                },
            )
        }

        val text = buildString {
            append(packageName).append(": ").append(total).append(" classes")
            if (query.isNotEmpty()) append(" matching '").append(query).append('\'')
            append(", showing ").append(page.size).append(" from ").append(offset).append('\n')

            if (snapshot.truncated) {
                append("the dex scan stopped at the parse budget: the list may be incomplete\n")
            }

            page.forEach { info ->
                append("  ").append(info.javaName)
                append(" [").append(info.dexName).append(", ")
                append(info.methodCount).append(" methods, ").append(info.fieldCount).append(" fields")
                if (!info.superclass.isNullOrEmpty()) append(", extends ").append(info.superclass)
                append("]\n")
            }
        }

        ToolResult.text(text, structured)
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (e: IllegalArgumentException) {
        ToolResult.Error(e.message ?: "Invalid arguments", badRequest = true)
    } catch (throwable: Throwable) {
        if (throwable is CancellationException) throw throwable

        Timber.e(throwable, "MCP dex_classes failed")

        ToolResult.Error("Failed to list classes: ${throwable.message ?: throwable.javaClass.simpleName}")
    }

    private fun load(packageName: String) =
        analyzer.apkFile(context, packageName)?.let { apkFile -> index.snapshot(apkFile) }

    private fun matches(info: DexClassInfo, query: String): Boolean = when {
        query.isEmpty() -> true
        DexWildcard.hasWildcard(query) -> DexWildcard.matches(query, info.javaName)
        else -> info.javaName.contains(query, ignoreCase = true)
    }

    private companion object {
        const val DEFAULT_LIMIT = 50
        const val MAX_LIMIT = 500
    }
}
