package com.f0x1d.logfox.mcp.impl.tools

import com.f0x1d.logfox.feature.logging.api.domain.GetLogcatBufferSizesUseCase
import com.f0x1d.logfox.feature.logging.api.domain.GetQueryFlowUseCase
import com.f0x1d.logfox.feature.logging.api.domain.SetLogcatBufferSizeUseCase
import com.f0x1d.logfox.feature.logging.api.domain.UpdateQueryUseCase
import com.f0x1d.logfox.feature.logging.api.exception.LogcatBufferException
import com.f0x1d.logfox.feature.logging.api.exception.LogcatBufferFailure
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
    private val getLogcatBufferSizesUseCase: GetLogcatBufferSizesUseCase,
    private val setLogcatBufferSizeUseCase: SetLogcatBufferSizeUseCase,
) : McpTool {

    override val name: String = "query"

    override val description: String =
        "Read or set the log filter query the app is using (action=get/set), or read/resize the " +
            "logcat ring buffers (action=logcat_buffer with optional size_kib and buffers). " +
            "Resizing goes through the selected terminal and needs Root, Shizuku or ADB."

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
                add(
                    "size_kib",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty(
                            "description",
                            "action=logcat_buffer: new size per buffer in KiB; omit to only read the current sizes",
                        )
                    },
                )
                add(
                    "buffers",
                    JsonObject().apply {
                        addProperty("type", "array")
                        add("items", JsonObject().apply { addProperty("type", "string") })
                        addProperty(
                            "description",
                            "action=logcat_buffer: optional buffer names (main, system, crash); default all",
                        )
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

            ACTION_LOGCAT_BUFFER -> handleLogcatBuffer(params)

            else -> ToolResult.Error("Unknown action '$action'. Use get, set or logcat_buffer.")
        }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: IllegalArgumentException) {
        // Parameter validation errors are client faults (HTTP 400 on REST, not 500).
        ToolResult.Error(e.message ?: "Invalid arguments", badRequest = true)
    } catch (e: Exception) {
        Timber.e(e, "MCP query failed")
        ToolResult.Error("Failed to access the query: ${e.message}")
    }

    private suspend fun handleLogcatBuffer(params: JsonObject): ToolResult {
        val sizeElement = params.get("size_kib")
        val requestedSize = if (sizeElement == null || sizeElement.isJsonNull) {
            null
        } else if (sizeElement.isJsonPrimitive) {
            val primitive = sizeElement.asJsonPrimitive
            when {
                primitive.isNumber -> primitive.asInt
                primitive.isString -> primitive.asString.trim().toIntOrNull()
                else -> null
            } ?: return ToolResult.Error("'size_kib' must be a positive integer")
        } else {
            return ToolResult.Error("'size_kib' must be a positive integer")
        }

        val buffersElement = params.get("buffers")
        val buffers = when {
            buffersElement == null || buffersElement.isJsonNull -> emptyList()
            buffersElement.isJsonArray -> buffersElement.asJsonArray.mapNotNull { element ->
                element.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
                    ?.asString?.trim()?.takeIf { it.isNotEmpty() }
            }.ifEmpty { return ToolResult.Error("'buffers' must be a non-empty array of strings") }
            else -> return ToolResult.Error("'buffers' must be an array of strings (main, system, crash)")
        }

        if (requestedSize == null) {
            val read = getLogcatBufferSizesUseCase()
            val sizes = read.getOrElse { throwable ->
                return ToolResult.Error(bufferFailureMessage(throwable))
            }
            return ToolResult.text(
                "Logcat buffers:\n" + formatBuffers(sizes),
                buffersJson(sizes),
            )
        }

        if (requestedSize <= 0) return ToolResult.Error("'size_kib' must be positive")

        val applied = setLogcatBufferSizeUseCase(buffers, requestedSize)
        val sizes = applied.getOrElse { throwable ->
            return ToolResult.Error(bufferFailureMessage(throwable))
        }

        return ToolResult.text(
            "Logcat buffers resized to $requestedSize KiB:\n" + formatBuffers(sizes),
            buffersJson(sizes).apply {
                addProperty("applied", true)
                addProperty("size_kib", requestedSize)
            },
        )
    }

    private fun bufferFailureMessage(throwable: Throwable): String {
        val exception = throwable as? LogcatBufferException
        val detail = exception?.message?.takeIf { it.isNotBlank() } ?: throwable.message.orEmpty()

        return if (exception?.reason == LogcatBufferFailure.PERMISSION) {
            "Permission denied by the current terminal ($detail). Switch «Terminal» to Root, " +
                "Shizuku or ADB, or pair wireless ADB first, then retry."
        } else {
            "Logcat buffer operation failed: $detail"
        }
    }

    private fun buffersJson(sizes: Map<String, Int>): JsonObject = JsonObject().apply {
        val buffersObject = JsonObject()

        sizes.toSortedMap().forEach { (name, sizeKiB) -> buffersObject.addProperty(name, sizeKiB) }

        add("buffers", buffersObject)
    }

    private fun formatBuffers(sizes: Map<String, Int>): String =
        sizes.toSortedMap().entries.joinToString("\n") { (name, sizeKiB) ->
            val readable = if (sizeKiB >= 1024 && sizeKiB % 1024 == 0) {
                "${sizeKiB / 1024} MiB ($sizeKiB KiB)"
            } else {
                "$sizeKiB KiB"
            }
            "$name: $readable"
        }

    private companion object {
        const val ACTION_GET = "get"
        const val ACTION_SET = "set"
        const val ACTION_LOGCAT_BUFFER = "logcat_buffer"
    }
}
