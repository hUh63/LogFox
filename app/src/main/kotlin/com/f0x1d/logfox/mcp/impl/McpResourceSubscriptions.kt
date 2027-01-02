package com.f0x1d.logfox.mcp.impl

import com.google.gson.JsonObject
import java.util.Locale

/**
 * Resource update subscriptions and resource-cache invalidation rules.
 *
 * Pure functions (plus the shared URI constants) so both tool-call entry points - JSON-RPC
 * `tools/call` and REST `/tools/{name}/call` - apply identical rules and the rules can be
 * unit-tested without a running server.
 */

internal const val SUBSCRIBABLE_URI_BUFFER = "logfox://buffer"
internal const val SUBSCRIBABLE_URI_NOTES = "logfox://notes"
internal const val SUBSCRIBABLE_URI_VIRTUAL_DISPLAY = "logfox://virtual_display"

private val SUBSCRIBABLE_URIS = setOf(
    SUBSCRIBABLE_URI_BUFFER,
    SUBSCRIBABLE_URI_NOTES,
    SUBSCRIBABLE_URI_VIRTUAL_DISPLAY,
)

/** Human-readable list used in the -32602 error for non-subscribable URIs. */
internal val SUBSCRIBABLE_URIS_DESCRIPTION: String = SUBSCRIBABLE_URIS.joinToString(", ")

/** Resources that emit `notifications/resources/updated` to subscribers. */
internal fun isSubscribableResourceUri(uri: String?): Boolean = uri != null && uri in SUBSCRIBABLE_URIS

/** `NotesTool` actions that modify notes on disk (everything else - list/get/search/... - is read-only). */
internal val NOTES_MUTATING_ACTIONS: Set<String> = setOf("create", "update", "delete")

/**
 * Whether [arguments] of the `notes` tool asks for a write.
 *
 * Mirrors `NotesTool`'s own normalisation (`trim().lowercase()`, default action `"list"`).
 * A non-string `action` value answers true conservatively (the tool itself will reject it with
 * an error result, and the caller only invalidates caches for non-error `ToolResult.Value`s).
 */
internal fun isNotesMutationArguments(arguments: JsonObject?): Boolean {
    val element = arguments?.get("action") ?: return false
    if (element.isJsonNull) return false
    if (!element.isJsonPrimitive || !element.asJsonPrimitive.isString) return true

    val action = element.asString.trim().lowercase(Locale.ROOT)

    return action in NOTES_MUTATING_ACTIONS
}
