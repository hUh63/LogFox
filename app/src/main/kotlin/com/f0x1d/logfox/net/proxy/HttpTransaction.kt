package com.f0x1d.logfox.net.proxy

import com.f0x1d.logfox.net.dns.DnsCategory
import java.util.Locale

/**
 * One captured exchange of the local HTTP proxy.
 *
 * A transaction is either a plain HTTP request/response pair ([Kind.HTTP]) or an HTTPS tunnel
 * opened with `CONNECT` ([Kind.HTTPS_TUNNEL] / [Kind.CONNECT_FAILED]). TLS content is never
 * decrypted, so a tunnel only carries the host, the port and the byte counters.
 *
 * Byte counts are payload counters, not the size of the whole exchange: for [Kind.HTTP] they
 * count the body bytes forwarded in each direction (chunked framing excluded), for a tunnel
 * they count the raw bytes pumped through the two directions.
 *
 * What a URL looks like in the list: `url` for the absolute form, `authority` for the
 * host[:port] part, `path` as it was requested (path plus query).
 */
data class HttpTransaction(
    val id: Long = 0L,
    val timestamp: Long = 0L,
    val kind: Kind = Kind.HTTP,
    val method: String? = null,
    val scheme: String = "http",
    val host: String = "",
    val port: Int = 80,
    val path: String? = null,
    val statusCode: Int? = null,
    val contentType: String? = null,
    val contentEncoding: String? = null,
    val reqHeaders: List<Pair<String, String>> = emptyList(),
    val respHeaders: List<Pair<String, String>> = emptyList(),
    val reqBytes: Long = 0L,
    val respBytes: Long = 0L,
    val durationMs: Long = 0L,
    val bodyPreview: String? = null,
    val bodyTruncated: Boolean = false,
    val error: String? = null,

    /**
     * What the local suffix database ([com.f0x1d.logfox.net.dns.DomainVendorDb]) makes of [host].
     *
     * Filled in once by [HttpTransactionStore.add] and immutable afterwards, so a row of the list
     * carries its own verdict and rendering 1000 of them never re-matches a host. [DnsCategory.NORMAL]
     * is both "not classified yet" and "nothing known about this host".
     */
    val category: DnsCategory = DnsCategory.NORMAL,

    /** The vendor behind [category], e.g. `Google Ads`; null when unknown. */
    val vendor: String? = null,
) {

    enum class Kind { HTTP, HTTPS_TUNNEL, CONNECT_FAILED }

    /**
     * The content type without its parameters, lower case (`text/html`).
     *
     * Computed once per instance: a list of 1000 rows re-evaluates this on every bind
     * otherwise.
     */
    private val baseContentType: String? = contentType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)

    val isImage: Boolean get() = baseContentType?.startsWith("image/") == true

    val isVideo: Boolean get() = baseContentType?.startsWith("video/") == true

    val isAudio: Boolean get() = baseContentType?.startsWith("audio/") == true

    val isJson: Boolean get() = isJsonContentType(baseContentType)

    val isHtml: Boolean get() = isHtmlContentType(baseContentType)

    /** True for anything a body preview is worth keeping for. */
    val isText: Boolean get() = isTextualContentType(contentType)

    /** `host` for the default port, `host:port` otherwise. */
    val authority: String
        get() = if (port <= 0 || (scheme == "http" && port == 80) || (scheme == "https" && port == 443)) {
            host
        } else {
            "$host:$port"
        }

    /** Absolute URL as far as it is known (a tunnel has no path). */
    val url: String
        get() = "$scheme://$authority${path.orEmpty()}"

    /** True when this exchange carried no response at all (the request itself failed). */
    val failed: Boolean get() = error != null

    /** Request headers with credential looking values replaced by [MASK]. */
    val maskedReqHeaders: List<Pair<String, String>> get() = maskHeaders(reqHeaders)

    /** Response headers with credential looking values replaced by [MASK]. */
    val maskedRespHeaders: List<Pair<String, String>> get() = maskHeaders(respHeaders)

    companion object {
        /** Placeholder written instead of a sensitive header value. */
        const val MASK = "***"

        /**
         * Header names whose value must never be shown: they carry session credentials and the
         * whole point of the list is that it can be copied and shared without leaking them.
         */
        private val SENSITIVE_HEADERS = setOf(
            "authorization",
            "proxy-authorization",
            "cookie",
            "set-cookie",
            "www-authenticate",
            "proxy-authenticate",
            "authentication-info",
            "proxy-authentication-info",
            "x-api-key",
            "x-auth-token",
            "x-csrf-token",
        )

        fun isSensitiveHeader(name: String): Boolean =
            // Locale.ROOT: under a Turkish locale `Authorization`.lowercase() has a dotless i
            // and the header was not masked any more
            name.trim().lowercase(Locale.ROOT) in SENSITIVE_HEADERS

        fun maskHeaders(headers: List<Pair<String, String>>): List<Pair<String, String>> =
            headers.map { (name, value) -> name to if (isSensitiveHeader(name)) MASK else value }

        fun isJsonContentType(baseType: String?): Boolean = when {
            baseType == null -> false
            baseType == "application/json" || baseType == "text/json" -> true
            else -> baseType.endsWith("+json")
        }

        fun isHtmlContentType(baseType: String?): Boolean =
            baseType == "text/html" || baseType == "application/xhtml+xml"

        /**
         * Whether the content of a response with this content type can be shown as text.
         *
         * Images, video, audio and every other binary type answer false, which is what keeps
         * `bodyPreview` empty for them instead of storing a garbled copy of the bytes.
         */
        fun isTextualContentType(contentType: String?): Boolean {
            val baseType = contentType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT) ?: return false

            return when {
                baseType.startsWith("text/") -> true
                isJsonContentType(baseType) -> true
                isHtmlContentType(baseType) -> true
                baseType.startsWith("application/javascript") -> true
                baseType == "application/ecmascript" -> true
                baseType == "application/xml" -> true
                baseType == "application/x-www-form-urlencoded" -> true
                baseType == "application/graphql" -> true
                else -> baseType.endsWith("+xml")
            }
        }
    }
}
