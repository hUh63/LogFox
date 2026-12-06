package com.f0x1d.logfox.mcp.api

/**
 * Protocol facts shared by the HTTP server and the tools that report them.
 *
 * Keeping a single source avoids the classic drift where `/help` and `server_info` claim a
 * version the transport does not actually speak.
 */
object McpProtocol {

    /** Newest revision this server implements (Streamable HTTP transport). */
    const val VERSION = "2025-06-18"

    /**
     * Revisions answered during `initialize`, newest first. A client asking for one of these
     * gets it back; anything else receives [VERSION].
     */
    val SUPPORTED_VERSIONS = listOf("2025-06-18", "2025-03-26", "2024-11-05")

    /** Streamable HTTP session header (returned by `initialize`, echoed by the client). */
    const val HEADER_SESSION_ID = "Mcp-Session-Id"

    const val TRANSPORT_DESCRIPTION = "streamable-http (/mcp) with legacy sse (/sse)"

    /** Hard cap on remembered sessions, so a client that keeps re-initializing cannot grow it. */
    const val MAX_SESSIONS = 64
}
