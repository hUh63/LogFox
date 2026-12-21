package com.f0x1d.logfox.mcp.impl.tools

import com.f0x1d.logfox.mcp.api.McpTool
import com.f0x1d.logfox.mcp.api.ToolResult
import com.f0x1d.logfox.mcp.impl.booleanOrNull
import com.f0x1d.logfox.mcp.impl.intOrNull
import com.f0x1d.logfox.mcp.impl.stringOrNull
import com.f0x1d.logfox.net.proxy.HttpTransaction
import com.f0x1d.logfox.net.proxy.HttpTransactionStore
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.CancellationException
import timber.log.Timber

/**
 * `http_transactions`: what the local HTTP proxy capture recorded.
 *
 * The list is only useful together with the filter: a capture session can hold hundreds of
 * rows, of which the caller usually wants the ones for one host, one method or one status.
 * Request/response headers are returned already masked (Authorization, Cookie, ...), so the
 * answer can be quoted without leaking a session.
 *
 * The tool never starts or stops the capture - that is a user decision in
 * [com.f0x1d.logfox.net.proxy.HttpCaptureActivity], which owns the system proxy setting.
 */
class HttpTransactionsTool(
    private val store: HttpTransactionStore,
) : McpTool {

    override val name: String = "http_transactions"

    override val description: String =
        "Transactions captured by LogFox's local HTTP proxy (the user starts the capture in the " +
            "app; no HTTPS content is decrypted, only CONNECT tunnels with host and byte counts). " +
            "Newest first. Filters: host (substring), method (GET/POST/...), status (code), " +
            "since_ms (epoch millis), limit (default 50, max 500). with_body=true adds the " +
            "captured text preview of each response (bounded, may be truncated). Credentials in " +
            "headers (Authorization, Cookie, ...) are masked."

    override val inputSchema: JsonObject = JsonObject().apply {
        addProperty("type", "object")
        add(
            "properties",
            JsonObject().apply {
                add(
                    "limit",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty("description", "How many transactions to return (default 50, max 500)")
                    },
                )
                add(
                    "host",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty("description", "Only transactions whose host contains this text")
                    },
                )
                add(
                    "method",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty("description", "Only this method (GET, POST, CONNECT, ...)")
                    },
                )
                add(
                    "status",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty("description", "Only this response status code (e.g. 404)")
                    },
                )
                add(
                    "with_body",
                    JsonObject().apply {
                        addProperty("type", "boolean")
                        addProperty("description", "Include the response body preview (default false)")
                    },
                )
                add(
                    "since_ms",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty("description", "Only transactions captured at or after this epoch millis")
                    },
                )
            },
        )
    }

    override val outputSchema: JsonObject = objectSchema(
        "total" to prop("integer"),
        "returned" to prop("integer"),
        "store_size" to prop("integer"),
        "transactions" to arraySchema(),
    )

    override suspend fun call(params: JsonObject): ToolResult = try {
        val limit = (params.intOrNull("limit") ?: DEFAULT_LIMIT).coerceIn(1, MAX_LIMIT)
        val hostFilter = params.stringOrNull("host")?.trim()?.takeIf { it.isNotEmpty() }
        val methodFilter = params.stringOrNull("method")?.trim()?.takeIf { it.isNotEmpty() }
        val statusFilter = params.intOrNull("status")
        val withBody = params.booleanOrNull("with_body", false)
        val sinceMs = runCatching {
            params.get("since_ms")?.takeIf { element -> element.isJsonPrimitive }?.asLong
        }.getOrNull()

        val snapshot = store.snapshot()

        val matched = snapshot.filter { transaction ->
            (hostFilter == null || transaction.host.contains(hostFilter, ignoreCase = true)) &&
                (methodFilter == null || transaction.method.equals(methodFilter, ignoreCase = true)) &&
                (statusFilter == null || transaction.statusCode == statusFilter) &&
                (sinceMs == null || transaction.timestamp >= sinceMs)
        }

        // Newest first, like the app list
        val returned = matched.takeLast(limit).asReversed()

        val transactions = JsonArray().apply {
            returned.forEach { transaction ->
                add(transaction.toJson(withBody = withBody))
            }
        }

        val json = JsonObject().apply {
            addProperty("total", matched.size)
            addProperty("returned", returned.size)
            addProperty("store_size", snapshot.size)
            add("transactions", transactions)
        }

        ToolResult.text(summarize(matched.size, returned), json)
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (e: Exception) {
        Timber.e(e, "MCP http_transactions failed")

        ToolResult.Error("Failed to read the captured transactions: ${e.message}")
    }

    private fun summarize(total: Int, returned: List<HttpTransaction>): String = buildString {
        append(returned.size).append(" of ").append(total).append(" captured transactions")

        if (returned.isEmpty()) {
            append(" (the HTTP proxy capture may not be running)")

            return@buildString
        }

        append(", newest first:")

        returned.take(MAX_SUMMARY_LINES).forEach { transaction ->
            append("\n").append(transaction.method ?: "-").append(" ").append(transaction.url).append(" -> ")

            when {
                transaction.statusCode != null -> append(transaction.statusCode)

                transaction.error != null -> append("failed")

                else -> append("-")
            }

            append(" ").append(transaction.respBytes).append(" B ")
            append(transaction.durationMs).append(" ms")

            transaction.error?.let { error -> append(" (").append(error).append(")") }
        }

        if (returned.size > MAX_SUMMARY_LINES) {
            append("\n(+").append(returned.size - MAX_SUMMARY_LINES).append(" more in the structured payload)")
        }
    }

    private fun HttpTransaction.toJson(withBody: Boolean): JsonObject = JsonObject().apply {
        addProperty("id", id)
        addProperty("timestamp", timestamp)
        addProperty("kind", kind.name)
        addProperty("method", method)
        addProperty("scheme", scheme)
        addProperty("host", host)
        addProperty("port", port)
        addProperty("path", path)
        addProperty("url", url)
        addProperty("status", statusCode)
        addProperty("content_type", contentType)
        addProperty("content_encoding", contentEncoding)
        addProperty("req_bytes", reqBytes)
        addProperty("resp_bytes", respBytes)
        addProperty("duration_ms", durationMs)
        addProperty("error", error)
        add("request_headers", maskedHeaders(maskedReqHeaders))
        add("response_headers", maskedHeaders(maskedRespHeaders))
        addProperty("body_truncated", bodyTruncated)

        if (withBody) addProperty("body_preview", bodyPreview)
    }

    private fun maskedHeaders(headers: List<Pair<String, String>>): JsonArray = JsonArray().apply {
        headers.forEach { (name, value) -> add("$name: $value") }
    }

    private companion object {
        const val DEFAULT_LIMIT = 50
        const val MAX_LIMIT = 500

        /** The text block stays readable: the full list is in the structured payload. */
        const val MAX_SUMMARY_LINES = 50
    }
}
