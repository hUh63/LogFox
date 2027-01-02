package com.f0x1d.logfox.mcp.impl

import com.google.gson.JsonObject
import com.google.gson.JsonParser

/**
 * Pure-JVM MCP request/body primitives.
 *
 * Kept free of Android APIs so `app:testDebugUnitTest` can run the exact 1.161 regression
 * (a `Lazy` default argument captured on an empty body and carried across `copy()`) without
 * Robolectric or a running server. `McpHttpServer` typealiases its `HttpRequest` to
 * [McpRequest] so both the server and the tests exercise the same type.
 */
internal class McpJsonBody(val value: JsonObject?, val tooDeep: Boolean)

internal data class McpRequest(
    val method: String,
    val path: String,
    val query: Map<String, String>,
    val body: String,
    val oversized: Boolean = false,
    val headers: Map<String, String> = emptyMap(),
    val keepAlive: Boolean = true,
    val connectionId: String = "",
    val peerHost: String = "",
    val authorized: Boolean = true,
    val originAllowed: Boolean = true,
    /**
     * The body parsed once per request: admission, routing and the tool handlers share it
     * instead of each running the nesting scan and Gson parse again.
     *
     * The default is only for instances built *with* their body. `readRequestInner` creates
     * the head-only request with an empty body and fills it in later via [withBody], which
     * explicitly rebuilds the lazy — `copy(body = ...)` alone keeps the captured empty body.
     */
    val parsedJson: Lazy<McpJsonBody> = lazy { parseMcpJsonBody(body, DEFAULT_MAX_JSON_DEPTH) },
) {
    /** Returns a copy with the real body AND a lazy bound to that body. */
    fun withBody(body: String, maxDepth: Int = DEFAULT_MAX_JSON_DEPTH): McpRequest =
        copy(body = body, parsedJson = lazy { parseMcpJsonBody(body, maxDepth) })
}

/**
 * Exact UTF-8 byte length of [text], counting surrogate pairs as 4 bytes. SSE session queue
 * budgets use this so Chinese text (3 bytes/char) and emoji (4 bytes) do not under-count the
 * queued payload by ~1.5x.
 */
internal fun mcpUtf8Length(text: String): Int {
    var bytes = 0
    var index = 0
    val length = text.length

    while (index < length) {
        val unit = text[index]

        when {
            unit.code < 0x80 -> bytes += 1
            unit.code < 0x800 -> bytes += 2
            Character.isHighSurrogate(unit) && index + 1 < length &&
                Character.isLowSurrogate(text[index + 1]) -> {
                bytes += 4
                index++
            }
            else -> bytes += 3
        }

        index++
    }

    return bytes
}

/** Depth limit of [parseMcpJsonBody]; the server passes its own [MAX_JSON_DEPTH]. */
internal const val DEFAULT_MAX_JSON_DEPTH = 64

/** Single-pass nesting guard + Gson parse of a JSON object body. */
internal fun parseMcpJsonBody(body: String, maxDepth: Int = DEFAULT_MAX_JSON_DEPTH): McpJsonBody {
    if (mcpJsonNestingTooDeep(body, maxDepth)) return McpJsonBody(null, true)

    val value = runCatching {
        JsonParser.parseString(body).takeIf { it.isJsonObject }?.asJsonObject
    }.getOrNull()

    return McpJsonBody(value, false)
}

/**
 * Linear scan for JSON nested deeper than [maxDepth]. Text inside a string is skipped so a
 * `{` in a log message is not mistaken for nesting. A deeply nested body would otherwise
 * overflow Gson's recursive parser (a `StackOverflowError` escapes `catch (Exception)`).
 */
internal fun mcpJsonNestingTooDeep(raw: String, maxDepth: Int = DEFAULT_MAX_JSON_DEPTH): Boolean {
    var depth = 0
    var inString = false
    var escaped = false

    for (char in raw) {
        if (inString) {
            when {
                escaped -> escaped = false
                char == '\\' -> escaped = true
                char == '"' -> inString = false
            }

            continue
        }

        when (char) {
            '"' -> inString = true
            '{', '[' -> if (++depth > maxDepth) return true
            '}', ']' -> if (depth > 0) depth--
        }
    }

    return false
}

/**
 * The `notifications/resources/updated` JSON-RPC notification for [uri], as sent over the SSE
 * `message` event to every session that subscribed via `resources/subscribe`.
 *
 * A plain `JsonObject` (no `id`): notifications must not carry one, and the SSE writer takes
 * the serialised form as-is.
 */
internal fun resourceUpdatedNotification(uri: String): JsonObject = JsonObject().apply {
    addProperty("jsonrpc", "2.0")
    addProperty("method", "notifications/resources/updated")
    add(
        "params",
        JsonObject().apply { addProperty("uri", uri) },
    )
}
