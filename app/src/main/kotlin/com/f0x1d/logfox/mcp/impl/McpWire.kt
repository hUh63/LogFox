package com.f0x1d.logfox.mcp.impl

import com.google.gson.JsonElement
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
internal class McpJsonBody(
    val value: JsonObject?,
    val tooDeep: Boolean,
    /** Valid JSON was parsed, but the top-level value was an array or scalar (not an object). */
    val nonObject: Boolean = false,
)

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

    val parsed = runCatching { JsonParser.parseString(body) }.getOrNull()
        ?: return McpJsonBody(null, tooDeep = false)

    val value = parsed.takeIf { it.isJsonObject }?.asJsonObject
    return McpJsonBody(value, false, value == null)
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

/** One user-fillable argument of a [McpPrompt]. */
internal data class McpPromptArgument(
    val name: String,
    val description: String,
    val required: Boolean,
)

/**
 * One prompt the server exposes via `prompts/list`.
 *
 * The [template] renders the user message from the (already validated) arguments, so the
 * server keeps exactly one implementation of a prompt's text and the wire layer stays free of
 * Android APIs (unit-testable without Robolectric).
 */
internal data class McpPrompt(
    val name: String,
    val title: String,
    val description: String,
    val arguments: List<McpPromptArgument>,
    val template: (Map<String, String>) -> String,
)

/** `prompts/list` result: the static shape, cached by the caller. */
internal fun promptsListJson(prompts: List<McpPrompt>): JsonObject = JsonObject().apply {
    add(
        "prompts",
        com.google.gson.JsonArray().apply {
            prompts.forEach { prompt ->
                add(
                    JsonObject().apply {
                        addProperty("name", prompt.name)
                        addProperty("title", prompt.title)
                        addProperty("description", prompt.description)

                        if (prompt.arguments.isNotEmpty()) {
                            add(
                                "arguments",
                                com.google.gson.JsonArray().apply {
                                    prompt.arguments.forEach { argument ->
                                        add(
                                            JsonObject().apply {
                                                addProperty("name", argument.name)
                                                addProperty("description", argument.description)
                                                addProperty("required", argument.required)
                                            },
                                        )
                                    }
                                },
                            )
                        }
                    },
                )
            }
        },
    )
}

/**
 * `prompts/get` result for [prompt] filled from [arguments] (all required ones present and
 * every value non-null - the caller validates that).
 *
 * One user message carrying the rendered text, the shape every MCP client renders natively.
 * Extra unknown arguments are ignored rather than rejected: a client template that grew a
 * new knob keeps working against an older server.
 */
internal fun promptGetJson(prompt: McpPrompt, arguments: Map<String, String>): JsonObject =
    JsonObject().apply {
        addProperty("description", prompt.description)
        add(
            "messages",
            com.google.gson.JsonArray().apply {
                add(
                    JsonObject().apply {
                        addProperty("role", "user")
                        add(
                            "content",
                            JsonObject().apply {
                                addProperty("type", "text")
                                addProperty("text", prompt.template(arguments))
                            },
                        )
                    },
                )
            },
        )
    }

/** Value of [arguments] for [name]; an argument that was sent but is null counts as absent. */
internal fun promptArgument(arguments: JsonObject?, name: String): String? {
    val element = arguments?.get(name) ?: return null

    return runCatching {
        element.takeIf { it.isJsonPrimitive && !it.isJsonNull }?.asString
    }.getOrNull()
}

/**
 * Validates the `prompts/get` arguments for [prompt]: returns the resolved values, or the
 * name of the first missing required argument.
 */
internal fun resolvedPromptArguments(
    prompt: McpPrompt,
    arguments: JsonObject?,
): Map<String, String> {
    val resolved = HashMap<String, String>()

    for (argument in prompt.arguments) {
        val value = promptArgument(arguments, argument.name)

        if (value != null) {
            resolved[argument.name] = value
        } else if (argument.required) {
            return emptyMap()
        }
    }

    return resolved
}

/** First required argument of [prompt] that [arguments] does not carry, or null when complete. */
internal fun firstMissingPromptArgument(prompt: McpPrompt, arguments: JsonObject?): String? =
    prompt.arguments.firstOrNull { it.required && promptArgument(arguments, it.name) == null }?.name

internal data class JsonRpcEnvelopeError(
    val code: Int,
    val message: String,
    /** False for notifications (no `id` member): JSON-RPC never answers a notification. */
    val respond: Boolean,
)

/**
 * Strict JSON-RPC 2.0 envelope validation (used before any method dispatch).
 *
 * Unlike the old lenient check, a missing or non-string `jsonrpc` is rejected, and an explicit
 * `"id": null` is an Invalid Request (`-32600` with a null-id response) rather than silently
 * being misclassified as a notification. Only a member `id` that is truly absent is a
 * notification.
 */
