package com.f0x1d.logfox.mcp.api

/**
 * Protocol facts shared by the HTTP server and the tools that report them.
 *
 * Keeping a single source avoids the classic drift where `/help` and `server_info` claim a
 * version the transport does not actually speak.
 */
object McpProtocol {

    /**
     * Newest revision this server implements (Streamable HTTP transport).
     *
     * 2026-07-28 is the stateless revision: no protocol session, no `initialize` handshake, per
     * request `params._meta` version/capabilities and `server/discover` to advertise them.
     */
    const val VERSION = "2026-07-28"

    /**
     * Revisions answered during `initialize`, newest first. A client asking for one of these
     * gets it back; anything else receives [VERSION].
     */
    val SUPPORTED_VERSIONS = listOf("2026-07-28", "2025-06-18", "2025-03-26", "2024-11-05")

    /** Last revision that still opens a protocol session through `initialize`. */
    const val SESSION_VERSION = "2025-06-18"

    /** Streamable HTTP session header (returned by `initialize`, echoed by the client). */
    const val HEADER_SESSION_ID = "Mcp-Session-Id"

    /** Stateless request headers introduced by 2026-07-28 (lower-case as stored by the parser). */
    const val HEADER_PROTOCOL_VERSION = "mcp-protocol-version"
    const val HEADER_METHOD = "mcp-method"
    const val HEADER_NAME = "mcp-name"

    /** `params._meta` / result `_meta` keys of the stateless revision. */
    const val META_PROTOCOL_VERSION = "io.modelcontextprotocol/protocolVersion"
    const val META_CLIENT_INFO = "io.modelcontextprotocol/clientInfo"
    const val META_CLIENT_CAPABILITIES = "io.modelcontextprotocol/clientCapabilities"
    const val META_SERVER_INFO = "io.modelcontextprotocol/serverInfo"

    /** The one RPC a 2026-07-28 client can call before knowing anything about the server. */
    const val METHOD_SERVER_DISCOVER = "server/discover"

    const val TRANSPORT_DESCRIPTION = "streamable-http (/mcp) with legacy sse (/sse)"

    /** Hard cap on remembered sessions, so a client that keeps re-initializing cannot grow it. */
    const val MAX_SESSIONS = 64
}
