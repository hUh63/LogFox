package com.f0x1d.logfox.mcp.impl.tools

import android.content.Context
import androidx.preference.PreferenceManager
import com.f0x1d.logfox.feature.logging.api.domain.GetBufferedLogsCountUseCase
import com.f0x1d.logfox.mcp.api.McpProtocol
import com.f0x1d.logfox.mcp.api.McpTool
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
) : McpTool {

    override val name: String = "server_info"

    override val description: String =
        "Report this LogFox MCP server: protocol version, transport, port, whether the " +
            "access token is required, and how many lines are buffered. Use it to verify a " +
            "connection before reading logs."

    override val inputSchema: JsonObject = JsonObject().apply {
        addProperty("type", "object")
        add("properties", JsonObject())
    }

    override val outputSchema: JsonObject = serverInfoOutputSchema

    override suspend fun call(params: JsonObject): ToolResult = try {
        val preferences = PreferenceManager.getDefaultSharedPreferences(context)

        val buffered = runCatching { getBufferedLogsCountUseCase() }.getOrDefault(0)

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
        }

        ToolResult.text(json.toString(), json)
    } catch (e: Exception) {
        Timber.e(e, "MCP server_info failed")
        ToolResult.Error("Failed to read server info: ${e.message}")
    }

    private companion object {
        const val DEFAULT_PORT = 8765

        // Mirrors McpServerManagerImpl's published state keys
        const val PREF_RUNNING = "pref_mcp_server_running"
        const val PREF_ACTIVE_PORT = "pref_mcp_server_active_port"
        const val PREF_AUTH = "pref_mcp_server_auth_enabled"
    }
}
