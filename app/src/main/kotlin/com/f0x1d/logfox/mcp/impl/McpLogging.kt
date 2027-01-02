package com.f0x1d.logfox.mcp.impl

import com.google.gson.JsonObject

/**
 * MCP protocol logging (`logging/setLevel` + `notifications/message`).
 *
 * Levels are the eight RFC 5424 severities named by the MCP specification, most verbose first.
 * A session has no level until the client explicitly calls `logging/setLevel`, so an
 * unsubscribed session never gets unsolicited log notifications on its SSE stream.
 */
internal val MCP_LOG_LEVELS = listOf(
    "debug",
    "info",
    "notice",
    "warning",
    "error",
    "critical",
    "alert",
    "emergency",
)

private val MCP_LOG_LEVEL_RANKS: Map<String, Int> = MCP_LOG_LEVELS.withIndex().associate { (i, s) -> s to i }

/** Numeric severity of a valid level (0 = debug ... 7 = emergency), or null when invalid. */
internal fun mcpLogLevelRank(level: String?): Int? = level?.let(MCP_LOG_LEVEL_RANKS::get)

/**
 * Validation error for `logging/setLevel` params, or null when [params] carries a valid
 * `level` string. Non-object params must be rejected by the caller (nonObjectArgumentsError).
 */
internal fun loggingSetLevelError(params: JsonObject?): String? {
    if (params == null || !params.has("level") || params.get("level").isJsonNull) {
        return "Invalid params: logging/setLevel requires a level"
    }

    val level = params.stringOrNull("level")
        ?: return "Invalid params: level must be a string (${MCP_LOG_LEVELS.joinToString()})"

    if (mcpLogLevelRank(level) == null) {
        return "Invalid params: unknown log level '$level' (expected: ${MCP_LOG_LEVELS.joinToString()})"
    }

    return null
}

/** True when a message of [messageLevel] should be delivered to a session configured at [sessionLevel]. */
internal fun shouldSendMcpLog(sessionLevel: String?, messageLevel: String): Boolean {
    val threshold = mcpLogLevelRank(sessionLevel) ?: return false
    val severity = mcpLogLevelRank(messageLevel) ?: return false

    // Rank 0 is the most verbose: a message is delivered when its severity is at least the threshold
    return severity >= threshold
}

/** `notifications/message` JSON-RPC notification (no `id`, as required for notifications). */
internal fun loggingNotificationJson(level: String, logger: String, data: JsonObject): JsonObject =
    JsonObject().apply {
        addProperty("jsonrpc", "2.0")
        addProperty("method", "notifications/message")
        add(
            "params",
            JsonObject().apply {
                addProperty("level", level)
                addProperty("logger", logger)
                add("data", data)
            },
        )
    }

/**
 * Whether a refused (over-byte-budget) entry on the session queue deserves an `-32000`
 * `errorResponse` back to the client.
 *
 * Only *responses* (they carry an `id` member, so a pending request can match it) get a refusal:
 * for a notification `response.get("id")` is null, and pushing `{"id":null,"error":...}` into
 * the SSE stream produces a bogus JSON-RPC error frame that matches no client request.
 */
internal fun shouldSendQueueBudgetRefusal(response: JsonObject): Boolean = response.has("id")
