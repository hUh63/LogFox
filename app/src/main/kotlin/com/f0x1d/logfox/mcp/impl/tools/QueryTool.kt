package com.f0x1d.logfox.mcp.impl.tools

import com.f0x1d.logfox.feature.logging.api.domain.GetQueryFlowUseCase
import com.f0x1d.logfox.feature.logging.api.domain.UpdateQueryUseCase
import com.f0x1d.logfox.mcp.api.McpTool
import com.f0x1d.logfox.mcp.api.ToolResult
import com.f0x1d.logfox.mcp.impl.stringOrNull
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.flow.first
import timber.log.Timber
import java.util.Locale

/**
 * `query`: the app's log filter query.
 *
 * Replaces `get_query` + `set_query`, which were two tools with the same output schema and the
 * same subject - only the direction differed. One tool with an action removes a schema from every
 * `tools/list` response and the "which of the two do I call" decision from the model.
 */
class QueryTool(
    private val getQueryFlowUseCase: GetQueryFlowUseCase,
    private val updateQueryUseCase: UpdateQueryUseCase,
) : McpTool {

    override val name: String = "query"

    override val description: String =
        "Read or set the log filter query the app is using. action=get (default) returns it, " +
            "action=set applies the 'query' argument. Setting it changes what the app shows too."

    override val inputSchema: JsonObject = JsonObject().apply {
        addProperty("type", "object")

        add(
            "properties",
            JsonObject().apply {
                add(
                    "action",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty("description", "get (default) or set")
                        addProperty("default", ACTION_GET)
                    },
                )
                add(
                    "query",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty("description", "Filter query string, required for action=set")
                    },
                )
            },
        )

        // 'action' is documented and implemented as optional (default: get); declaring it
        // required made strict clients reject the get call they wanted to make
    }

    override val outputSchema: JsonObject = queryOutputSchema

    override suspend fun call(params: JsonObject): ToolResult = try {
        when (val action = params.stringOrNull("action")?.trim()?.lowercase(Locale.ROOT) ?: ACTION_GET) {
            ACTION_GET -> {
                val query = getQueryFlowUseCase().first().orEmpty()

                Timber.d("MCP query/get: query='$query'")

                ToolResult.text(query, JsonObject().apply { addProperty("query", query) })
            }

            ACTION_SET -> {
                // A missing 'query' used to be treated as "" and silently wiped the app's filter
                // while the response claimed success. Clearing is still possible - by sending an
                // explicit empty string.
                val element = params.get("query")

                if (element == null || element.isJsonNull) {
                    return ToolResult.Error(
                        "'query' is required for action=set (send an empty string to clear it).",
                    )
                }

                // Only a JSON string is accepted: stringOrNull() -> orEmpty() turned an array,
                // object, boolean or number into "" (wiping the user's filter) or into "true"
                if (!element.isJsonPrimitive || !element.asJsonPrimitive.isString) {
                    return ToolResult.Error(
                        "'query' must be a string (e.g. {\"query\": \"level:ERROR\"}).",
                        badRequest = true,
                    )
                }

                val query = element.asJsonPrimitive.asString

                updateQueryUseCase(query)

                Timber.d("MCP query/set: query='$query'")

                ToolResult.text(
                    "Query set: $query",
                    JsonObject().apply { addProperty("query", query) },
                )
            }

            else -> ToolResult.Error("Unknown action '$action'. Use get or set.")
        }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        Timber.e(e, "MCP query failed")
        ToolResult.Error("Failed to access the query: ${e.message}")
    }

    private companion object {
        const val ACTION_GET = "get"
        const val ACTION_SET = "set"
    }
}
