package com.f0x1d.logfox.mcp.impl.tools

import com.f0x1d.logfox.mcp.api.McpTool
import com.f0x1d.logfox.mcp.api.ToolResult
import com.f0x1d.logfox.mcp.impl.objOrNull
import com.f0x1d.logfox.mcp.impl.strictStringOrNull
import com.f0x1d.logfox.mcp.impl.stringOrNull
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import java.util.Locale

/**
 * Base of the merged MCP tools (1.165).
 *
 * The server used to expose 26 single-purpose tools, several of them views of the very same
 * data (`read_logs` / `search_logs` / `clear_logs`, `log_stats` / `log_timeline` /
 * `search_and_stats`, `dns_events` / `dns_stats` / `http_transactions`, `apk_scan` / `apk_review`,
 * `dex_classes` / `dex_strings` / `dex_api`, ...). Every `tools/list` answer carried 26 JSON
 * schemas and a model had to pick between overlapping names. A composite shows one name and
 * one schema, picks the delegate named by `action` (default = the most used one) and forwards
 * the same arguments to it, so the implementation of each operation stays where it was.
 *
 * The merged input schema is the union of the delegate properties (first definition wins) plus
 * the `action` enum; nothing is rejected by a schema on the server side, so every field an
 * action accepts still reaches it unchanged.
 */
abstract class CompositeMcpTool : McpTool {

    /** `action` value -> the tool that implements it. Iteration order is the enum order. */
    protected abstract val delegates: Map<String, McpTool>

    /** Action used when the caller omits `action`. */
    protected abstract val defaultAction: String

    /** One line per action, appended to the `action` parameter description. */
    protected abstract val actionHints: Map<String, String>

    private val schema: JsonObject by lazy { buildSchema() }

    override val inputSchema: JsonObject
        get() = schema

    /**
     * A merged result is the delegate's payload verbatim, so no single shape can be promised:
     * declare the permissive `{"type":"object"}` so a client that requires a declared
     * `outputSchema` before reading `structuredContent` still gets it.
     */
    override val outputSchema: JsonObject
        get() = ANY_OBJECT_SCHEMA

    override val isLongPolling: Boolean
        get() = delegates.values.any { it.isLongPolling }

    private fun buildSchema(): JsonObject {
        val properties = JsonObject()

        properties.add(
            "action",
            JsonObject().apply {
                addProperty("type", "string")
                add("enum", JsonArray().apply { delegates.keys.forEach { add(it) } })
                addProperty(
                    "description",
                    "Operation: " + delegates.keys.joinToString("; ") { action ->
                        "$action = ${actionHints[action].orEmpty()}"
                    } + " (default: $defaultAction)",
                )
            },
        )

        delegates.values.forEach { tool ->
            tool.inputSchema.objOrNull("properties")?.entrySet()?.forEach { (key, value) ->
                if (key != "action" && !properties.has(key)) {
                    properties.add(key, value.deepCopy())
                }
            }
        }

        return JsonObject().apply {
            addProperty("type", "object")
            add("properties", properties)
        }
    }

    override suspend fun call(params: JsonObject): ToolResult {
        // strictStringOrNull: a present but non-string action (object/array) is a bad request,
        // not "no action" - falling back to the default action silently answered a completely
        // different request than the one the client sent (search became read, etc.)
        val action = params.strictStringOrNull("action")?.trim()?.lowercase(Locale.ROOT).orEmpty()
            .ifEmpty { defaultAction }

        val delegate = delegates[action] ?: return ToolResult.Error(
            "Unknown action '$action' for ${name}; available: ${delegates.keys.joinToString()}",
            badRequest = true,
        )

        return delegate.call(params)
    }

    override fun close() {
        delegates.values.forEach { it.close() }
    }

    companion object {
        private val ANY_OBJECT_SCHEMA: JsonObject = JsonObject().apply {
            addProperty("type", "object")
        }
    }
}

/** `logs`: read_logs (read) + search_logs (search) + clear_logs (clear). */
class LogsGroupTool(
    read: McpTool,
    search: McpTool,
    clear: McpTool,
) : CompositeMcpTool() {

    override val name: String = "logs"

    override val description: String =
        "Work with the captured log buffer: action=read (default) returns buffered log lines " +
            "(filters, paging, wait_ms long-poll with since_id or mode=live), action=search " +
            "finds lines matching contains/regex with optional context lines, action=clear " +
            "empties all logcat buffers."

    override val delegates: Map<String, McpTool> =
        mapOf("read" to read, "search" to search, "clear" to clear)

    override val defaultAction: String = "read"

    override val actionHints: Map<String, String> = mapOf(
        "read" to "buffered log lines (filters, paging, wait_ms long-poll)",
        "search" to "search the buffer (contains/regex, context lines)",
        "clear" to "clear all logcat buffers",
    )
}

