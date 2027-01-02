package com.f0x1d.logfox.mcp.impl.tools

import android.content.Context
import androidx.preference.PreferenceManager
import com.f0x1d.logfox.feature.filters.api.domain.GetAllEnabledFiltersFlowUseCase
import com.f0x1d.logfox.feature.logging.api.domain.GetBufferedLogsCountUseCase
import com.f0x1d.logfox.mcp.impl.buildQueryFromFilter
import com.f0x1d.logfox.mcp.impl.McpHttpServer
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import com.f0x1d.logfox.mcp.api.McpProtocol
import com.f0x1d.logfox.mcp.api.McpTool
import com.f0x1d.logfox.mcp.impl.runCatchingCancellable
import com.f0x1d.logfox.mcp.api.ToolResult
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import dagger.hilt.android.qualifiers.ApplicationContext
import timber.log.Timber

/**
 * `server_info`: what this server speaks and what it currently holds.
 *
 * Lets a client (or an assistant troubleshooting its own connection) confirm the protocol
 * version, transport, port and buffer size without guessing from a failed request.
 */
class ServerInfoTool(
    @ApplicationContext private val context: Context,
    private val getBufferedLogsCountUseCase: GetBufferedLogsCountUseCase,
    private val getAllEnabledFiltersFlowUseCase: GetAllEnabledFiltersFlowUseCase,
) : McpTool {

    override val name: String = "server_info"

    override val description: String =
        "Report this LogFox MCP server: protocol version, transport, port, whether the " +
            "access token is required, how many lines are buffered, and which log filters are " +
            "currently enabled (they hide lines from every read/search call, so an empty result " +
            "is often explained here). Use it to verify a connection and the environment."

    override val inputSchema: JsonObject = JsonObject().apply {
        addProperty("type", "object")
        add("properties", JsonObject())
    }

    override val outputSchema: JsonObject = serverInfoOutputSchema

    override suspend fun call(params: JsonObject): ToolResult = try {
        val preferences = PreferenceManager.getDefaultSharedPreferences(context)

        val buffered = runCatchingCancellable { getBufferedLogsCountUseCase() }.getOrDefault(0)

        val json = JsonObject().apply {
            addProperty("name", "LogFox")
            addProperty("protocolVersion", McpProtocol.VERSION)
            add(
                "supportedProtocolVersions",
                JsonArray().apply { McpProtocol.SUPPORTED_VERSIONS.forEach { add(it) } },
            )
            addProperty("transport", McpProtocol.TRANSPORT_DESCRIPTION)
            addProperty("sessionHeader", McpProtocol.HEADER_SESSION_ID)
            addProperty("running", preferences.getBoolean(PREF_RUNNING, false))
            addProperty("port", preferences.getInt(PREF_ACTIVE_PORT, DEFAULT_PORT))
            addProperty("authenticationEnabled", preferences.getBoolean(PREF_AUTH, true))
            addProperty("bufferedLines", buffered)

            // The enabled filters used to be a tool of their own (get_filters). They answer the
            // same question - "what is this server actually doing to my logs" - and are tiny,
            // so they belong in the environment report instead of costing a separate schema
            // Bounded: the filters come from the database, and an unbounded `first()` hung the
            // whole server_info call (and its request permit) when that query stalled
            val filters = withTimeoutOrNull(FILTERS_LOOKUP_MS) {
                runCatchingCancellable { getAllEnabledFiltersFlowUseCase().first() }.getOrDefault(emptyList())
            } ?: emptyList()

            add(
                "filters",
                JsonArray().apply {
                    filters.forEach { filter ->
                        add(
                            JsonObject().apply {
                                addProperty("name", filter.name.orEmpty())
                                addProperty("including", filter.including)
                                addProperty("query", buildQueryFromFilter(filter))
                            },
                        )
                    }
                },
            )

            addProperty("filtersEnabled", filters.size)

            // The server's own limits, so a client can tell "the server is refusing me because
            // every slot is busy" from "the server is broken" without reading the source
            add(
                "limits",
                JsonObject().apply {
                    addProperty("max_clients", McpHttpServer.MAX_CLIENTS)
                    addProperty("max_concurrent_requests", McpHttpServer.MAX_CONCURRENT_REQUESTS)
                    addProperty("max_concurrent_streams", McpHttpServer.MAX_CONCURRENT_STREAMS)
                    addProperty("stream_max_lifetime_ms", McpHttpServer.STREAM_MAX_LIFETIME_MS)
                },
            )
        }

        // Short human summary; the full machine-readable payload comes once in structuredContent
        ToolResult.text(
            "LogFox MCP server info: " + json.entrySet().joinToString(", ") { entry ->
                if (entry.value.isJsonPrimitive) "${entry.key}=${entry.value.asString}" else entry.key
            },
            json,
        )
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: IllegalArgumentException) {
        // Parameter validation errors are client faults (HTTP 400 on REST, not 500).
        ToolResult.Error(e.message ?: "Invalid arguments", badRequest = true)
    } catch (e: Exception) {
        Timber.e(e, "MCP server_info failed")
        ToolResult.Error("Failed to read server info: ${e.message}")
    }

    private companion object {
        const val DEFAULT_PORT = 8765

        /** How long the enabled-filters query may take before server_info answers without it. */
        const val FILTERS_LOOKUP_MS = 2_000L

        // Mirrors McpServerManagerImpl's published state keys
        const val PREF_RUNNING = "pref_mcp_server_running"
        const val PREF_ACTIVE_PORT = "pref_mcp_server_active_port"
        const val PREF_AUTH = "pref_mcp_server_auth_enabled"
    }
}
