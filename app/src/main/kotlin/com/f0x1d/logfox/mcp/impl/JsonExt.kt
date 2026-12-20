package com.f0x1d.logfox.mcp.impl

import com.google.gson.JsonArray
import com.google.gson.JsonObject

internal fun JsonObject.stringOrNull(key: String): String? {
    val element = get(key) ?: return null

    if (!element.isJsonPrimitive) return null

    return runCatching { element.asString }.getOrNull()
}

internal fun JsonObject.intOrNull(key: String): Int? {
    val element = get(key) ?: return null

    if (!element.isJsonPrimitive) return null

    return runCatching { element.asInt }.getOrNull()
}

internal fun JsonObject.booleanOrNull(key: String, default: Boolean = false): Boolean {
    val element = get(key) ?: return default

    if (element.isJsonNull || !element.isJsonPrimitive || !element.asJsonPrimitive.isBoolean) return default

    return runCatching { element.asBoolean }.getOrDefault(default)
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
