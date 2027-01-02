package com.f0x1d.logfox.mcp.impl

/**
 * Pure rules for session-scoped MCP features on Streamable HTTP and for the `GET /mcp`
 * server-to-client SSE stream.
 *
 * Kept free of Android/socket types so the HTTP status codes and JSON-RPC error codes are
 * unit-testable directly (and exercised end-to-end over real loopback sockets in the
 * integration test).
 */

/** JSON-RPC error code for sessionless requests that need a session to deliver pushes. */
internal const val SESSION_REQUIRED_ERROR_CODE = -32602

internal const val LOGGING_SESSION_REQUIRED_MESSAGE: String =
    "Invalid params: logging/setLevel requires a session: send the Mcp-Session-Id header " +
        "returned by initialize on /mcp (or use the legacy /sse transport)"

internal const val SUBSCRIBE_SESSION_REQUIRED_MESSAGE: String =
    "Invalid params: resources/subscribe requires a session: send the Mcp-Session-Id header " +
        "returned by initialize on /mcp (or use the legacy /sse transport)"

internal const val UNSUBSCRIBE_SESSION_REQUIRED_MESSAGE: String =
    "Invalid params: resources/unsubscribe requires a session: send the Mcp-Session-Id header " +
        "returned by initialize on /mcp (or use the legacy /sse transport)"

/** HTTP status line + error message when a `GET /mcp` request cannot open an SSE stream. */
internal data class StreamableGetRejection(val status: String, val message: String)

internal fun isEventStreamAcceptHeader(accept: String?): Boolean {
    if (accept == null) return true
    return accept.contains("text/event-stream", ignoreCase = true) ||
        accept.contains("*/*")
}

/**
 * Verdict for opening `GET /mcp` before the caller atomically claims the session's single
 * stream slot (the single-slot claim itself is a compare-and-set, so a race between two
 * simultaneous GETs still ends in exactly one 409 Conflict).
 *
 * - missing `Mcp-Session-Id` header: 400
 * - unknown / expired session: 404
 * - `Accept` header that excludes `text/event-stream`: 406
 * - a stream already attached to this session: 409 (two readers on one queue would split
 *   notifications between them, losing messages on both sides)
 */
internal fun streamableGetRejection(
    sessionId: String?,
    sessionKnown: Boolean,
    accept: String?,
    streamAlreadyOpen: Boolean,
): StreamableGetRejection? = when {
    sessionId.isNullOrBlank() -> StreamableGetRejection(
        "400 Bad Request",
        "Missing Mcp-Session-Id header",
    )

    !sessionKnown -> StreamableGetRejection("404 Not Found", "Unknown session")

    !isEventStreamAcceptHeader(accept) -> StreamableGetRejection(
        "406 Not Acceptable",
        "Not Acceptable: send Accept: text/event-stream",
    )

    streamAlreadyOpen -> StreamableGetRejection(
        "409 Conflict",
        "An SSE stream is already open for this session",
    )

    else -> null
}
