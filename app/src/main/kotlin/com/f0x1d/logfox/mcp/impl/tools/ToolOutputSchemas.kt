package com.f0x1d.logfox.mcp.impl.tools

import com.google.gson.JsonObject

/**
 * Builders for the `outputSchema` advertised by [com.f0x1d.logfox.mcp.api.McpTool].
 *
 * Protocol 2025-06-18 lets a tool describe its `structuredContent`. Clients then parse a
 * stable, typed payload instead of scraping the text answer - which is both cheaper and
 * removes a whole class of "the model misread its own tool output" bugs.
 *
 * The schemas here deliberately stay shallow (type-level): they are documentation for the
 * client, not a validator that must be kept in sync with every nested field.
 */
internal fun prop(type: String): JsonObject = JsonObject().apply {
    addProperty("type", type)
}

internal fun arraySchema(itemsType: String = "object"): JsonObject = JsonObject().apply {
    addProperty("type", "array")
    add("items", prop(itemsType))
}

internal fun objectSchema(vararg fields: Pair<String, JsonObject>): JsonObject = JsonObject().apply {
    addProperty("type", "object")
    add(
        "properties",
        JsonObject().apply {
            fields.forEach { (name, schema) -> add(name, schema) }
        },
    )
}

/** `read_logs`: the incremental id window (used by plain reads and by `wait_ms` polls). */
internal val logWindowOutputSchema: JsonObject = objectSchema(
    "mode" to prop("string"),
    "count" to prop("integer"),
    "first_id" to prop("integer"),
    "last_id" to prop("integer"),
    "filter" to prop("string"),
    "buffer_size" to prop("integer"),
    "buffer_first_id" to prop("integer"),
    "buffer_last_id" to prop("integer"),
    "timed_out" to prop("boolean"),
    "waited_ms" to prop("integer"),
    // since_id belonged to a buffer that was cleared/restarted: the window starts at the
    // oldest buffered line
    "reset" to prop("boolean"),
    // text budget stopped the window before `count` lines: count/first_id/last_id describe
    // only the lines actually present in the text
    "truncated" to prop("boolean"),
    // read_logs(id=...) returns this shape instead of the window fields above
    "found" to prop("boolean"),
    "id" to prop("integer"),
    "from_id" to prop("integer"),
    "to_id" to prop("integer"),
)

internal val searchOutputSchema: JsonObject = objectSchema(
    "scanned" to prop("integer"),
    "matched" to prop("integer"),
    "returned" to prop("integer"),
    "context" to prop("integer"),
    "since_id" to prop("integer"),
    "reset" to prop("boolean"),
    // search_logs has always emitted this; the schema did not declare it
    "truncated" to prop("boolean"),
)

internal val queryOutputSchema: JsonObject = objectSchema(
    "query" to prop("string"),
    // action=logcat_buffer: buffer name -> size in KiB after the call, plus the request outcome
    "buffers" to prop("object"),
    "applied" to prop("boolean"),
    "size_kib" to prop("integer"),
)

internal val clearedOutputSchema: JsonObject = objectSchema(
    "cleared" to prop("boolean"),
)

internal val statsOutputSchema: JsonObject = objectSchema(
    "total" to prop("integer"),
    "buffered" to prop("integer"),
    "since_id" to prop("integer"),
    "level" to prop("string"),
    "reset" to prop("boolean"),
    "newest_id" to prop("integer"),
    "oldest_id" to prop("integer"),
    "levels" to prop("object"),
    "top_tags" to arraySchema(),
    "top_packages" to arraySchema(),
    "recent_errors" to prop("string"),
    // the scan stopped early (deadline / line cap): the numbers describe what it looked at
    "truncated" to prop("boolean"),
)

internal val timelineOutputSchema: JsonObject = objectSchema(
    "from_ms" to prop("integer"),
    "to_ms" to prop("integer"),
    "bucket_ms" to prop("integer"),
    "total" to prop("integer"),
    "scanned" to prop("integer"),
    "buckets" to arraySchema(),
    "reset" to prop("boolean"),
    "truncated" to prop("boolean"),
)

internal val serverInfoOutputSchema: JsonObject = objectSchema(
    "name" to prop("string"),
    "protocolVersion" to prop("string"),
    "running" to prop("boolean"),
    "port" to prop("integer"),
    "bufferedLines" to prop("integer"),
    "filtersEnabled" to prop("integer"),
    "filters" to arraySchema(),
    "limits" to prop("object"),
)

/**
 * `server_diagnostics`: the transport counters of `/health` in structured form.
 *
 * Field names are the same as the REST payload on purpose - a client that learns one can read
 * the other, and `Monitor`-style dashboards keep working when the endpoint moves.
 */
internal val serverDiagnosticsOutputSchema: JsonObject = objectSchema(
    "running" to prop("boolean"),
    "bound" to prop("boolean"),
    "status" to prop("string"),
    "server" to prop("string"),
    "version" to prop("string"),
    "port" to prop("integer"),
    "tools" to prop("integer"),
    "protocol_version" to prop("string"),
    "requests" to prop("integer"),
    "connections" to prop("integer"),
    "active_connections" to prop("integer"),
    "avg_response_ms" to prop("integer"),
    "avg_queue_ms" to prop("integer"),
    "active_requests" to prop("integer"),
    "long_polls_active" to prop("integer"),
    "active_streams" to prop("integer"),
    "free_request_slots" to prop("integer"),
    "free_client_slots" to prop("integer"),
    "io_parallelism" to prop("integer"),
    "work_parallelism" to prop("integer"),
    "connection_parallelism" to prop("integer"),
    "queued_requests" to prop("integer"),
    "threads" to prop("integer"),
    "sessions" to prop("integer"),
    "sse_sessions" to prop("integer"),
    "errors" to prop("integer"),
    "write_timeouts" to prop("integer"),
    "stream_stalls" to prop("integer"),
    "rejected_busy" to prop("integer"),
    "rejected_streams" to prop("integer"),
    "rejected_malformed" to prop("integer"),
    "logs_stream_dropped" to prop("integer"),
    "session_queue_rejects" to prop("integer"),
    "gzip" to prop("boolean"),
    "gzip_min_bytes" to prop("integer"),
    "sse_last_event_id" to prop("boolean"),
    "uptime_s" to prop("integer"),
    "buffer_lines" to prop("integer"),
    "heap_used_kb" to prop("integer"),
    "heap_total_kb" to prop("integer"),
    "heap_max_kb" to prop("integer"),
)
