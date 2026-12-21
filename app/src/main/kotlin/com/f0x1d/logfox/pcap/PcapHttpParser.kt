package com.f0x1d.logfox.pcap

import java.util.Locale

/**
 * HTTP/1.x on top of a reassembled TCP stream.
 *
 * Only the head of a message is read - the start line and the headers - because that is what the
 * reassembler keeps per direction (a few KB) and what makes a transaction recognisable. A stream
 * that starts with a TLS handshake is simply not HTTP: nothing here guesses, a message has to
 * begin with a method or with `HTTP/`.
 */
internal object PcapHttpParser {

    class HttpMessage(
        val method: String?,
        val target: String?,
        val statusCode: Int?,
        /** Header names are lowercased, the first occurrence of a name wins. */
        val headers: Map<String, String>,
        /** False when the preview ended before the empty line that closes the header block. */
        val complete: Boolean,
    )

    private val METHODS = setOf(
        "GET",
        "POST",
        "PUT",
        "DELETE",
        "HEAD",
        "OPTIONS",
        "PATCH",
        "CONNECT",
        "TRACE",
    )

    private const val MAX_HEADERS = 32

    private const val MAX_HEADER_LENGTH = 256

    fun parse(preview: ByteArray): HttpMessage? {
        if (preview.isEmpty()) return null

        // Header bytes are ASCII; latin-1 keeps every byte round-trippable instead of writing
        // replacement characters into a header value
        val text = String(preview, Charsets.ISO_8859_1)

        val firstLineEnd = indexOfLineEnd(text, 0)
        if (firstLineEnd <= 0) return null

        val firstLine = text.substring(0, firstLineEnd)
        val headersStart = firstLineEnd + terminatorLength(text, firstLineEnd)

        if (firstLine.startsWith("HTTP/")) {
            val pieces = firstLine.split(' ', limit = 3)

            if (pieces.size < 2) return null

            val statusCode = pieces[1].trim().toIntOrNull() ?: return null
            if (statusCode !in 100..599) return null

            val (headers, complete) = parseHeaders(text, headersStart)

            return HttpMessage(
                method = null,
                target = null,
                statusCode = statusCode,
                headers = headers,
                complete = complete,
            )
        }

        val pieces = firstLine.split(' ', limit = 3)

        if (pieces.size < 3) return null
        if (pieces[0] !in METHODS) return null
        if (!pieces[2].trim().startsWith("HTTP/")) return null

        val (headers, complete) = parseHeaders(text, headersStart)

        return HttpMessage(
            method = pieces[0],
            target = pieces[1],
            statusCode = null,
            headers = headers,
            complete = complete,
        )
    }

    /** @return the headers and whether the empty line that ends the block was reached. */
    private fun parseHeaders(text: String, start: Int): Pair<Map<String, String>, Boolean> {
        val headers = LinkedHashMap<String, String>()

        var index = start

        while (index < text.length) {
            val lineEnd = indexOfLineEnd(text, index)

            // The preview stops inside the header block: what was read is still worth showing
            if (lineEnd < 0) return headers to false

            if (lineEnd == index) return headers to true

            if (headers.size < MAX_HEADERS) {
                val line = text.substring(index, lineEnd)
                val colon = line.indexOf(':')

                if (colon > 0) {
                    val name = line.substring(0, colon).trim().lowercase(Locale.ROOT)

                    if (name.isNotEmpty() && !headers.containsKey(name)) {
                        var value = line.substring(colon + 1).trim()

                        if (value.length > MAX_HEADER_LENGTH) {
                            value = value.substring(0, MAX_HEADER_LENGTH) + "…"
                        }

                        headers[name] = value
                    }
                }
            }

            index = lineEnd + terminatorLength(text, lineEnd)
        }

        return headers to false
    }

    private fun indexOfLineEnd(text: String, from: Int): Int {
        var index = from

        while (index < text.length) {
            val char = text[index]

            if (char == '\n') return index
            if (char == '\r' && index + 1 < text.length && text[index + 1] == '\n') return index

            index++
        }

        return -1
    }

    private fun terminatorLength(text: String, at: Int): Int =
        if (text[at] == '\r') 2 else 1
}