internal fun jsonRpcEnvelopeError(message: JsonObject): JsonRpcEnvelopeError? {
    val isNotification = !message.has("id")
    val jsonrpc = message.get("jsonrpc")
    if (jsonrpc == null || !jsonrpc.isJsonPrimitive || !jsonrpc.asJsonPrimitive.isString ||
        jsonrpc.asString != "2.0"
    ) {
        return JsonRpcEnvelopeError(
            -32600,
            "Invalid Request: jsonrpc must be \"2.0\"",
            respond = !isNotification,
        )
    }

    if (!isNotification) {
        val id = message.get("id")
        if (id.isJsonNull || !id.isJsonPrimitive ||
            !(id.asJsonPrimitive.isNumber || id.asJsonPrimitive.isString)
        ) {
            return JsonRpcEnvelopeError(
                -32600,
                "Invalid Request: id must be a string or number",
                respond = true,
            )
        }
    }

    val method = message.get("method")
    if (method == null || !method.isJsonPrimitive || !method.asJsonPrimitive.isString ||
        method.asString.isEmpty()
    ) {
        return JsonRpcEnvelopeError(
            -32600,
            "Invalid Request: method must be a non-empty string",
            respond = !isNotification,
        )
    }

    return null
}

/** Bounded, collision-safe in-flight request key (long ids are SHA-256 digested, not dropped). */
internal fun jsonRpcRequestKey(scope: String, id: JsonElement?): String? {
    if (id == null || id.isJsonNull || !id.isJsonPrimitive) return null

    val primitive = id.asJsonPrimitive
    val kind = when {
        primitive.isNumber -> "n"
        primitive.isString -> "s"
        else -> return null
    }

    val raw = runCatching { primitive.asString }.getOrNull() ?: return null
    val token = if (raw.length <= 64) {
        "$kind:$raw"
    } else {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(raw.toByteArray(Charsets.UTF_8))
        val hex = CharArray(digest.size * 2)
        val alphabet = "0123456789abcdef"
        for (i in digest.indices) {
            val v = digest[i].toInt() and 0xFF
            hex[i * 2] = alphabet[v ushr 4]
            hex[i * 2 + 1] = alphabet[v and 0x0F]
        }
        "h:" + String(hex)
    }

    return "$scope\u0000$token"
}

/**
 * Shared `arguments` shape check for `tools/call` and `prompts/get`: returns an error message
 * when `arguments` is present (and not `null`) but is not a JSON object, else null.
 *
 * Never cast via `JsonObject.getAsJsonObject(key)` on untrusted params: Gson implements that
 * as a plain cast, so `"arguments": "abc"` threw `ClassCastException` and surfaced to the
 * client as `-32603 Internal error` instead of `-32602`.
 */
internal fun nonObjectArgumentsError(params: JsonObject?): String? {
    val element = params?.get("arguments") ?: return null

    return if (element.isJsonNull || element.isJsonObject) {
        null
    } else {
        "Invalid params: arguments must be an object"
    }
}

/**
 * Top-level JSON-RPC `params` shape check for this server (every MCP method we implement uses
 * object params, never positional array params): non-object, non-null `params` is rejected with
 * -32602 instead of being silently treated as `{}` (which produced misleading "missing field"
 * errors like "Missing resource uri").
 */
internal fun nonObjectParamsError(message: JsonObject): String? {
    val params = message.get("params") ?: return null

    return if (params.isJsonNull || params.isJsonObject) {
        null
    } else {
        "Invalid params: params must be an object"
    }
}

/**
 * Error response for a failure thrown around `handleJsonRpc` (timeout, busy admission,
 * unexpected exception). Returns `null` for notifications (`id` absent or `null`):
 * JSON-RPC forbids answering a notification, and the timeout/busy wrappers used to build
 * `errorResponse(null, ...)` for them anyway, pushing `{"id":null,"error":...}` onto the
 * client's stream where it matches no pending request.
 */
internal fun jsonRpcRequestErrorOrNull(
    message: com.google.gson.JsonObject,
    code: Int,
    errorMessage: String,
): com.google.gson.JsonObject? {
    val id = message.get("id") ?: return null
    if (id.isJsonNull) return null

    return com.google.gson.JsonObject().apply {
        addProperty("jsonrpc", "2.0")
        add("id", id)
        add(
            "error",
            com.google.gson.JsonObject().apply {
                addProperty("code", code)
                addProperty("message", errorMessage)
            },
        )
    }
}
