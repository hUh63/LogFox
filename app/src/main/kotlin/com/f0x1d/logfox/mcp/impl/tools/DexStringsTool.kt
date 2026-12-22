package com.f0x1d.logfox.mcp.impl.tools

import android.content.Context
import com.f0x1d.logfox.dex.ApkAnalyzer
import com.f0x1d.logfox.dex.DexApkIndex
import com.f0x1d.logfox.mcp.api.McpTool
import com.f0x1d.logfox.mcp.api.ToolResult
import com.f0x1d.logfox.mcp.impl.intOrNull
import com.f0x1d.logfox.mcp.impl.regex.SafeRegex
import com.f0x1d.logfox.mcp.impl.stringOrNull
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * `dex_strings` tool: search the string table of an installed APK.
 *
 * The strings are decoded from MUTF-8 one at a time (never as a `String(bytes, ISO_8859_1)` blob,
 * which turns every non-ASCII string into mojibake and made Chinese apps look string-less) and
 * the walk stops at `limit`, so the cost does not grow with the size of the app.
 *
 * A `regex` goes through [SafeRegex]: the pattern comes from the client and a backtracking
 * expression like `(a+)+` would otherwise run for minutes on a single dex string. Read only.
 */
class DexStringsTool(
    private val context: Context,
    private val index: DexApkIndex,
    private val analyzer: ApkAnalyzer,
) : McpTool {

    override val name: String = "dex_strings"

    override val description: String =
        "Search the string tables of an installed APK (all classes*.dex). Give 'contains' for a " +
            "case-insensitive substring or 'regex' for a regular expression (bounded, no " +
            "backreferences or lookaround). Each hit is one string that was found in the dex, with " +
            "the dex it came from. Chinese and emoji strings match correctly: the strings are " +
            "decoded as MUTF-8, not as raw bytes. Read only."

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
                    "contains",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty("description", "Case-insensitive substring to look for")
                    },
                )
                add(
                    "regex",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty("description", "Regular expression to look for (mutually exclusive with 'contains')")
                    },
                )
                add(
                    "limit",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty("description", "Strings to return (default $DEFAULT_LIMIT, max $MAX_LIMIT)")
                    },
                )
                add(
                    "max_length",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty("description", "Characters kept per string (default $DEFAULT_MAX_LENGTH, max $MAX_MAX_LENGTH)")
                    },
                )
            },
        )
        add("required", JsonArray().apply { add("package") })
    }

    override val outputSchema: JsonObject = objectSchema(
        "package" to prop("string"),
        "contains" to prop("string"),
        "regex" to prop("string"),
        "matched" to prop("integer"),
        "returned" to prop("integer"),
        "strings_scanned" to prop("integer"),
        "truncated" to prop("boolean"),
        "strings" to arraySchema("object"),
    )

    override suspend fun call(params: JsonObject): ToolResult = try {
        val packageName = params.stringOrNull("package")?.trim().orEmpty()

        if (packageName.isEmpty()) {
            return ToolResult.Error("'package' is required", badRequest = true)
        }

        val contains = params.stringOrNull("contains")?.takeIf { it.isNotEmpty() }
        val regex = params.stringOrNull("regex")?.takeIf { it.isNotEmpty() }

        if (contains == null && regex == null) {
            return ToolResult.Error("'contains' or 'regex' is required", badRequest = true)
        }

        if (contains != null && regex != null) {
            return ToolResult.Error("Give either 'contains' or 'regex', not both", badRequest = true)
        }

        val limit = (params.intOrNull("limit") ?: DEFAULT_LIMIT).coerceIn(1, MAX_LIMIT)
        val maxLength = (params.intOrNull("max_length") ?: DEFAULT_MAX_LENGTH).coerceIn(MIN_MAX_LENGTH, MAX_MAX_LENGTH)

        val compiled = if (regex != null) {
            runCatching { SafeRegex.compile(regex, ignoreCase = true) }.getOrElse { error ->
                return ToolResult.Error(
                    "Invalid regex: ${error.message ?: "could not be compiled"}",
                    badRequest = true,
                )
            }
        } else {
            null
        }

        val apkFile = withContext(Dispatchers.IO) { analyzer.apkFile(context, packageName) }
            ?: return ToolResult.Error("Package '$packageName' is not installed", badRequest = true)

        val matcher = compiled
        val needle = contains.orEmpty()

        // One predicate for both modes: the nullable matcher is copied into a local of the
        // lambda so the null check is a plain if instead of a smart cast on a captured value
        val accept: (String) -> Boolean = { value ->
            val compiledRegex = matcher

            if (compiledRegex != null) {
                compiledRegex.containsMatchIn(value)
            } else {
                value.contains(needle, ignoreCase = true)
            }
        }

        val result = withContext(Dispatchers.IO) {
            index.searchStrings(
                apkFile = apkFile,
                limit = limit,
                maxLength = maxLength,
                accept = accept,
            )
        }

        val structured = JsonObject().apply {
            addProperty("package", packageName)
            addProperty("contains", contains ?: "")
            addProperty("regex", regex ?: "")
            addProperty("matched", result.matches.size)
            addProperty("returned", result.matches.size)
            addProperty("strings_scanned", result.decoded)
            addProperty("truncated", result.truncated)
            add(
                "strings",
                JsonArray().apply {
                    result.matches.forEach { match ->
                        add(
                            JsonObject().apply {
                                addProperty("value", match.value)
                                addProperty("dex", match.dexName)
                                addProperty("index", match.index)
                            },
                        )
                    }
                },
            )
        }

        val text = buildString {
            append(packageName).append(": ")
            append(result.matches.size).append(" strings")
            if (result.truncated) append(" (stopped at the limit or the scan budget)")
            append(", ").append(result.decoded).append(" strings scanned\n")

            result.matches.forEach { match ->
                append("  [").append(match.dexName).append("] ").append(match.value).append('\n')
            }
        }

        ToolResult.text(text, structured)
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (throwable: Throwable) {
        if (throwable is CancellationException) throw throwable

        Timber.e(throwable, "MCP dex_strings failed")

        ToolResult.Error("Failed to search strings: ${throwable.message ?: throwable.javaClass.simpleName}")
    }

    private companion object {
        const val DEFAULT_LIMIT = 50
        const val MAX_LIMIT = 500
        const val DEFAULT_MAX_LENGTH = 200
        const val MIN_MAX_LENGTH = 16
        const val MAX_MAX_LENGTH = 1000
    }
}
