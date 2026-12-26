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

internal fun JsonObject.intOrNull(key: String): Int? {
    val element = get(key) ?: return null

    if (!element.isJsonPrimitive) return null

    val primitive = element.asJsonPrimitive

    if (primitive.isBoolean) return null

    return try {
        if (primitive.isNumber) primitive.asInt else primitive.asString.trim().toIntOrNull()
    } catch (error: NumberFormatException) {
        null
    }
}

internal fun JsonObject.longOrNull(key: String): Long? {
    val element = get(key) ?: return null

    if (!element.isJsonPrimitive) return null

    val primitive = element.asJsonPrimitive

    if (primitive.isBoolean) return null

    return try {
        if (primitive.isNumber) primitive.asLong else primitive.asString.trim().toLongOrNull()
    } catch (error: NumberFormatException) {
        null
    }
}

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
