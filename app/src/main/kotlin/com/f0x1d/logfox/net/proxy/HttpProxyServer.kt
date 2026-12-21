package com.f0x1d.logfox.net.proxy

import timber.log.Timber
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URL
import java.nio.charset.Charset
import java.util.Collections
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * A small HTTP proxy that records what passes through it.
 *
 * Bound to `127.0.0.1` on an ephemeral port (never exposed to the network), started and stopped
 * by [ProxyCaptureService]. Plain HTTP requests are forwarded and recorded with their headers,
 * status, sizes and a bounded text preview of the response body. `CONNECT` is tunnelled: the
 * bytes are pumped through untouched (no TLS interception), only host, port and the two byte
 * counters are recorded.
 *
 * Everything is streamed. A response body is never buffered in memory: it is copied in
 * [COPY_BUFFER] sized chunks straight to the client while the first [MAX_PREVIEW_BYTES] of a
 * textual body are also collected for the preview.
 *
 * Framing: the proxy always answers the client with `Connection: close` and asks the upstream
 * with the same, so a body is either delimited by `Content-Length`, by chunked encoding, or by
 * the connection closing - no keep-alive state machine has to be tracked on either side.
 */
class HttpProxyServer(
    private val store: HttpTransactionStore,
) {

    companion object {
        /** The proxy only ever listens on loopback. */
        const val LOOPBACK = "127.0.0.1"

        /** How long a client may take to send the request head. */
        private const val CLIENT_READ_TIMEOUT_MS = 10_000

        private const val UPSTREAM_CONNECT_TIMEOUT_MS = 10_000

        /** Idle time allowed while reading the upstream response. */
        private const val UPSTREAM_READ_TIMEOUT_MS = 30_000

        /** Request/response head cap - a malicious client must not be able to make us buffer. */
        private const val MAX_HEAD_BYTES = 32 * 1024

        private const val MAX_HEADER_LINES = 256

        /** A single header line longer than this is dropped instead of being buffered. */
        private const val MAX_LINE_BYTES = 8 * 1024

        /**
         * Chunked trailers forwarded before the body is rejected: a trailer section is a header
         * block an attacker controls, so it needs the same bounds as the head itself.
         */
        private const val MAX_TRAILER_LINES = 32

        /** Total size of the trailer section of one chunked body. */
        private const val MAX_TRAILER_BYTES = 8 * 1024

        /** Bytes of a textual body kept as the preview. */
        private const val MAX_PREVIEW_BYTES = 64 * 1024

        private const val COPY_BUFFER = 8 * 1024

        private const val MAX_CONNECTIONS = 16

        private const val BACKLOG = 50

        private const val DEFAULT_HTTP_PORT = 80
        private const val DEFAULT_HTTPS_PORT = 443
    }

    private val running = AtomicBoolean(false)

    private val connections: MutableSet<Socket> =
        Collections.newSetFromMap(ConcurrentHashMap<Socket, Boolean>())

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var workers: ExecutorService? = null

    @Volatile
    private var pipes: ExecutorService? = null

    @Volatile
    private var acceptThread: Thread? = null

    /** The port the proxy listens on, `-1` when it is not running. */
    @Volatile
    var port: Int = -1
        private set

    val isRunning: Boolean get() = running.get()

    /**
     * Binds the loopback socket and starts accepting connections.
     *
     * @return the chosen port
     * @throws IOException when the socket could not be bound
     */
    @Throws(IOException::class)
    fun start(): Int {
        if (running.get()) return port

        val socket = ServerSocket()

        try {
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(InetAddress.getByName(LOOPBACK), 0), BACKLOG)
        } catch (e: IOException) {
            closeQuietly(socket)

            throw e
        }

        serverSocket = socket
        port = socket.localPort

        workers = newPool("http-proxy-worker", MAX_CONNECTIONS)
        pipes = newPool("http-proxy-pipe", MAX_CONNECTIONS * 2)

        running.set(true)

        acceptThread = Thread({ acceptLoop(socket) }, "http-proxy-accept").apply {
            isDaemon = true
            start()
        }

        Timber.i("HTTP proxy listening on %s:%d", LOOPBACK, port)

        return port
    }

    /** Closes the listener, every open connection and the pools. Safe to call twice. */
    fun stop() {
        running.set(false)

        runCatching { serverSocket?.close() }
        serverSocket = null

        connections.forEach { closeQuietly(it) }
        connections.clear()

        runCatching { workers?.shutdownNow() }
        runCatching { pipes?.shutdownNow() }
        workers = null
        pipes = null

        acceptThread?.interrupt()
        acceptThread = null

        port = -1
    }

    // ---------------------------------------------------------------- accept / dispatch

    private fun acceptLoop(socket: ServerSocket) {
        while (running.get() && !socket.isClosed) {
            val client = try {
                socket.accept()
            } catch (e: IOException) {
                if (running.get()) Timber.w(e, "HTTP proxy accept failed")

                break
            }

            val executor = workers

            if (executor == null) {
                closeQuietly(client)

                break
            }

            try {
                executor.execute { handleConnection(client) }
            } catch (e: RejectedExecutionException) {
                // The pool is shutting down or saturated: refuse instead of queueing forever
                closeQuietly(client)
            }
        }
    }

    private fun handleConnection(client: Socket) {
        connections.add(client)

        try {
            client.soTimeout = CLIENT_READ_TIMEOUT_MS
            client.tcpNoDelay = true

            val clientInput = BufferedInputStream(client.getInputStream(), COPY_BUFFER)
            val clientOutput = BufferedOutputStream(client.getOutputStream(), COPY_BUFFER)

            when (val head = readHead(clientInput)) {
                is HeadRead.Closed -> return

                is HeadRead.TooLarge -> {
                    writeSimpleResponse(clientOutput, 431, "Request Header Fields Too Large")

                    return
                }

                is HeadRead.Ok -> handleHead(client, clientInput, clientOutput, head.text)
            }
        } catch (e: IOException) {
            Timber.d(e, "HTTP proxy connection failed")
        } catch (e: Exception) {
            Timber.w(e, "HTTP proxy connection crashed")
        } finally {
            connections.remove(client)
            closeQuietly(client)
        }
    }

    private fun handleHead(
        client: Socket,
        clientInput: InputStream,
        clientOutput: OutputStream,
        head: String,
    ) {
        val requestLine = parseRequestLine(head)

        if (requestLine == null) {
            writeSimpleResponse(clientOutput, 400, "Bad Request")

            return
        }

        val (method, target, version) = requestLine
        val headers = parseHeaders(head)

        if (headers == null) {
            // A header line carrying a control character. Forwarding it verbatim is how a
            // second request gets smuggled into this one upstream
            writeSimpleResponse(clientOutput, 400, "Bad Request")

            return
        }

        if (method.equals("CONNECT", ignoreCase = true)) {
            handleConnect(client, clientInput, clientOutput, target, headers)
        } else {
            handleHttp(clientInput, clientOutput, method, target, version, headers)
        }
    }

    // ---------------------------------------------------------------- CONNECT (https tunnel)

    private fun handleConnect(
        client: Socket,
        clientInput: InputStream,
        clientOutput: OutputStream,
        target: String,
        headers: List<Pair<String, String>>,
    ) {
        val startedAt = System.currentTimeMillis()
        val authority = parseAuthority(target, DEFAULT_HTTPS_PORT)

        if (authority == null) {
            writeSimpleResponse(clientOutput, 400, "Bad Request")

            return
        }

        val host = authority.first
        val upstreamPort = authority.second

        if (isSelfTarget(host, upstreamPort)) {
            // Loopback + our own port is this proxy: tunnelling to ourselves would spawn a
            // connection per connection until the pool is exhausted
            writeSimpleResponse(clientOutput, 403, "Forbidden")

            return
        }

        val upstream = Socket()

        try {
            upstream.connect(InetSocketAddress(host, upstreamPort), UPSTREAM_CONNECT_TIMEOUT_MS)
        } catch (e: Exception) {
            closeQuietly(upstream)

            store.add(
                HttpTransaction(
                    timestamp = startedAt,
                    kind = HttpTransaction.Kind.CONNECT_FAILED,
                    method = "CONNECT",
                    scheme = "https",
                    host = host,
                    port = upstreamPort,
                    reqHeaders = headers,
                    durationMs = System.currentTimeMillis() - startedAt,
                    error = describeError(e),
                ),
            )

            writeSimpleResponse(clientOutput, 502, "Bad Gateway")

            return
        }

        val bytesUp = AtomicLong(0L)
        val bytesDown = AtomicLong(0L)
        val finished = AtomicBoolean(false)

        // Closing both sides is what unblocks the direction that is still reading
        val finish = {
            if (finished.compareAndSet(false, true)) {
                connections.remove(upstream)
                closeQuietly(upstream)
                closeQuietly(client)
            }
        }

        connections.add(upstream)

        var pipeTask: java.util.concurrent.Future<*>? = null

        try {
            clientOutput.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
            clientOutput.flush()

            upstream.tcpNoDelay = true
            upstream.soTimeout = UPSTREAM_READ_TIMEOUT_MS

            val upstreamInput = BufferedInputStream(upstream.getInputStream(), COPY_BUFFER)
            val upstreamOutput = BufferedOutputStream(upstream.getOutputStream(), COPY_BUFFER)

            val executor = pipes

            if (executor != null) {
                // Client -> upstream on a pool thread, upstream -> client on this one. Both
                // loops only end on EOF or on an exception, and either end closes both sockets.
                pipeTask = runCatching {
                    executor.submit {
                        try {
                            pump(clientInput, upstreamOutput, bytesUp)
                        } catch (e: IOException) {
                            Timber.v(e, "HTTP proxy tunnel (upload) ended")
                        } finally {
                            finish()
                        }
                    }
                }.getOrNull()
            }

            try {
                pump(upstreamInput, clientOutput, bytesDown)
            } catch (e: IOException) {
                Timber.v(e, "HTTP proxy tunnel (download) ended")
            } finally {
                finish()
            }

            // Give the other direction a moment to notice the closed sockets so its counter is
            // included in the recorded size
            runCatching { pipeTask?.get(500, TimeUnit.MILLISECONDS) }
        } catch (e: IOException) {
            Timber.d(e, "HTTP proxy tunnel failed")

            finish()
        }

        store.add(
            HttpTransaction(
                timestamp = startedAt,
                kind = HttpTransaction.Kind.HTTPS_TUNNEL,
                method = "CONNECT",
                scheme = "https",
                host = host,
                port = upstreamPort,
                statusCode = 200,
                reqHeaders = headers,
                reqBytes = bytesUp.get(),
                respBytes = bytesDown.get(),
                durationMs = System.currentTimeMillis() - startedAt,
            ),
        )
    }

    // ---------------------------------------------------------------- plain HTTP forwarding

    private fun handleHttp(
        clientInput: InputStream,
        clientOutput: OutputStream,
        method: String,
        target: String,
        version: String,
        headers: List<Pair<String, String>>,
    ) {
        val startedAt = System.currentTimeMillis()
        val parsed = parseTarget(target, headers)

        if (parsed == null) {
            writeSimpleResponse(clientOutput, 400, "Bad Request")

            return
        }

        // Framing is decided once, before a single byte is forwarded: the body has to be
        // consumed exactly the way the upstream will read it, otherwise the leftovers become a
        // second, attacker chosen request (CL.TE / TE.CL smuggling)
        val reqFraming = requestFraming(headers)

        if (reqFraming is Framing.Invalid) {
            writeSimpleResponse(clientOutput, 400, "Bad Request")

            return
        }

        if (reqFraming is Framing.None && mayCarryBody(method)) {
            // "No Content-Length and no chunked" does not mean "no body": the client usually
            // still sent one, and forwarding it as empty silently dropped it upstream
            writeSimpleResponse(clientOutput, 411, "Length Required")

            return
        }

        if (isSelfTarget(parsed.host, parsed.port)) {
            writeSimpleResponse(clientOutput, 403, "Forbidden")

            return
        }

        val upstream = Socket()

        var error: String? = null

        // What the client is answered when the exchange failed before a response started
        var errorStatus = 502
        var statusCode: Int? = null
        var respHeaders: List<Pair<String, String>> = emptyList()
        var contentType: String? = null
        var contentEncoding: String? = null
        var reqBytes = 0L
        var respBytes = 0L
        var bodyPreview: String? = null
        var bodyTruncated = false
        var responseStarted = false

        try {
            upstream.connect(InetSocketAddress(parsed.host, parsed.port), UPSTREAM_CONNECT_TIMEOUT_MS)
            upstream.tcpNoDelay = true
            upstream.soTimeout = UPSTREAM_READ_TIMEOUT_MS

            connections.add(upstream)

            val upstreamOutput = BufferedOutputStream(upstream.getOutputStream(), COPY_BUFFER)

            upstreamOutput.write(
                forwardHead(method, parsed, version, headers, reqFraming).toByteArray(Charsets.ISO_8859_1),
            )
            upstreamOutput.flush()

            reqBytes = forwardBody(
                input = clientInput,
                output = upstreamOutput,
                framing = reqFraming,
                preview = null,
                errorStatus = 400,
            )

            upstreamOutput.flush()

            val upstreamInput = BufferedInputStream(upstream.getInputStream(), COPY_BUFFER)

            when (val responseHead = readHead(upstreamInput)) {
                is HeadRead.Closed -> error = "the upstream closed the connection without a response"

                is HeadRead.TooLarge -> error = "the upstream response head is larger than $MAX_HEAD_BYTES bytes"

                is HeadRead.Ok -> {
                    val code = parseStatusCode(responseHead.text)
                    val parsedResponseHeaders = parseHeaders(responseHead.text)

                    if (code == null) {
                        error = "malformed status line from the upstream"
                    } else if (parsedResponseHeaders == null) {
                        error = "malformed headers from the upstream"
                    } else {
                        statusCode = code
                        respHeaders = parsedResponseHeaders
                        contentType = headerValue(respHeaders, "Content-Type")
                        contentEncoding = headerValue(respHeaders, "Content-Encoding")

                        val charset = charsetOf(contentType)
                        val previewAllowed = HttpTransaction.isTextualContentType(contentType) &&
                            (contentEncoding == null || contentEncoding.equals("identity", ignoreCase = true))

                        val preview = if (previewAllowed) PreviewBuffer(MAX_PREVIEW_BYTES) else null

                        // Same rule as the request: contradictory framing from the upstream is
                        // refused instead of rewriting the response (a chunked answer that also
                        // carries Content-Length is a desync between us and the client)
                        val resFraming = responseFraming(respHeaders, code, method)

                        if (resFraming is Framing.Invalid) {
                            error = resFraming.reason
                        } else {
                            clientOutput.write(
                                clientResponseHead(code, responseHead.text, resFraming)
                                    .toByteArray(Charsets.ISO_8859_1),
                            )
                            clientOutput.flush()
                            responseStarted = true

                            respBytes = forwardBody(
                                input = upstreamInput,
                                output = clientOutput,
                                framing = resFraming,
                                preview = preview,
                                errorStatus = 502,
                            )

                            clientOutput.flush()

                            if (preview != null) {
                                bodyPreview = preview.text(charset)
                                bodyTruncated = preview.truncated
                            }
                        }
                    }
                }
            }
        } catch (e: FramingException) {
            error = e.message?.takeIf { it.isNotBlank() } ?: "invalid message framing"
            errorStatus = e.status
        } catch (e: SocketTimeoutException) {
            error = "timed out: ${describeError(e)}"
        } catch (e: Exception) {
            error = describeError(e)
        } finally {
            connections.remove(upstream)
            closeQuietly(upstream)
        }

        if (error != null && !responseStarted) {
            runCatching { writeSimpleResponse(clientOutput, errorStatus, reasonOf(errorStatus)) }
        }

        store.add(
            HttpTransaction(
                timestamp = startedAt,
                kind = HttpTransaction.Kind.HTTP,
                method = method.uppercase(Locale.ROOT),
                scheme = parsed.scheme,
                host = parsed.host,
                port = parsed.port,
                path = parsed.pathAndQuery,
                statusCode = statusCode,
                contentType = contentType,
                contentEncoding = contentEncoding,
                reqHeaders = headers,
                respHeaders = respHeaders,
                reqBytes = reqBytes,
                respBytes = respBytes,
                durationMs = System.currentTimeMillis() - startedAt,
                bodyPreview = bodyPreview,
                bodyTruncated = bodyTruncated,
                error = error,
            ),
        )
    }

    /**
     * The request head sent to the upstream: the same headers the client sent, minus the ones
     * that only describe the client's connection to us, with the request line rewritten to
     * origin form (`GET /path?query HTTP/1.1`) and `Connection: close` appended.
     *
     * The framing headers are written from [framing] instead of being copied: a client that
     * repeats `Content-Length` or mixes it with `Transfer-Encoding` must not get a head with two
     * of them forwarded (that is exactly the desync a smuggling attempt looks for).
     */
    private fun forwardHead(
        method: String,
        target: Target,
        version: String,
        headers: List<Pair<String, String>>,
        framing: Framing,
    ): String = buildString {
        append(method).append(' ').append(target.pathAndQuery).append(' ').append(version).append("\r\n")

        var hasHost = false

        headers.forEach { (name, value) ->
            when {
                name.equals("Proxy-Connection", ignoreCase = true) -> Unit
                name.equals("Proxy-Authorization", ignoreCase = true) -> Unit
                name.equals("Connection", ignoreCase = true) -> Unit
                name.equals("Keep-Alive", ignoreCase = true) -> Unit

                // rewritten from the validated framing, never copied
                name.equals("Content-Length", ignoreCase = true) -> Unit
                name.equals("Transfer-Encoding", ignoreCase = true) -> Unit

                else -> {
                    if (name.equals("Host", ignoreCase = true)) hasHost = true

                    append(name).append(": ").append(value).append("\r\n")
                }
            }
        }

        if (!hasHost) append("Host: ").append(target.host).append("\r\n")

        appendFramingHeader(framing)

        append("Connection: close\r\n")
        append("\r\n")
    }

    /** The one canonical framing header of a message, if it carries one at all. */
    private fun StringBuilder.appendFramingHeader(framing: Framing) {
        when (framing) {
            is Framing.Length -> append("Content-Length: ").append(framing.bytes).append("\r\n")
            is Framing.Chunked -> append("Transfer-Encoding: chunked\r\n")
            else -> Unit
        }
    }

    /**
     * The response head forwarded to the client: the upstream status line and headers with the
     * hop-by-hop ones removed and `Connection: close` appended. The body is then streamed with
     * its original framing, so `Transfer-Encoding: chunked` and `Content-Length` stay as they
     * were.
     */
    private fun clientResponseHead(statusCode: Int, upstreamHead: String, framing: Framing): String {
        val statusLine = upstreamHead.substringBefore("\r\n")
        val headers = parseHeaders(upstreamHead).orEmpty()

        // A message we delimit ourselves (chunked / length / until close) gets its framing
        // rewritten from the validated [framing]. A body-less answer (HEAD, 204, 304, 1xx) keeps
        // the headers as they were: their Content-Length describes the representation, not a body
        val rewriteFraming = framing !is Framing.None

        return buildString {
            append(statusLine).append("\r\n")

            headers.forEach { (name, value) ->
                when {
                    name.equals("Connection", ignoreCase = true) -> Unit
                    name.equals("Keep-Alive", ignoreCase = true) -> Unit
                    name.equals("Proxy-Connection", ignoreCase = true) -> Unit

                    rewriteFraming && name.equals("Content-Length", ignoreCase = true) -> Unit
                    rewriteFraming && name.equals("Transfer-Encoding", ignoreCase = true) -> Unit

                    else -> append(name).append(": ").append(value).append("\r\n")
                }
            }

            appendFramingHeader(framing)

            append("Connection: close\r\n")
            append("\r\n")
        }
    }

    // ---------------------------------------------------------------- body forwarding

    private sealed interface Framing {
        object None : Framing
        class Length(val bytes: Long) : Framing
        object Chunked : Framing
        object UntilClose : Framing

        /**
         * Contradictory or unreadable framing. Never forwarded: the caller answers 400 (request)
         * or 502 (response) instead, because picking which of two conflicting headers to believe
         * is exactly what a smuggling attempt relies on.
         */
        class Invalid(val reason: String) : Framing
    }

    /** Thrown when a body does not follow its own framing; carries the status the client gets. */
    private class FramingException(val status: Int, message: String) : IOException(message)

    private fun requestFraming(headers: List<Pair<String, String>>): Framing {
        val transferEncoding = transferEncodingStatus(headers)

        if (transferEncoding is Framing.Invalid) return transferEncoding

        if (transferEncoding is Framing.Chunked) {
            if (headerValues(headers, "Content-Length").isNotEmpty()) {
                return Framing.Invalid("both Content-Length and Transfer-Encoding")
            }

            return Framing.Chunked
        }

        val contentLengths = headerValues(headers, "Content-Length")

        if (contentLengths.isEmpty()) {
            // A request without a length is treated as having no body: reading until EOF would
            // deadlock, the client is waiting for a response while we wait for its end of stream
            return Framing.None
        }

        val length = parseContentLength(contentLengths)
            ?: return Framing.Invalid("invalid Content-Length")

        return Framing.Length(length)
    }

    /**
     * `Transfer-Encoding` as a whole: [Framing.Chunked] when the only coding is chunked (the one
     * that can be streamed through without decoding), [Framing.Invalid] when it is something
     * else, [Framing.None] when the message carries none.
     */
    private fun transferEncodingStatus(headers: List<Pair<String, String>>): Framing {
        val values = headerValues(headers, "Transfer-Encoding")

        if (values.isEmpty()) return Framing.None

        val codings = values
            .flatMap { value -> value.split(',') }
            .map { coding -> coding.trim() }
            .filter { coding -> coding.isNotEmpty() }

        // `chunked` may only be applied once and only as the last coding; a second coding
        // (gzip beside chunked) would have to be decoded to re-frame the body, so it is refused
        if (codings.size != 1 || !codings[0].equals("chunked", ignoreCase = true)) {
            return Framing.Invalid("unsupported Transfer-Encoding: ${values.joinToString(" ")}")
        }

        return Framing.Chunked
    }

    /**
     * The single length of a head. RFC 9112 allows a repeated `Content-Length` only while every
     * value is the same number, so two different lengths, a non-number and a negative one are
     * all rejected instead of "the first one wins".
     */
    private fun parseContentLength(values: List<String>): Long? {
        var resolved: Long? = null

        values.forEach { value ->
            value.split(',').forEach { part ->
                val parsed = parseLengthToken(part.trim()) ?: return null

                if (resolved != null && resolved != parsed) return null

                resolved = parsed
            }
        }

        return resolved
    }

    /** Digits only: `+5`, `-1`, `0x10` and an empty value are all rejected. */
    private fun parseLengthToken(token: String): Long? {
        if (token.isEmpty() || token.length > 18) return null
        if (!token.all { char -> char in '0'..'9' }) return null

        return token.toLongOrNull()?.takeIf { length -> length >= 0 }
    }

    private fun responseFraming(
        headers: List<Pair<String, String>>,
        statusCode: Int,
        method: String,
    ): Framing {
        if (statusCode in 100..199 || statusCode == 204 || statusCode == 304) return Framing.None

        if (method.equals("HEAD", ignoreCase = true)) return Framing.None

        val transferEncoding = transferEncodingStatus(headers)

        if (transferEncoding is Framing.Invalid) return transferEncoding

        if (transferEncoding is Framing.Chunked) {
            if (headerValues(headers, "Content-Length").isNotEmpty()) {
                return Framing.Invalid("both Content-Length and Transfer-Encoding from the upstream")
            }

            return Framing.Chunked
        }

        val contentLengths = headerValues(headers, "Content-Length")

        if (contentLengths.isEmpty()) return Framing.UntilClose

        val length = parseContentLength(contentLengths)
            ?: return Framing.Invalid("invalid Content-Length from the upstream")

        return Framing.Length(length)
    }

    /**
     * Size of one chunk: 1..15 hex digits (a longer token cannot fit a `Long`), an optional
     * `;extension` is ignored. `-1`, `+1`, `0x10` and an empty line are protocol errors - the
     * old `toLongOrNull(16)` read `-1` as a valid size and silently stopped on anything else,
     * which desynchronised the framing.
     */
    private fun parseChunkSize(line: String): Long? {
        val token = line.substringBefore(';').trim()

        if (token.isEmpty() || token.length > 15) return null
        if (!token.all { char -> char in '0'..'9' || char in 'a'..'f' || char in 'A'..'F' }) return null

        return token.toLongOrNull(16)
    }

    /**
     * Streams a body in [COPY_BUFFER] sized chunks, counting the payload bytes and feeding the
     * [preview] (payload only - chunked framing is not part of it).
     *
     * [errorStatus] is the status the client is answered when the body does not follow its own
     * framing (400 for a request we could not read, 502 for an upstream that lied).
     */
    private fun forwardBody(
        input: InputStream,
        output: OutputStream,
        framing: Framing,
        preview: PreviewBuffer?,
        errorStatus: Int,
    ): Long {
        val buffer = ByteArray(COPY_BUFFER)

        return when (framing) {
            is Framing.None -> 0L

            is Framing.Length -> {
                var remaining = framing.bytes
                var total = 0L

                while (remaining > 0) {
                    val wanted = minOf(buffer.size.toLong(), remaining).toInt()
                    val read = input.read(buffer, 0, wanted)

                    // A body that stops short of its Content-Length is a truncated message:
                    // forwarding the next bytes as if they were part of it would be a desync
                    if (read == -1) {
                        throw FramingException(errorStatus, "the body is shorter than its Content-Length")
                    }

                    if (read > 0) {
                        output.write(buffer, 0, read)
                        output.flush()
                        preview?.append(buffer, read)
                        total += read
                        remaining -= read
                    }
                }

                total
            }

            is Framing.Chunked -> {
                var total = 0L

                while (true) {
                    val sizeLine = readLine(input, errorStatus)
                        ?: throw FramingException(errorStatus, "the chunked body ended without its last chunk")

                    val size = parseChunkSize(sizeLine)
                        ?: throw FramingException(errorStatus, "malformed chunk size")

                    output.write("$sizeLine\r\n".toByteArray(Charsets.ISO_8859_1))

                    if (size == 0L) {
                        // Trailer section ends with an empty line. It is a header block an
                        // attacker controls, so both its line count and its size are bounded
                        var trailerLines = 0
                        var trailerBytes = 0

                        while (true) {
                            val trailer = readLine(input, errorStatus)
                                ?: throw FramingException(errorStatus, "the chunked body ended inside its trailer")

                            trailerBytes += trailer.length

                            if (++trailerLines > MAX_TRAILER_LINES || trailerBytes > MAX_TRAILER_BYTES) {
                                throw FramingException(errorStatus, "the chunked trailer is too large")
                            }

                            output.write("$trailer\r\n".toByteArray(Charsets.ISO_8859_1))

                            if (trailer.isEmpty()) break
                        }

                        output.flush()

                        break
                    }

                    var remaining = size

                    while (remaining > 0) {
                        val wanted = minOf(buffer.size.toLong(), remaining).toInt()
                        val read = input.read(buffer, 0, wanted)

                        if (read == -1) {
                            throw FramingException(errorStatus, "the chunked body is shorter than announced")
                        }

                        if (read > 0) {
                            output.write(buffer, 0, read)
                            preview?.append(buffer, read)
                            total += read
                            remaining -= read
                        }
                    }

                    output.flush()

                    // The CRLF that terminates the chunk data
                    readLine(input, errorStatus)
                        ?: throw FramingException(errorStatus, "the chunked body ended after a chunk")

                    output.write("\r\n".toByteArray(Charsets.ISO_8859_1))
                }

                total
            }

            is Framing.UntilClose -> {
                var total = 0L

                while (true) {
                    val read = input.read(buffer)

                    if (read == -1) break

                    if (read > 0) {
                        output.write(buffer, 0, read)
                        output.flush()
                        preview?.append(buffer, read)
                        total += read
                    }
                }

                total
            }

            // Never reached: a message with invalid framing is refused before its head is
            // forwarded, so there is nothing to stream here
            is Framing.Invalid -> throw FramingException(errorStatus, framing.reason)
        }
    }

    // ---------------------------------------------------------------- helpers

    /** Copies [input] to [output] until EOF, counting the bytes into [counter]. */
    private fun pump(input: InputStream, output: OutputStream, counter: AtomicLong) {
        val buffer = ByteArray(COPY_BUFFER)

        while (true) {
            val read = input.read(buffer)

            if (read == -1) break

            if (read > 0) {
                output.write(buffer, 0, read)
                output.flush()
                counter.addAndGet(read.toLong())
            }
        }
    }

    private sealed interface HeadRead {
        class Ok(val text: String) : HeadRead
        object Closed : HeadRead
        object TooLarge : HeadRead
    }

    /**
     * Reads a request/response head (up to and including the empty line) one byte at a time -
     * the stream stays positioned right at the body.
     */
    private fun readHead(input: InputStream): HeadRead {
        val head = ByteArrayOutputStream(512)
        var matched = 0

        while (true) {
            val byte = input.read()

            if (byte == -1) return HeadRead.Closed

            head.write(byte)

            if (head.size() > MAX_HEAD_BYTES) return HeadRead.TooLarge

            matched = when {
                byte == '\r'.code && (matched == 0 || matched == 2) -> matched + 1
                byte == '\n'.code && (matched == 1 || matched == 3) -> matched + 1
                byte == '\r'.code -> 1
                else -> 0
            }

            if (matched == 4) return HeadRead.Ok(String(head.toByteArray(), Charsets.ISO_8859_1))
        }
    }

    /**
     * Reads one CRLF (or LF) terminated line.
     *
     * Returns `null` when the stream ends before a complete line - a partial line is not a line:
     * handing it back handed a truncated chunk size to the parser and desynchronised the framing.
     * A line longer than [MAX_LINE_BYTES] is a protocol error instead of being cut off.
     */
    private fun readLine(input: InputStream, errorStatus: Int): String? {
        val line = ByteArrayOutputStream(64)

        while (true) {
            val byte = input.read()

            if (byte == -1) return null

            if (byte == '\n'.code) {
                return String(line.toByteArray(), Charsets.ISO_8859_1).trimEnd('\r')
            }

            line.write(byte)

            if (line.size() > MAX_LINE_BYTES) {
                throw FramingException(errorStatus, "a line of the body is longer than $MAX_LINE_BYTES bytes")
            }
        }
    }

    /** `Triple(method, target, version)` or `null` when the request line is not usable. */
    private fun parseRequestLine(head: String): Triple<String, String, String>? {
        val line = head.substringBefore("\r\n").trim()

        if (line.isEmpty()) return null

        val parts = line.split(' ', limit = 3)

        if (parts.size < 3) return null

        val method = parts[0].trim()
        val target = parts[1].trim()
        val version = parts[2].trim()

        // The line is forwarded verbatim: a control character in it (a bare LF inside the
        // target, for instance) starts a new header line upstream
        if (parts.any { part -> hasControlChars(part) }) return null

        if (method.isEmpty() || target.isEmpty() || !version.startsWith("HTTP/")) return null

        return Triple(method, target, version)
    }

    private fun parseStatusCode(head: String): Int? {
        val parts = head.substringBefore("\r\n").trim().split(' ', limit = 3)

        if (parts.size < 2) return null

        return parts[1].toIntOrNull()?.takeIf { it in 100..599 }
    }

    /**
     * `null` when a line carries a control character: the head is then refused as a whole
     * instead of being forwarded, because a bare CR/LF in a name or a value is a header
     * injection (or a second request) once it reaches the upstream.
     */
    private fun parseHeaders(head: String): List<Pair<String, String>>? {
        val lines = head.split("\r\n")

        if (lines.size <= 1) return emptyList()

        val headers = ArrayList<Pair<String, String>>(minOf(lines.size, MAX_HEADER_LINES))

        for (index in 1 until lines.size) {
            val line = lines[index]

            if (line.isEmpty()) break

            if (headers.size >= MAX_HEADER_LINES) break

            val colon = line.indexOf(':')

            if (colon <= 0) continue

            val name = line.substring(0, colon).trim()
            val value = line.substring(colon + 1).trim()

            if (hasControlChars(name) || hasControlChars(value)) return null

            headers.add(name to value)
        }

        return headers
    }

    /**
     * Tab is legitimate whitespace inside a header value; every other character below 0x20 (and
     * DEL) does not belong in a header name, a value or a request line.
     */
    private fun hasControlChars(value: String): Boolean = value.any { char ->
        (char.code < 0x20 && char != '\t') || char.code == 0x7F
    }

    /** Every value of [name], in the order the head carried them. */
    private fun headerValues(headers: List<Pair<String, String>>, name: String): List<String> =
        headers.filter { (headerName, _) -> headerName.equals(name, ignoreCase = true) }
            .map { (_, value) -> value }

    private fun headerValue(headers: List<Pair<String, String>>, name: String): String? =
        headers.firstOrNull { (headerName, _) -> headerName.equals(name, ignoreCase = true) }?.second

    private fun charsetOf(contentType: String?): Charset {
        val charsetName = contentType
            ?.split(';')
            ?.drop(1)
            ?.map { it.trim() }
            ?.firstOrNull { it.startsWith("charset", ignoreCase = true) }
            ?.substringAfter('=')
            ?.trim()
            ?.trim('"')
            ?: return Charsets.UTF_8

        return runCatching { Charset.forName(charsetName) }.getOrDefault(Charsets.UTF_8)
    }

    private class Target(
        val scheme: String,
        val host: String,
        val port: Int,
        val pathAndQuery: String,
    )

    /**
     * Resolves what the client asked for into an upstream target.
     *
     * A proxy request normally carries an absolute URI (`GET http://host/path HTTP/1.1`). Some
     * clients send origin form (`GET /path`), in which case the `Host` header supplies the
     * destination. Anything that is not plain HTTP (an `https://` absolute URI) is rejected -
     * the request would have to be tunnelled, not forwarded in clear text.
     */
    private fun parseTarget(target: String, headers: List<Pair<String, String>>): Target? {
        if (target.startsWith("/")) {
            val hostHeader = headerValue(headers, "Host") ?: return null
            val authority = parseAuthority(hostHeader, DEFAULT_HTTP_PORT) ?: return null

            return Target("http", authority.first, authority.second, target)
        }

        val url = runCatching { URL(target) }.getOrNull() ?: return null
        val scheme = url.protocol?.lowercase(Locale.ROOT) ?: return null

        if (scheme != "http") return null

        val host = url.host?.takeIf { it.isNotBlank() } ?: return null
        val port = if (url.port > 0) url.port else DEFAULT_HTTP_PORT
        val file = url.file.orEmpty()
        val pathAndQuery = when {
            file.isEmpty() -> "/"
            file.startsWith("/") -> file
            else -> "/$file"
        }

        return Target(scheme, host, port, pathAndQuery)
    }

    /** `host:port` / `host` / `[::1]:443` / `user@host:port` -> host and port. */
    private fun parseAuthority(authority: String, defaultPort: Int): Pair<String, Int>? {
        var value = authority.trim()

        if (value.isEmpty()) return null

        val at = value.lastIndexOf('@')

        if (at >= 0) value = value.substring(at + 1)

        value = value.substringBefore('/')

        var host: String
        var port: Int

        if (value.startsWith("[")) {
            val end = value.indexOf(']')

            if (end < 0) return null

            host = value.substring(1, end)

            val rest = value.substring(end + 1)

            port = if (rest.startsWith(":")) {
                rest.substring(1).toIntOrNull() ?: return null
            } else {
                defaultPort
            }
        } else {
            val colon = value.lastIndexOf(':')

            if (colon >= 0) {
                host = value.substring(0, colon)
                port = value.substring(colon + 1).toIntOrNull() ?: return null
            } else {
                host = value
                port = defaultPort
            }
        }

        if (host.isEmpty()) return null

        if (port !in 1..65535) return null

        return host to port
    }

    /**
     * The reason phrase of the statuses the proxy answers with itself. Kept together so the
     * status code and the reason can never drift apart.
     */
    private fun reasonOf(code: Int): String = when (code) {
        400 -> "Bad Request"
        403 -> "Forbidden"
        411 -> "Length Required"
        431 -> "Request Header Fields Too Large"
        else -> "Bad Gateway"
    }

    /**
     * Whether [method] normally carries a body. A request with one of these methods and neither
     * `Content-Length` nor `Transfer-Encoding` is answered with 411 instead of being forwarded as
     * an empty body: the client usually still sent one, and dropping it silently is worse than
     * telling it what is missing.
     */
    private fun mayCarryBody(method: String): Boolean = when (method.uppercase(Locale.ROOT)) {
        "POST", "PUT", "PATCH" -> true
        else -> false
    }

    /**
     * True when the target is this very proxy: `127.0.0.1:<our port>`. Forwarding to ourselves
     * would open a connection per connection until the (bounded) pools are exhausted.
     */
    private fun isSelfTarget(host: String, targetPort: Int): Boolean {
        val ownPort = port
        if (ownPort <= 0 || targetPort != ownPort) return false

        return when (host.trim().lowercase(Locale.ROOT).trim('[', ']')) {
            "127.0.0.1", "localhost", "::1", "0.0.0.0", "::", "localhost.localdomain" -> true
            else -> false
        }
    }

    private fun writeSimpleResponse(output: OutputStream, code: Int, reason: String) {
        val body = "$code $reason".toByteArray(Charsets.UTF_8)

        val head = "HTTP/1.1 $code $reason\r\n" +
            "Content-Type: text/plain; charset=utf-8\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Connection: close\r\n\r\n"

        runCatching {
            output.write(head.toByteArray(Charsets.ISO_8859_1))
            output.write(body)
            output.flush()
        }
    }

    private fun describeError(error: Throwable): String =
        error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName

    private fun closeQuietly(socket: Socket?) {
        runCatching { socket?.close() }
    }

    private fun closeQuietly(socket: ServerSocket?) {
        runCatching { socket?.close() }
    }

    private fun newPool(name: String, threads: Int): ExecutorService {
        val counter = AtomicInteger(1)

        val factory = ThreadFactory { runnable ->
            Thread(runnable, "$name-${counter.getAndIncrement()}").apply { isDaemon = true }
        }

        return Executors.newFixedThreadPool(threads, factory)
    }

    /**
     * Collects the first [limit] bytes of a textual body.
     *
     * The rest of the body keeps streaming to the client; only this buffer stops growing, at
     * which point [truncated] is set so the record says so.
     */
    private class PreviewBuffer(private val limit: Int) {

        private val buffer = ByteArrayOutputStream(1024)

        var truncated: Boolean = false
            private set

        fun append(source: ByteArray, length: Int) {
            if (truncated) return

            val room = limit - buffer.size()

            if (room <= 0) {
                truncated = true

                return
            }

            if (length > room) {
                buffer.write(source, 0, room)
                truncated = true
            } else {
                buffer.write(source, 0, length)
            }
        }

        fun text(charset: Charset): String? {
            if (buffer.size() == 0) return null

            return sanitize(String(buffer.toByteArray(), charset))
        }

        /** Control characters would make the preview unreadable (and unprintable) in a dialog. */
        private fun sanitize(text: String): String = buildString(text.length) {
            text.forEach { char ->
                when {
                    char == '\n' || char == '\r' || char == '\t' -> append(char)
                    char.code < 0x20 || char.code == 0x7F -> append(' ')
                    else -> append(char)
                }
            }
        }
    }
}