/** `log_stats`: log_stats (summary) + log_timeline (timeline) + search_and_stats (search). */
class LogStatsGroupTool(
    summary: McpTool,
    timeline: McpTool,
    search: McpTool,
) : CompositeMcpTool() {

    override val name: String = "log_stats"

    override val description: String =
        "Statistics over the buffered logs: action=summary (default) counts lines per level, " +
            "top tags/packages and recent errors in one pass; action=timeline aggregates the " +
            "buffer into adaptive time buckets; action=search runs one pass that both counts " +
            "matches for a filter and returns the level histogram, top tags and a sample of " +
            "the matching lines."

    override val delegates: Map<String, McpTool> =
        mapOf("summary" to summary, "timeline" to timeline, "search" to search)

    override val defaultAction: String = "summary"

    override val actionHints: Map<String, String> = mapOf(
        "summary" to "level histogram, top tags/packages, recent errors",
        "timeline" to "time-bucket aggregation of the buffer",
        "search" to "single-pass filtered stats + sample lines",
    )
}

/** `export_logs`: export_logs (export) + get_stored_logs (stored). */
class ExportGroupTool(
    export: McpTool,
    stored: McpTool,
) : CompositeMcpTool() {

    override val name: String = "export_logs"

    override val description: String =
        "Export the buffered logs to a file or inspect stored files. action=export (default) " +
            "writes the (filtered) log buffer to a file under files/exports/ and returns its " +
            "path; action=stored lists and reads LogFox stored logs (crash dumps, recordings " +
            "and exports under files/crashes, files/recordings, files/exports)."

    override val delegates: Map<String, McpTool> = mapOf("export" to export, "stored" to stored)

    override val defaultAction: String = "export"

    override val actionHints: Map<String, String> = mapOf(
        "export" to "write the buffered logs to a file and return its path",
        "stored" to "list/read stored logs (crashes, recordings, exports)",
    )
}

/** `server`: server_info (info) + server_diagnostics (diagnostics). */
class ServerGroupTool(
    info: McpTool,
    diagnostics: McpTool,
) : CompositeMcpTool() {

    override val name: String = "server"

    override val description: String =
        "Report on this LogFox MCP server: action=info (default) returns protocol version, " +
            "transport, port, auth state, buffered log count and enabled filters; " +
            "action=diagnostics returns the request counters, timings and connection state."

    override val delegates: Map<String, McpTool> = mapOf("info" to info, "diagnostics" to diagnostics)

    override val defaultAction: String = "info"

    override val actionHints: Map<String, String> = mapOf(
        "info" to "server version, endpoints, counters, enabled filters",
        "diagnostics" to "request statistics and connection diagnostics",
    )
}

/** `network`: dns_events (dns) + dns_stats (dns_stats) + http_transactions (http). */
class NetworkGroupTool(
    dns: McpTool,
    dnsStats: McpTool,
    http: McpTool,
) : CompositeMcpTool() {

    override val name: String = "network"

    override val description: String =
        "Network captures produced by LogFox's own capture tools. action=dns (default) returns " +
            "the DNS queries captured by the DNS-only VPN tunnel (name, type, response, " +
            "timing); action=dns_stats aggregates them per domain (query count, last seen); " +
            "action=http returns the transactions captured by the local HTTP proxy."

    override val delegates: Map<String, McpTool> =
        mapOf("dns" to dns, "dns_stats" to dnsStats, "http" to http)

    override val defaultAction: String = "dns"

    override val actionHints: Map<String, String> = mapOf(
        "dns" to "captured DNS queries (name, type, response, timing)",
        "dns_stats" to "DNS queries aggregated per domain",
        "http" to "transactions captured by the local HTTP proxy",
    )
}

/** `apk`: apk_scan (scan) + apk_review (review). */
class ApkGroupTool(
    scan: McpTool,
    review: McpTool,
) : CompositeMcpTool() {

    override val name: String = "apk"

    override val description: String =
        "Static analysis of an installed APK. action=scan (default) reports version, " +
            "target/abi, permissions, exported components, native libraries and a keyword scan " +
            "of the dex bytecode; action=review scores the app 0-100 (grade A..F) from the " +
            "manifest as PackageManager reports it and the dex structure (classes, string " +
            "tables, API references) with the findings behind the score."

    override val delegates: Map<String, McpTool> = mapOf("scan" to scan, "review" to review)

    override val defaultAction: String = "scan"

    override val actionHints: Map<String, String> = mapOf(
        "scan" to "manifest, permissions, components, native libs, dex keyword scan",
        "review" to "0-100 security review score with findings",
    )
}

/** `dex`: dex_classes (classes) + dex_strings (strings) + dex_api (api). */
class DexGroupTool(
    classes: McpTool,
    strings: McpTool,
    api: McpTool,
) : CompositeMcpTool() {

    override val name: String = "dex"

    override val description: String =
        "Query the dex files of an installed APK. action=classes (default) lists classes " +
            "(name, dex, method/field counts, superclass, source) paged with limit/offset; " +
            "action=strings searches the string tables (contains/regex); action=api finds the " +
            "references to an API (owner, owner#member or glob)."

    override val delegates: Map<String, McpTool> =
        mapOf("classes" to classes, "strings" to strings, "api" to api)

    override val defaultAction: String = "classes"

    override val actionHints: Map<String, String> = mapOf(
        "classes" to "classes of the APK (name, dex, counts, superclass)",
        "strings" to "search the dex string tables (contains/regex)",
        "api" to "references to an API (owner / owner#member / glob)",
    )
}
