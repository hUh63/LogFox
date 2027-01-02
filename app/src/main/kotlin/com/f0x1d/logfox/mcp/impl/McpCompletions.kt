package com.f0x1d.logfox.mcp.impl

import com.google.gson.JsonArray
import com.google.gson.JsonObject

/** Result of `completion/complete`: either [error] (answer -32602) or the suggestions. */
internal data class McpCompletionResult(
    val values: List<String> = emptyList(),
    val hasMore: Boolean = false,
    val error: String? = null,
)

/**
 * Prompt argument auto-completion (`completion/complete` with `ref/prompt`).
 *
 * Pure functions over the static prompt descriptors so the argument/ref validation and the
 * prefix filtering are unit-testable without a running server. Only parameters with a known
 * finite vocabulary get static suggestions; open-ended parameters answer an empty completion
 * (a valid MCP response meaning "no suggestions", not an error).
 */

/** MCP caps `completion.values` at 100 entries per response. */
internal const val COMPLETION_MAX_VALUES = 100

/** Canonical logcat level letters in priority order (all maps to A last for readability). */
private val LOG_LEVEL_COMPLETIONS = listOf("V", "D", "I", "W", "E", "F", "A")

/** `(prompt name -> (argument name -> suggestions))` for arguments with a closed vocabulary. */
private val PROMPT_COMPLETION_TABLE: Map<String, Map<String, List<String>>> = mapOf(
    "investigate_logs" to mapOf("level" to LOG_LEVEL_COMPLETIONS),
)

/** Suggestions for one argument of one prompt, or null when it has no static vocabulary. */
internal fun promptArgumentVocabulary(promptName: String, argumentName: String): List<String>? =
    PROMPT_COMPLETION_TABLE[promptName]?.get(argumentName)

/**
 * Evaluate a `completion/complete` `params` object.
 *
 * - `ref` must be an object of `type: "ref/prompt"` naming an existing prompt, or
 *   `type: "ref/resource"` with a non-empty `uri` (resource completions filter [resourceUris]
 *   by the typed value, for clients completing resource URI arguments);
 * - for `ref/prompt`, `argument.name` must be an argument the prompt actually declares;
 * - `argument.value` is matched as a case-insensitive prefix, results capped at
 *   [COMPLETION_MAX_VALUES] with `hasMore` telling the client whether more exist.
 */
internal fun evaluateCompletionComplete(
    params: JsonObject?,
    prompts: List<McpPrompt>,
    resourceUris: List<String> = emptyList(),
): McpCompletionResult {
    val ref = params?.objOrNull("ref")
        ?: return McpCompletionResult(error = "Invalid params: completion requires a ref object")

    val refType = ref.stringOrNull("type")

    if (refType == "ref/resource") {
        val uri = ref.stringOrNull("uri")
        if (uri.isNullOrEmpty()) {
            return McpCompletionResult(error = "Invalid params: ref/resource requires a non-empty uri")
        }

        val argument = params.objOrNull("argument")
            ?: return McpCompletionResult(error = "Invalid params: completion requires an argument object")
        val typed = argument.stringOrNull("value").orEmpty()

        val matches = if (typed.isEmpty()) {
            resourceUris
        } else {
            resourceUris.filter { it.startsWith(typed, ignoreCase = true) }
        }

        val capped = matches.size > COMPLETION_MAX_VALUES

        return McpCompletionResult(
            values = if (capped) matches.take(COMPLETION_MAX_VALUES) else matches,
            hasMore = capped,
        )
    }

    if (refType != "ref/prompt") {
        return McpCompletionResult(
            error = "Unsupported completion ref type: ${refType ?: "missing"} (expected ref/prompt or ref/resource)",
        )
    }

    val promptName = ref.stringOrNull("name")
    val prompt = prompts.firstOrNull { it.name == promptName }
        ?: return McpCompletionResult(
            error = "Unknown prompt for completion: ${promptName.orEmpty()} (available: ${prompts.joinToString { it.name }})",
        )

    val argument = params.objOrNull("argument")
        ?: return McpCompletionResult(error = "Invalid params: completion requires an argument object")

    val argumentName = argument.stringOrNull("name")
    if (argumentName.isNullOrEmpty() || prompt.arguments.none { it.name == argumentName }) {
        return McpCompletionResult(
            error = "Unknown argument for prompt '${prompt.name}': ${argumentName.orEmpty()} " +
                "(arguments: ${prompt.arguments.joinToString { it.name }})",
        )
    }

    val typed = argument.stringOrNull("value").orEmpty()
    val vocabulary = promptArgumentVocabulary(prompt.name, argumentName)
        ?: return McpCompletionResult(values = emptyList(), hasMore = false)

    val matches = if (typed.isEmpty()) {
        vocabulary
    } else {
        vocabulary.filter { it.startsWith(typed, ignoreCase = true) }
    }

    val capped = matches.size > COMPLETION_MAX_VALUES

    return McpCompletionResult(
        values = if (capped) matches.take(COMPLETION_MAX_VALUES) else matches,
        hasMore = capped,
    )
}

/** `completion/complete` result JSON: `{ completion: { values, hasMore } }`. */
internal fun completionResultJson(result: McpCompletionResult): JsonObject = JsonObject().apply {
    add(
        "completion",
        JsonObject().apply {
            add(
                "values",
                JsonArray().apply { result.values.forEach { add(it) } },
            )
            addProperty("hasMore", result.hasMore)
        },
    )
}
