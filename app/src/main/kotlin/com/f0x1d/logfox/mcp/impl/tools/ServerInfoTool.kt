package com.f0x1d.logfox.mcp.impl.tools

import android.content.Context
import androidx.preference.PreferenceManager
import com.f0x1d.logfox.feature.logging.api.domain.GetLogsSnapshotUseCase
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
    private val getLogsSnapshotUseCase: GetLogsSnapshotUseCase,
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

    override suspend fun call(params: JsonObject): ToolResult = try {
        val preferences = PreferenceManager.getDefaultSharedPreferences(context)

        val buffered = runCatching { getLogsSnapshotUseCase().size }.getOrDefault(0)

        val json = JsonObject().apply {
            addProperty("name", "LogFox")
            addProperty("protocolVersion", PROTOCOL_VERSION)
            add(
                "supportedProtocolVersions",
                JsonArray().apply { SUPPORTED_PROTOCOL_VERSIONS.forEach { add(it) } },
            )
            addProperty("transport", "streamable-http (/mcp) with legacy sse (/sse)")
            addProperty("sessionHeader", "Mcp-Session-Id")
            addProperty("running", preferences.getBoolean(PREF_RUNNING, false))
            addProperty("port", preferences.getInt(PREF_ACTIVE_PORT, DEFAULT_PORT))
            addProperty("authenticationEnabled", preferences.getBoolean(PREF_AUTH, true))
            addProperty("bufferedLines", buffered)
        }

        ToolResult.text(json.toString())
    } catch (e: Exception) {
        Timber.e(e, "MCP server_info failed")
        ToolResult.Error("Failed to read server info: ${e.message}")
    }

    private companion object {
        const val PROTOCOL_VERSION = "2025-06-18"
        val SUPPORTED_PROTOCOL_VERSIONS = listOf("2025-06-18", "2025-03-26", "2024-11-05")

        const val DEFAULT_PORT = 8765

        // Mirrors McpServerManagerImpl's published state keys
        const val PREF_RUNNING = "pref_mcp_server_running"
        const val PREF_ACTIVE_PORT = "pref_mcp_server_active_port"
        const val PREF_AUTH = "pref_mcp_server_auth_enabled"
    }
}
