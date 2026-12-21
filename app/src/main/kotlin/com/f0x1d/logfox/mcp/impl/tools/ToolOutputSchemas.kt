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
)

internal val queryOutputSchema: JsonObject = objectSchema(
    "query" to prop("string"),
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
)

internal val timelineOutputSchema: JsonObject = objectSchema(
    "from_ms" to prop("integer"),
    "to_ms" to prop("integer"),
    "bucket_ms" to prop("integer"),
    "total" to prop("integer"),
    "scanned" to prop("integer"),
    "buckets" to arraySchema(),
    "reset" to prop("boolean"),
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
