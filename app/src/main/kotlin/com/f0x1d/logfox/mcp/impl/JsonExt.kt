package com.f0x1d.logfox.mcp.impl

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import java.util.Locale

/**
 * Field readers shared by every tool.
 *
 * Deliberately free of `runCatching`: each call allocated a lambda + `Result`, and the swallowed
 * exceptions hid "a number where a string was expected" as "missing field" for 10-20 fields on
 * every tool call. A primitive's `asString` never throws for string/number/boolean, so testing
 * the primitive type first gives the same answers without the allocations.
 */
internal fun JsonObject.stringOrNull(key: String): String? {
    val element = get(key) ?: return null

    if (!element.isJsonPrimitive) return null

    val primitive = element.asJsonPrimitive

    return if (primitive.isString || primitive.isNumber || primitive.isBoolean) {
        primitive.asString
    } else {
        null
    }
}

/**
 * A `long` argument that must really be an integer when present.
 *
 * `runCatching { element.asLong }.getOrNull()` turned `since_id: "abc"` into "no filter",
 * which silently returned the whole buffer (or the wrong window) as if the filter had matched
 * everything. A present, non-integer value now throws [IllegalArgumentException]; the tools map
 * that to `ToolResult.Error(badRequest = true)` (HTTP 400) with the message naming the field.
 * Whole-valued floats (`60.0`) and numeric strings (`"60"`) are still accepted.
 */
internal fun JsonObject.strictLongOrNull(key: String): Long? {
    val element = get(key) ?: return null

    if (element.isJsonNull) return null

    if (!element.isJsonPrimitive) {
        throw IllegalArgumentException("'$key' must be an integer")
    }

    val primitive = element.asJsonPrimitive

    if (primitive.isBoolean) {
        throw IllegalArgumentException("'$key' must be an integer")
    }

    val text = primitive.asString.trim()

    text.toLongOrNull()?.let { return it }

    if (primitive.isNumber) {
        // BigDecimal.longValueExact() checks BOTH integrality and the exact Long range without
        // Double rounding: converting via Double rounded `-9223372036854775809` up to -2^63
        // (accepting an out-of-range value as Long.MIN_VALUE).
        val exact = runCatching { java.math.BigDecimal(text).longValueExact() }.getOrNull()
        if (exact != null) return exact
    }

    throw IllegalArgumentException("'$key' must be an integer, got '${text.take(32)}'")
}

/** An `int` argument that must really be an integer when present (see [strictLongOrNull]). */
internal fun JsonObject.strictIntOrNull(key: String): Int? {
    val value = strictLongOrNull(key) ?: return null

    if (value < Int.MIN_VALUE || value > Int.MAX_VALUE) {
        throw IllegalArgumentException("'$key' is out of range for a 32-bit integer: $value")
    }

    return value.toInt()
}

/**
 * Like [stringOrNull] but a present, non-string value (array / object / null) is an error
 * instead of "the field was not sent": `notes action=update` with `title: {"a": 1}` used to keep
 * the old title silently and answer "updated".
 */
internal fun JsonObject.strictStringOrNull(key: String): String? {
    val element = get(key) ?: return null

    if (element.isJsonNull) return null

    if (!element.isJsonPrimitive) {
        throw IllegalArgumentException("'$key' must be a string")
    }

    return element.asJsonPrimitive.asString
}

/**
 * Integer argument, strict when present (see [strictIntOrNull]).
 *
 * Used to return null for `"abc"`, booleans or objects and let every caller substitute its
 * default (`count` default page size, `offset` = 0, `status` filter dropped) — so a client
 * typo silently ran a *different* query and got an apparently successful answer. It also used
 * `primitive.asInt`, which truncates `3.7` to `3` and wraps 64-bit JSON numbers modulo 2^32
 * (`4294967296` became `0`). Now absent/null returns null and a bad value throws
 * [IllegalArgumentException] (mapped by every tool to a `badRequest` tool error / HTTP 400).
 */
internal fun JsonObject.intOrNull(key: String): Int? = strictIntOrNull(key)

/** Long argument, strict when present (see [intOrNull] and [strictLongOrNull]). */
internal fun JsonObject.longOrNull(key: String): Long? = strictLongOrNull(key)

/**
 * Reads a boolean flag.
 *
 * Accepts a real JSON boolean and the string spellings `"true"` / `"false"` clients (LLMs)
 * routinely send: the old rule required `isBoolean`, so `read_logs` with `compact: "true"`
 * compressed its output while `export_logs` with `include_device_info: "true"` silently dropped
 * the device info - two rules for the same kind of parameter.
 */
internal fun JsonObject.booleanOrNull(key: String, default: Boolean = false): Boolean {
    val element = get(key) ?: return default

    if (!element.isJsonPrimitive) return default

    val primitive = element.asJsonPrimitive

    if (primitive.isBoolean) return primitive.asBoolean

    if (primitive.isString) {
        // Locale.ROOT: under a Turkish locale "TRUE".lowercase() is "true" but "I" maps to
        // dotless ı, so a plain lowercase() makes parsing depend on the device language
        return when (primitive.asString.trim().lowercase(Locale.ROOT)) {
            "true" -> true
            "false" -> false
            else -> default
        }
    }

    return default
}

internal fun JsonObject.jsonArrayOrNull(key: String): JsonArray? {
    val element = get(key) ?: return null

    return if (element.isJsonArray) element.asJsonArray else null
}

internal fun JsonObject.objOrNull(key: String): JsonObject? {
    val element = get(key) ?: return null

    if (!element.isJsonObject) return null

    return element.asJsonObject
}
