@file:OptIn(ExperimentalCoroutinesApi::class, DelicateCoroutinesApi::class)

package com.f0x1d.logfox.mcp.impl

import android.os.SystemClock

import android.util.Log
import com.f0x1d.logfox.feature.logging.api.domain.GetLogsFlowUseCase
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayLogRecorder
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayLogRecordingState
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayUseCase
import com.f0x1d.logfox.feature.logging.api.model.LogLevel
import com.f0x1d.logfox.feature.logging.api.model.LogLine
import com.f0x1d.logfox.mcp.api.ContentBlock
import com.f0x1d.logfox.mcp.api.McpProtocol
import com.f0x1d.logfox.mcp.api.McpTool
import com.f0x1d.logfox.mcp.api.ToolResult
import com.f0x1d.logfox.mcp.api.model.McpLogLine
import com.f0x1d.logfox.mcp.impl.tools.LogCursorAnchor
import com.f0x1d.logfox.mcp.impl.tools.resolveSince
import com.f0x1d.logfox.mcp.impl.tools.sessionGenerationOrNull
import com.f0x1d.logfox.mcp.impl.tools.toCursorAnchor
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible

import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.GZIPOutputStream
import java.io.OutputStreamWriter
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

private typealias HttpRequest = McpRequest
private typealias JsonBody = McpJsonBody

/**
 * Minimal, dependency-free HTTP server exposing LogFox logs over MCP
 * (Server-Sent Events transport) plus a small REST API.
 *
 * Supported endpoints:
 * - `GET /sse` - MCP SSE transport (returns `endpoint` event with message URL)
 * - `POST /messages?sessionId=<id>` - MCP JSON-RPC message endpoint
 * - `POST /mcp` - Streamable HTTP JSON-RPC entry (response returned in place)
 * - `GET /mcp` - Streamable HTTP server-to-client SSE stream (Mcp-Session-Id header)
 * - `GET /logs` - SSE stream of new log lines
 * - `POST /logs/clear`, `GET /query`, `POST /query/set`, `GET /filters`
 * - `GET /tools`, `POST /tools/{name}/call`
 * - `GET /health`, `GET /help`
 */
internal class McpHttpServer(
    private val port: Int,
    // Shared secret. The server listens on all interfaces so AI clients on the LAN can reach
    // it; without a token any device (or any web page via CSRF/DNS-rebinding) could read the
    // whole logcat and clear it
    private val token: String,
    private val gson: Gson,
    private val tools: Map<String, McpTool>,
    private val getLogsFlowUseCase: GetLogsFlowUseCase,
    // Lets a resource report whether the hidden display is up, so an agent stops guessing
    private val virtualDisplayUseCase: VirtualDisplayUseCase,
    private val virtualDisplayLogRecorder: VirtualDisplayLogRecorder,
    // Where `export_logs` writes its files; served back by `GET /exports/<name>` so a client
    // can download an export without shell access to the app's private storage
    private val exportsDir: File,
    // Address the listening socket binds to. Default is all interfaces so AI clients on the LAN
    // can reach it; an explicit host (e.g. 127.0.0.1) restricts it.
    private val bindHost: String = "0.0.0.0",
) {
    /**
     * Exact byte counts measured while a tool result is built, carried back to `writeJson` so
     * JSON-RPC responses pre-size their buffer in one shot (same as the REST path). Gson's
     * JsonObject is final, so the hints travel beside it instead of as a subclass field.
     */
    private class ToolHints {
        var payloadHint: Int = 0
        var contentBytesHint: Int = 0
    }

    private class ToolEnvelope(
        val json: JsonObject,
        val payloadHint: Int = 0,
        val contentBytesHint: Int = 0,
    )


    private val scopeExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        Timber.e(throwable, "[MCP] Uncaught exception in server scope")
    }

    /**
     * The dispatcher that runs *work* (a tool call, a resource read, a REST alias).
     *
     * The accept loop, every accepted connection and every stream used to run on
     * `Dispatchers.IO`, whose pool is shared with the whole app: 32 connections plus 8 streams
     * could pin most of it and starve the app's own file/database work. A private view of the
     * same pool bounds how much this server can take.
     *
     * Only work runs here. Blocking socket reads (accept + one blocking read per connection)
     * used to share this budget, and because a limited view hands out [IO_PARALLELISM] threads
     * no matter whether a coroutine is computing or blocked in `read()`, eight idle keep-alive
     * sockets (plus the accept loop sitting in `accept()`) took every single thread: the server
     * answered nothing at all, not even `/health`. Reads now run on [connectionDispatcher] and
     * [acceptDispatcher]; see [IO_PARALLELISM] for the thread budget.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val ioDispatcher = Dispatchers.IO.limitedParallelism(IO_PARALLELISM)

    /**
     * Blocking socket reads: the per-connection request loop (bounded by [MAX_CLIENTS]) and the
     * streams that own their socket. 32 connections can therefore all wait in `read()` at the
     * same time without touching the work budget above.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val connectionDispatcher = Dispatchers.IO.limitedParallelism(CONNECTION_PARALLELISM)

    /**
     * The accept loop blocks in `ServerSocket.accept()` for the whole lifetime of the server, so
     * it gets a thread of its own instead of competing with the connections (it was the 8th
     * coroutine that completed the deadlock described on [ioDispatcher]).
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val acceptDispatcher = Dispatchers.IO.limitedParallelism(1)

    private var scope = CoroutineScope(SupervisorJob() + ioDispatcher + scopeExceptionHandler)
    private val running = AtomicBoolean(false)

    /** Cheap observability: exposed by /health and the server_info tool. */
    private val requestsServed = java.util.concurrent.atomic.AtomicLong()
    private val connectionsServed = java.util.concurrent.atomic.AtomicLong()
    private val responseNanos = java.util.concurrent.atomic.AtomicLong()
    private val startedAtMs = SystemClock.elapsedRealtime()

    // Denominator of avg_response_ms: only non-streaming requests are timed, so a 15-minute SSE
    // stream must not be counted as one slow request here
    private val timedResponses = java.util.concurrent.atomic.AtomicLong()

    /** Non-streaming responses whose write/flush deadline expired (a stalled client). */
    private val writeTimeouts = java.util.concurrent.atomic.AtomicLong()

    /** Requests rejected with 503 because no execution slot became free in time. */
    private val rejectedBusy = java.util.concurrent.atomic.AtomicLong()

    /** Streams rejected with 429 because every stream slot was taken. */
    private val rejectedStreams = java.util.concurrent.atomic.AtomicLong()

    /**
     * Log lines a `/logs` stream had to drop because its client stopped keeping up. The stream
     * reports them to the client as `event: dropped` and the total is visible here.
     */
    private val logsStreamDropped = java.util.concurrent.atomic.AtomicLong()

    /** SSE responses refused because that session's response queue was over its byte budget. */
    private val sessionQueueRejects = java.util.concurrent.atomic.AtomicLong()

    /**
     * Requests the connection layer itself refused with 400/408/431/505: malformed frames that
     * never became an [HttpRequest] and therefore never reached a handler.
     */
    private val requestRejects = java.util.concurrent.atomic.AtomicLong()

    /** How long requests waited for an execution slot: the "am I queued" signal. */
    private val queueNanos = java.util.concurrent.atomic.AtomicLong()
    private val queueWaits = java.util.concurrent.atomic.AtomicLong()

    /** Requests currently running (holding an execution slot). */
    private val activeRequests = java.util.concurrent.atomic.AtomicInteger()

    /** Streams aborted because the client stopped reading (a write made no progress). */
    private val streamStalls = java.util.concurrent.atomic.AtomicLong()

    /** Requests answered with 500 by [routeGuarded] (an unexpected failure inside a handler). */
    private val errorResponses = java.util.concurrent.atomic.AtomicLong()

    // start() switches to an IO thread to bind. If the service is destroyed inside that
    // window, stop() sees serverSocket == null, so the freshly bound socket used to stay
    // open with nobody owning it while the manager reported "not running" - every later
    // start then failed with "port already in use" until the process died
    private val stopped = AtomicBoolean(false)
    private val sessions = ConcurrentHashMap<String, McpSession>()

    /**
     * One-time SSE session token -> session id.
     *
     * The legacy SSE transport hands the client a `/messages?sessionId=..&token=..` URL. That URL
     * used to embed the server's shared secret; it now carries a per-session token that is only
     * good for that session's message endpoint and dies with the stream.
     */
    private val sessionTokens = ConcurrentHashMap<String, String>()

    // Keep-alive connections outlive a single request, so stop() has to close them itself
    // instead of waiting for the socket read timeout to expire
    private val activeClients = ConcurrentHashMap.newKeySet<Socket>()

    // Streamable HTTP sessions created by initialize and ended by DELETE (or LRU eviction).
    // Each holds the real McpSession push state (log level, resource subscriptions, bounded
    // byte-budgeted queue) so POST /mcp requests and the GET /mcp server-to-client SSE stream
    // share one session. Access-order LinkedHashMap keeps LRU order and makes
    // lookup/touch + insert + eviction one atomic operation under httpSessionLock.
    private val httpSessionLock = Any()
    private val httpSessions = LinkedHashMap<String, McpSession>(16, 0.75f, true)

    /** Looks up a known session and touches its LRU position atomically. */
    private fun findHttpSession(id: String): McpSession? = synchronized(httpSessionLock) {
        // `[]` updates access order on an access-order LinkedHashMap (containsKey does not).
        httpSessions[id]
    }

    private fun httpSessionList(): List<McpSession> = synchronized(httpSessionLock) {
        httpSessions.values.toList()
    }

    /** Atomically evicts the least recently used session(s) if needed and registers a new one. */
    private fun createHttpSession(negotiatedProtocol: String? = null): Pair<String, McpSession> =
        synchronized(httpSessionLock) {
            val evicted = ArrayList<McpSession>()
            while (httpSessions.size >= McpProtocol.MAX_SESSIONS) {
                val eldest = httpSessions.keys.firstOrNull() ?: break
                httpSessions.remove(eldest)?.let(evicted::add)
            }

            val session = McpSession(
                id = UUID.randomUUID().toString(),
                messageToken = "",
            )
            session.negotiatedProtocol = negotiatedProtocol
            httpSessions[session.id] = session

            evicted.forEach(::closeSessionQuietly)
            session.id to session
        }

    private fun removeHttpSession(id: String): Boolean {
        val removed = synchronized(httpSessionLock) { httpSessions.remove(id) } ?: return false
        closeSessionQuietly(removed)
        return true
    }

    private fun closeSessionQuietly(session: McpSession) {
        session.cancelJobs()
        runCatching { session.channel.close() }
    }

    private fun clearHttpSessions() {
        val removed = synchronized(httpSessionLock) {
            val all = httpSessions.values.toList()
            httpSessions.clear()
            all
        }
        removed.forEach(::closeSessionQuietly)
    }

    private val clientSemaphore = Semaphore(MAX_CLIENTS)

    // Bounded queue of /messages (legacy SSE POST) bodies waiting to be processed. Admission is
    // non-blocking and happens BEFORE 202 Accepted is written and before a coroutine is launched,
    // so a flood cannot queue thousands of suspended coroutines holding parsed JSON trees.
    private val messagePendingSemaphore = Semaphore(MAX_PENDING_MESSAGES)

    // Connection count alone was not enough: one client could fire hundreds of concurrent
    // tools/call requests on a single connection (read_logs collects 5 s of live output)
    // and exhaust the shared IO pool
    private val requestSemaphore = Semaphore(MAX_CONCURRENT_REQUESTS)

    // Long polling (read_logs with wait_ms / mode=live) sleeps for up to 20 s while it holds a
    // slot. When it shared the request budget, 8 idle waits stopped every other tool call and
    // even the /health check with a 503, so it gets a small budget of its own.
    private val longPollSemaphore = Semaphore(MAX_CONCURRENT_LONG_POLLS)

    private var serverSocket: ServerSocket? = null
    private val lifecycleLock = Any()

    // suspend + IO: binding a ServerSocket on the main thread throws
    // NetworkOnMainThreadException under StrictMode and blocks the UI otherwise
    suspend fun start() = withContext(ioDispatcher) {
        val socket = ServerSocket()

        try {
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(bindHost, port))
        } catch (e: Exception) {
            // A failed bind used to leave the unbound socket to the garbage collector
            runCatching { socket.close() }
            throw e
        }

        // A stopped instance is dead for good, and start/stop must not interleave between
        // checking `stopped` and publishing the socket + launching acceptLoop: without this
        // lock stop() could see serverSocket == null and cancel the scope just before start()
        // launched into it, leaking a listening socket while reporting the server as running.
        synchronized(lifecycleLock) {
            if (stopped.get()) {
                runCatching { socket.close() }
                throw IllegalStateException("server was stopped while binding")
            }

            // stop() cancels the scope, so a restarted instance needs a fresh one
            if (scope.coroutineContext[Job]?.isActive != true) {
                scope = CoroutineScope(SupervisorJob() + ioDispatcher + scopeExceptionHandler)
            }

            serverSocket = socket
            running.set(true)

            // The `server_diagnostics` tool lives in the tool map, which is built before this
            // instance exists: it reaches the live counters through this binding instead of
            // needing a second snapshot implementation. Bound on start, cleared on stop, so a
            // stopped server is never kept alive by the tool.
            McpRuntimeStats.bind(this) { metricsJson() }

            // Blocking ServerSocket.accept() runs on its own single-thread view (acceptDispatcher),
            // never on ioDispatcher's 16 work slots.
            scope.launch(acceptDispatcher) { acceptLoop(socket) }

            // Buffer revision watcher for resources/subscribe; cancelled with the scope on stop
            launchResourceUpdateWatcher()
        }

        Timber.d("[MCP] Server started successfully on port $port")
    }

    fun stop() = synchronized(lifecycleLock) {
        stopped.set(true)
        running.set(false)

        McpRuntimeStats.unbind(this)

        runCatching { serverSocket?.close() }
        serverSocket = null

        activeClients.forEach { client -> runCatching { client.close() } }
        activeClients.clear()

        sessions.values.forEach { session ->
            session.cancelJobs()
            runCatching { session.channel.close() }
        }
        sessions.clear()
        sessionTokens.clear()
        clearHttpSessions()

        // cancelChildren() left the scope active, so work started after stop() (or by a
        // restarted instance sharing the same scope) was never cancelled
        scope.cancel()

        Timber.d("[MCP] Server stopped successfully")
    }

    private suspend fun acceptLoop(socket: ServerSocket) {
        var failures = 0

        while (running.get()) {
            val client = try {
                socket.accept().also { failures = 0 }
            } catch (e: Exception) {
                if (!running.get()) return

                failures++
                Timber.e(e, "[MCP] Failed to accept connection")

                // Without backoff a persistent accept error (e.g. EMFILE) turned this into a
                // 100% CPU busy loop while `isRunning` still reported true
                delay((100L * failures).coerceAtMost(2_000L))
                null
            } ?: continue

            // Bounded concurrency: every accepted connection used to get its own coroutine on
            // the shared Dispatchers.IO pool, so enough idle clients starved the whole app.
            //
            // A slot is taken with tryAcquire: waiting in acquire() (even bounded to 15 s) kept
            // accepting sockets while every slot was pinned, so a LAN attacker could pile up
            // thousands of file descriptors before EMFILE. When all slots are busy the new
            // socket is simply closed.
            // Acquire the connection permit BEFORE launching (never inside the coroutine):
            // when the connectionDispatcher's 32 threads are all busy, an un-admitted coroutine
            // queue used to pile up accepted sockets that were neither in `activeClients` (so
            // stop() could not close them) nor holding a permit. Now over-limit sockets are
            // rejected right here without creating a coroutine at all, and admitted sockets are
            // tracked in `activeClients` before `launch` returns.
            if (!clientSemaphore.tryAcquire()) {
                runCatching {
                    client.soTimeout = 1_000
                    val out = client.getOutputStream()
                    out.write(SERVICE_BUSY_RESPONSE_BYTES)
                    out.flush()
                }
                runCatching { client.close() }
                continue
            }

            activeClients.add(client)

            // One shared, idempotent cleanup block owned by both handleClient's `finally` and
            // the Job's invokeOnCompletion (covers cancel-before-start too): it removes the
            // socket from activeClients, closes it and releases the client permit exactly once.
            val cleanedUp = AtomicBoolean(false)
            val cleanup: () -> Unit = {
                if (cleanedUp.compareAndSet(false, true)) {
                    activeClients.remove(client)
                    runCatching { client.close() }
                    clientSemaphore.release()
                }
            }

            try {
                val job = scope.launch(connectionDispatcher) { handleClient(client, cleanup) }
                job.invokeOnCompletion { cleanup() }
            } catch (t: Throwable) {
                cleanup()
                throw t
            }
        }
    }

    private suspend fun handleClient(client: Socket, cleanup: () -> Unit) {
        // accept() may hand over a socket right as stop() closes every active client.
        // Ownership (activeClients entry + client permit) was already registered before launch.
        if (stopped.get() || !running.get()) {
            cleanup()
            return
        }

        connectionsServed.incrementAndGet()

        try {
            // A client that connects and never sends anything used to hold an IO thread
            // forever (slowloris); the socket read timeout closes it
            client.soTimeout = SOCKET_TIMEOUT_MS

            // Our own buffer (HttpInput) replaced a BufferedInputStream wrapper: the line
            // reader needs to keep the bytes that follow a newline available for the next line
            // and for the body, which a plain chunked read could not do - see HttpInput.
            val input = HttpInput(client.getInputStream())
            val output = ConnectionOutput(client.getOutputStream())

            var served = 0
            // Anonymous /mcp requests (no Mcp-Session-Id) used to share one "http-anon"
            // cancellation scope for the whole server, so one client's notifications/cancelled
            // could cancel another client's request with the same JSON-RPC id. They are scoped
            // by peer address (see handleMcpPost) so a cancel that arrives on a new socket from
            // the same client still finds its request; the full-length connection id keeps the
            // per-socket fallback collision-free.
            val connectionId = UUID.randomUUID().toString()
            val peerHost = runCatching { client.inetAddress?.hostAddress }.getOrNull().orEmpty()

            // HTTP/1.1 keep-alive. Every tool call used to cost a TCP handshake, a fresh
            // coroutine and a fresh set of buffered streams - and an assistant that polls
            // (read_logs once a second, or search -> stats -> read chains) does that dozens of
            // times per session. Serving several requests on one socket removes all of it.
            //
            // Only requests whose body was fully consumed may be followed by another one:
            // readRequest closes the connection itself for oversized or unauthorized bodies.
            while (running.get()) {
                val read = readRequest(input, client)

                // A request that never became a valid HttpRequest is answered with the status
                // code that describes it (400/408/431/505) and the socket is closed afterwards:
                // whatever is left in the stream cannot be trusted to start a new request. An
                // idle socket that was simply closed by the peer gets no answer at all.
                if (read is RequestReadResult.Failure) {
                    writeRequestFailure(output, read)
                    break
                }

                val request = (read as? RequestReadResult.Ok)?.request
                    ?.copy(connectionId = connectionId, peerHost = peerHost)
                    ?: break

                requestsServed.incrementAndGet()

                val streaming = isStreamingPath(request)
                val startedAt = System.nanoTime()

                // gzip is negotiated per request, not per connection: a keep-alive socket can
                // carry a curl call without Accept-Encoding followed by one that asks for it.
                // Streams (SSE) are never compressed - they are already incremental and a
                // compressor in the middle would delay every event by its buffer.
                output.gzipAllowed = !streaming && acceptsGzip(request.headers["accept-encoding"])
                output.responseStarted = false

                // HEAD must get the headers of the GET response but no body (RFC 9110). Writing
                // the body left those bytes in the keep-alive socket, where the client parsed
                // them as the status line of its next response.
                val routeOutput: OutputStream =
                    if (request.method == "HEAD") HeadOnlyOutputStream(output) else output

                // The last response on this connection says Connection: close instead of
                // keep-alive: a client that reused a socket the server is about to close hit
                // an EOF/ECONNRESET right after sending a non-idempotent request
                // Also honour the client's Connection: close / HTTP/1.0: the header used to
                // say keep-alive while the server closed the socket right after the response
                // Streaming paths own the socket until the client leaves, so any early error
                // they write must also announce Connection: close; otherwise the client tries
                // to reuse a socket this loop closes right after route() returns.
                output.closing = !request.keepAlive || served + 1 >= MAX_REQUESTS_PER_CONNECTION || streaming

                if (streaming) {
                    // Streams own the socket until the client leaves; they are bounded by
                    // MAX_CONCURRENT_STREAMS, not by the request budget. Counted here for every
                    // streaming path (/sse, /logs, /mcp GET): before, only /mcp GET was counted,
                    // so 32 idle /logs streams could occupy all MAX_CLIENTS slots forever
                    if (activeStreams.incrementAndGet() > MAX_CONCURRENT_STREAMS) {
                        activeStreams.decrementAndGet()
                        rejectedStreams.incrementAndGet()

                        writeJson(
                            output,
                            JsonObject().apply { addProperty("error", "Too many open streams") },
                            status = "429 Too Many Requests",
                            extraHeaders = mapOf("Connection" to "close"),
                        )

                        break
                    }

                    try {
                        route(request, routeOutput, client)
                    } finally {
                        activeStreams.decrementAndGet()
                    }
                } else {
                    // Metadata requests (/health, /tools, initialize, ...) take no permit at all
                    // and long polls (read_logs with wait_ms / mode=live) are admitted against
                    // their own budget: with one shared budget, 8 sleeping read_logs calls
                    // answered every other tool call - and /health - with a 503.
                    val semaphore = admissionSemaphore(request)

                    // The handler runs on the work dispatcher, not on the connection thread that
                    // is blocked in `read()` between requests: an idle keep-alive socket must not
                    // cost a work thread (see ioDispatcher).
                    if (semaphore == null) {
                        if (!withContext(ioDispatcher) { routeGuarded(client, request, routeOutput) }) break
                    } else {
                        // nanoTime, like responseNanos: elapsedRealtime is milliseconds and
                        // dividing it by 1_000_000 made avg_queue_ms always read 0
                        val queueStart = System.nanoTime()
                        val admitted = withTimeoutOrNull(QUEUE_TIMEOUT_MS) {
                            semaphore.acquire()
                        } != null

                        if (!admitted) {
                            rejectedBusy.incrementAndGet()

                            writeJson(
                                output,
                                JsonObject().apply { addProperty("error", "Server busy, retry later") },
                                status = "503 Service Unavailable",
                                extraHeaders = mapOf("Connection" to "close"),
                            )

                            break
                        }

                        queueNanos.addAndGet(System.nanoTime() - queueStart)
                        queueWaits.incrementAndGet()
                        activeRequests.incrementAndGet()

                        var handled = true

                        try {
                            handled = withContext(ioDispatcher) { routeGuarded(client, request, routeOutput) }
                        } finally {
                            activeRequests.decrementAndGet()
                            semaphore.release()
                        }

                        if (!handled) break
                    }
                }

                output.flush()

                if (!streaming) {
                    timedResponses.incrementAndGet()
                    responseNanos.addAndGet(System.nanoTime() - startedAt)
                }

                // A stream lives until the client goes away, so nothing follows it on this
                // socket; a client that asked to close does not expect a second request either
                if (!request.keepAlive || streaming) break

                // A handler announced `Connection: close` on its own (an export download, an
                // error answer): the client will close the socket, so waiting for another
                // request on it only burned an idle timeout
                if (output.closing) break

                // Drop the connection after a bounded number of requests: a client that keeps
                // polling gets a new socket, while a single connection can never pin a slot forever
                if (++served >= MAX_REQUESTS_PER_CONNECTION) break
            }
        } catch (deadline: WriteDeadlineException) {
            // A client that stopped reading: the response write was cut at the deadline
            writeTimeouts.incrementAndGet()
            Timber.w("[MCP] Closed a connection whose response write exceeded %d ms", WRITE_DEADLINE_MS)
        } catch (timeout: java.net.SocketTimeoutException) {
            // An idle keep-alive connection simply expired - not an error worth logging
        } catch (throwable: Throwable) {
            if (throwable is CancellationException) throw throwable

            // Malformed input can raise an OutOfMemoryError, which `catch (Exception)`
            // used to let escape and kill the whole app process
            Timber.e(throwable, "[MCP] Failed to handle connection")
        } finally {
            cleanup()
        }
    }

    /**
     * Bounds a non-streaming request: a client that stops reading blocks write()/flush() on the
     * socket forever, and the request permit it holds was only released when route() returned.
     * The deadline is above the tool budget ([REQUEST_TIMEOUT_MS]) so legitimate slow calls pass;
     * on expiry the socket is closed (which unblocks the writer) and the permit is freed.
     */
    private suspend fun routeWithWriteDeadline(client: Socket, request: HttpRequest, output: OutputStream) {
        coroutineScope {
            val job = launch { route(request, output, client) }

            if (withTimeoutOrNull(WRITE_DEADLINE_MS) { job.join() } == null) {
                runCatching { client.close() }
                job.cancel()
                throw WriteDeadlineException()
            }
        }
    }

    /**
     * Runs the request handler and answers 500 when it throws something unexpected.
     *
     * A Throwable escaping `route` used to reach the connection handler, which only logged it
     * and closed the socket: the client saw a bare EOF and - for a non-idempotent call
     * (clear_logs, notes) - could not tell whether the work had happened, so it retried.
     *
     * @return false when the connection must not be reused any more
     */
    private suspend fun routeGuarded(
        client: Socket,
        request: HttpRequest,
        output: OutputStream,
    ): Boolean = try {
        routeWithWriteDeadline(client, request, output)
        true
    } catch (deadline: WriteDeadlineException) {
        throw deadline
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (throwable: Throwable) {
        Timber.e(throwable, "[MCP] ${request.method} ${request.path} failed")

        errorResponses.incrementAndGet()

        val started = when (output) {
            is ConnectionOutput -> output.responseStarted
            is HeadOnlyOutputStream -> output.responseStarted
            else -> false
        }

        if (started) {
            // A 500 appended after response bytes would be parsed as part of the body (e.g. a
            // truncated export). Closing the connection lets the client detect the short read.
            markClosing(output)
            return false
        }

        runCatching {
            writeJson(
                output,
                JsonObject().apply {
                    addProperty("error", "Internal error (${throwable.javaClass.simpleName})")
                },
                status = "500 Internal Server Error",
                extraHeaders = mapOf("Connection" to "close"),
            )
        }

        false
    }

    /**
     * Which budget a non-streaming request is admitted against, or `null` for "no permit".
     *
     * - `null`: metadata requests, which only read in-memory state. They used to need a request
     *   permit, so a busy tool budget made `/health`, `/tools` and the `initialize` handshake
     *   answer 503 and a client concluded the server was down.
     * - [longPollSemaphore]: a call that sleeps waiting for device output instead of working.
     * - [requestSemaphore]: everything that actually runs a tool.
     */
    private fun admissionSemaphore(request: HttpRequest): Semaphore? = when (classifyAdmission(request)) {
        Admission.META -> null
        Admission.LONG_POLL -> longPollSemaphore
        Admission.REQUEST -> requestSemaphore
    }

    private enum class Admission { META, LONG_POLL, REQUEST }

    /**
     * Picks the budget for one non-streaming request.
     *
     * - [Admission.META]: only reads in-memory state (`/health`, `/tools`, `initialize`,
     *   `tools/list`), admitted without a permit so a busy tool budget cannot make the server
     *   look down.
     * - [Admission.LONG_POLL]: a `read_logs` call that sleeps waiting for device output.
     * - [Admission.REQUEST]: everything that actually runs work, including `/filters` (it runs
     *   the `server_info` tool, which reads preferences and waits for the filters database).
     *
     * The JSON-RPC verdict is taken from the parsed method, never from a substring of the body:
     * Gson accepts `"tools\/call"` or `"tools/c\u0061ll"` as the same method name, so a
     * substring test let a client skip the request budget (or the long-poll budget) by writing
     * an escape in the method. A body that does not parse is treated as real work (fail closed);
     * it is answered with a parse error right after admission anyway.
     */
    private fun classifyAdmission(request: HttpRequest): Admission {
        if (request.method == METHOD_OPTIONS) return Admission.META

        val path = request.path

        if (path == "/health" || path == "/help" || path == "/" || path == "/tools") return Admission.META

        // POST /messages answers 202 at once and takes a permit of its own for the work
        if (path == "/messages" || path == "/mcp/messages") return Admission.META

        if (path == "/mcp") {
            if (request.method == "DELETE") return Admission.META
            if (request.method != "POST") return Admission.META

            val json = request.parsedJson.value.value ?: return Admission.REQUEST
            val method = json.stringOrNull("method")

            if (method != METHOD_TOOLS_CALL && method != METHOD_RESOURCES_READ) return Admission.META
            if (method == METHOD_RESOURCES_READ) return Admission.REQUEST

            val params = json.objOrNull("params") ?: return Admission.REQUEST
            val toolName = params.stringOrNull("name") ?: return Admission.REQUEST
            val arguments = params.objOrNull("arguments") ?: JsonObject()

            return if (isLongPollCall(toolName, arguments)) Admission.LONG_POLL else Admission.REQUEST
        }

        if (path.startsWith("/tools/") && path.endsWith("/call")) {
            val toolName = path.removePrefix("/tools/").removeSuffix("/call")
            val json = request.parsedJson.value.value ?: return Admission.REQUEST

            return if (isLongPollCall(toolName, json)) Admission.LONG_POLL else Admission.REQUEST
        }

        return Admission.REQUEST
    }

    /**
     * A call that blocks on device output rather than working: `read_logs` with `wait_ms` +
     * `since_id` or `mode=live`. Only those move to the long-poll budget - a plain `read_logs`
     * snapshot is a normal request and keeps using the request budget.
     */
    private fun isLongPollCall(toolName: String, arguments: JsonObject): Boolean {
        if (toolName != TOOL_READ_LOGS) return false

        // A tool that does not declare itself long-polling keeps its plain request budget
        if (tools[toolName]?.isLongPolling != true) return false

        // `logs` is a merged tool: only its read action (the default) can block for a wait
        val action = arguments.stringOrNull("action")?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (action.isNotEmpty() && action != ACTION_LOGS_READ) return false

        if (arguments.stringOrNull("mode")?.trim()?.lowercase(Locale.ROOT) == READ_LOGS_MODE_LIVE) return true

        // wait_ms alone is a plain read: only since_id + wait_ms blocks waiting for new lines.
        // Admission runs BEFORE route()/tool validation and outside routeGuarded's try block:
        // malformed numbers must never throw out of classifyAdmission, they are reported by
        // the tool itself once admitted.
        return runCatching {
            val waitMs = arguments.intOrNull("wait_ms") ?: 0
            val sinceId = arguments.longOrNull("since_id")
            waitMs > 0 && sinceId != null
        }.getOrDefault(false)
    }

    /**
     * Requests that switch the socket into a long-lived stream and cannot be reused.
     *
     * Purely path-based: a HEAD probe on an SSE endpoint is still a streaming path (it used to
     * be routed into the stream handler, where it held a request permit and a stream slot for
     * up to 30 minutes while the head-only output silently discarded the body). HEAD is answered
     * with the headers alone in [route].
     */
    private fun isStreamingPath(request: HttpRequest): Boolean =
        request.path == "/sse" ||
            request.path == "/mcp/sse" ||
            request.path == "/logs" ||
            (request.path == "/mcp" && (request.method == "GET" || request.method == "HEAD"))

    /** Encoded once: every request used to allocate it (twice per request). */
    private val expectedTokenBytes: ByteArray by lazy { token.toByteArray() }

    private fun isAuthorized(request: HttpRequest): Boolean {
        if (token.isEmpty()) return true

        // MessageDigest.isEqual does not short-circuit, so the comparison time does not reveal
        // how many leading characters matched. The token itself is matched exactly: folding
        // case (as the old equals(ignoreCase = true) did) would halve the entropy of a hex token.
        val expected = expectedTokenBytes

        val header = request.headers["authorization"]

        if (header != null &&
            header.length > BEARER_PREFIX.length &&
            header.regionMatches(0, BEARER_PREFIX, 0, BEARER_PREFIX.length, ignoreCase = true)
        ) {
            val presented = header.substring(BEARER_PREFIX.length).trim()

            if (MessageDigest.isEqual(presented.toByteArray(), expected)) return true
        }

        val queryToken = request.query["token"] ?: return false

        if (MessageDigest.isEqual(queryToken.toByteArray(), expected)) return true

        // Legacy SSE message URL: a per-session one-time token instead of the shared secret
        return isSessionTokenValid(request, queryToken)
    }

    /**
     * Accepts the one-time token [handleSse] hands out.
     *
     * Bound to `/messages` and to that exact session id, so a token that leaked through a log or
     * a proxy cannot be replayed against `/logs`, `/mcp` or another client's session.
     */
    private fun isSessionTokenValid(request: HttpRequest, presented: String): Boolean {
        if (request.path != "/messages" && request.path != "/mcp/messages") return false

        val sessionId = sessionTokens[presented] ?: return false

        if (request.query["sessionId"] != sessionId) return false

        return sessions.containsKey(sessionId)
    }

    private fun isAllowedOrigin(request: HttpRequest): Boolean {
        if (request.headers["origin"] != null) return false

        // IPv6 literals arrive bracketed (`[::1]:8765`): stripping at the first ':' left "[",
        // which rejected every local IPv6 client with a 403
        val hostHeader = request.headers["host"] ?: return true
        val host = if (hostHeader.startsWith("[")) {
            hostHeader.substringBefore(']').removePrefix("[")
        } else {
            hostHeader.substringBefore(':')
        }.lowercase(Locale.ROOT)

        // DNS rebinding uses an attacker-controlled host name that resolves to the device
        if (host == "localhost" || host == "127.0.0.1" || host == "::1") return true

        // IPv6 LAN clients (fc00::/7 unique-local, fe80::/10 link-local): every one of them
        // used to get a 403, so devices on an IPv6-only LAN could not reach the server at all
        if (host.contains(':')) {
            if (host.startsWith("fc") || host.startsWith("fd") ||
                host.startsWith("fe8") || host.startsWith("fe9") ||
                host.startsWith("fea") || host.startsWith("feb")
            ) {
                return true
            }

            // Only a literal is turned into an address. `InetAddress.getByName` on anything
            // that is not one falls through to a name service lookup, on the request thread and
            // with a timeout nobody controls: a `Host: [zz::1]` header was enough to make the
            // server query a resolver before it answered 403. The bytes are parsed here and
            // passed to getByAddress, which never touches the network.
            val address = ipv6Literal(host) ?: return false

            return address.isLoopbackAddress || address.isSiteLocalAddress || address.isLinkLocalAddress
        }

        return LAN_HOST.matches(host)
    }


    /**
     * An IPv6 literal as an [InetAddress], `null` when [text] is not one.
     *
     * Parsed by hand on purpose - see [isAllowedOrigin] - and only hex digits, `:` and `.` can
     * get through, so a host name (the only thing a DNS lookup would be good for) is impossible.
     */
    private fun ipv6Literal(text: String): InetAddress? {
        val bytes = ipv6Bytes(text) ?: return null

        return runCatching { InetAddress.getByAddress(bytes) }.getOrNull()
    }

    private fun ipv6Bytes(text: String): ByteArray? {
        if (text.isEmpty() || text.length > 45) return null

        val doubleColon = text.indexOf("::")

        // `::` compresses once; a second one (also inside `:::`) is not an address
        if (doubleColon >= 0 && text.indexOf("::", doubleColon + 2) >= 0) return null

        val head = if (doubleColon >= 0) text.substring(0, doubleColon) else text
        val tail = if (doubleColon >= 0) text.substring(doubleColon + 2) else ""

        val headGroups = ipv6Groups(head) ?: return null
        val tailGroups = if (doubleColon >= 0) ipv6Groups(tail) ?: return null else emptyList()

        if (doubleColon < 0) {
            if (headGroups.size != 8) return null
        } else if (headGroups.size + tailGroups.size > 7) {
            return null
        }

        val values = IntArray(8)
        var index = 0

        for (value in headGroups) values[index++] = value

        // The compressed zero run sits between the two halves
        index = 8 - tailGroups.size

        for (value in tailGroups) values[index++] = value

        val bytes = ByteArray(16)

        for (group in values.indices) {
            bytes[group * 2] = ((values[group] shr 8) and 0xFF).toByte()
            bytes[group * 2 + 1] = (values[group] and 0xFF).toByte()
        }

        return bytes
    }

    /** One half of an IPv6 literal, `null` when it is not made of hex groups (a trailing
     *  dotted quad counts as two groups). */
    private fun ipv6Groups(half: String): List<Int>? {
        if (half.isEmpty()) return emptyList()

        val parts = half.split(':')
        val values = ArrayList<Int>(parts.size + 1)

        for (index in parts.indices) {
            val part = parts[index]

            if (part.isEmpty()) return null

            if (index == parts.lastIndex && part.contains('.')) {
                val address = ipv4Bytes(part) ?: return null

                values.add(((address[0].toInt() and 0xFF) shl 8) or (address[1].toInt() and 0xFF))
                values.add(((address[2].toInt() and 0xFF) shl 8) or (address[3].toInt() and 0xFF))
                continue
            }

            if (part.length > 4) return null
            if (!part.all { char -> char in '0'..'9' || char in 'a'..'f' || char in 'A'..'F' }) return null

            values.add(part.toInt(16))
        }

        return values
    }

    private fun ipv4Bytes(text: String): ByteArray? {
        val parts = text.split('.')

        if (parts.size != 4) return null

        val address = ByteArray(4)

        for (index in parts.indices) {
            val value = parts[index].toIntOrNull() ?: return null

            if (value !in 0..255) return null

            address[index] = value.toByte()
        }

        return address
    }

    private suspend fun route(request: HttpRequest, output: OutputStream, client: Socket) {
        val path = request.path

        Timber.d("[MCP] %s %s", request.method, path)

        if (request.oversized) {
            writeJson(
                output,
                JsonObject().apply { addProperty("error", "Request body too large") },
                status = "413 Payload Too Large",
                extraHeaders = mapOf("Connection" to "close"),
            )

            return
        }

        if (request.headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true) {
            // The chunked body is never decoded, so the endpoints below saw an empty body and
            // reported "Parse error" / "Invalid JSON" for a request that was perfectly valid
            writeJson(
                output,
                JsonObject().apply {
                    addProperty("error", "Chunked request bodies are not supported; send Content-Length")
                },
                status = "411 Length Required",
                extraHeaders = mapOf("Connection" to "close"),
            )

            return
        }

        // Both checks already ran while the request was read (before the body was allocated), so
        // the answer reuses that verdict instead of hashing the token a second time per request
        if (!request.authorized) {
            writeJson(
                output,
                JsonObject().apply { addProperty("error", "Unauthorized") },
                status = "401 Unauthorized",
                extraHeaders = mapOf("Connection" to "close"),
            )

            return
        }

        if (!request.originAllowed) {
            // A browser always sends Origin. Rejecting it stops any visited web page from
            // firing a "simple request" (no preflight) at /logs/clear or reading /logs via
            // DNS rebinding
            writeJson(
                output,
                JsonObject().apply { addProperty("error", "Forbidden origin") },
                status = "403 Forbidden",
                extraHeaders = mapOf("Connection" to "close"),
            )

            return
        }

        when {
            // Anything but the five methods below is refused before a path is looked at. The
            // handlers match on the path alone, so a PUT/PATCH fell through to them (`PUT
            // /health` answered 200), and TRACE/CONNECT are cross-site tracing vectors no client
            // of this server needs
            !KNOWN_METHODS.contains(request.method) -> writeJson(
                output,
                JsonObject().apply { addProperty("error", "Method Not Allowed: ${request.method}") },
                status = "405 Method Not Allowed",
                extraHeaders = mapOf("Allow" to ALLOW_METHODS, "Connection" to "close"),
            )

            // OPTIONS says what may be asked here (RFC 9110 9.3.7 asks for the Allow header; a
            // bare 204 left a client guessing). `OPTIONS *` lands here as well: the request
            // target "*" becomes the path "*" and nothing else matches it
            request.method == METHOD_OPTIONS -> writeResponse(
                output,
                "204 No Content",
                CONTENT_TYPE_TEXT,
                EMPTY_BYTES,
                mapOf("Allow" to ALLOW_METHODS),
            )

            // Both discovery documents are immutable for this server instance: the body, its
            // ETag and its gzip form are built once, so a poll costs one compare + one write.
            path == "/help" || path == "/" -> writeRawJson(
                output,
                cachedHelpDocBytes,
                etag = cachedHelpDocEtag,
                ifNoneMatch = request.headers[IF_NONE_MATCH_HEADER],
                gzipped = cachedHelpDocGzipBytes,
            )

            path == "/health" -> writeJson(
                output,
                metricsJson(),
                // Conditional GET: the ETag is a hash of exactly the bytes this response was
                // built from, so a 304 can never describe an older payload. It only matches when
                // two polls see byte-identical counters - /health carries `requests`/`uptime_s`,
                // so in practice that means a client polling while nothing else happens. /tools
                // and /help, which are immutable, hit their 304 every time after the first call.
                ifNoneMatch = request.headers[IF_NONE_MATCH_HEADER],
            )

            // A HEAD probe on an SSE endpoint must not open a stream: it only wants the headers
            request.method == "HEAD" && isStreamingPath(request) -> writeHead(
                output,
                "200 OK",
                "text/event-stream",
                0,
                mapOf("Cache-Control" to "no-cache", "Connection" to "close"),
            )

            path == "/sse" || path == "/mcp/sse" -> handleSse(output, client)

            path == "/messages" || path == "/mcp/messages" -> {
                if (request.method == "POST") {
                    handleMessagePost(request, output)
                } else {
                    writeJson(
                        output,
                        JsonObject().apply { addProperty("error", "Method Not Allowed") },
                        status = "405 Method Not Allowed",
                        extraHeaders = mapOf("Allow" to "POST", "Connection" to "close"),
                    )
                }
            }

            path == "/mcp" && request.method == "POST" -> handleMcpPost(request, output)

            // Streamable HTTP "Listening for Messages from the Server": the client opens GET /mcp
            // with its Mcp-Session-Id to receive notifications/progress, notifications/message
            // (logging/setLevel) and notifications/resources/updated (resources/subscribe) that
            // POST requests enqueue. Previously GET /mcp answered 405 AND session state was not
            // passed to handleJsonRpc, so logging/setLevel on Streamable HTTP was a silent no-op
            // and subscriptions were rejected - those capabilities only worked on legacy /sse.
            path == "/mcp" && request.method == "GET" -> handleMcpStreamGet(request, output, client)

            path == "/mcp" && request.method == "DELETE" -> handleMcpDelete(request, output)

            // `GET /exports/<name>` downloads a file that `export_logs` wrote. The export tool
            // used to answer with a path inside the app's private storage that no client could
            // read: the answer was useless without shell access.
            // HEAD too: a download client (or curl -I) that only wants the size got a 405 while
            // GET answered 200. The head-only output stream drops the body and this handler
            // skips the copy for it, so HEAD costs one stat and no file I/O at all
            path.startsWith("/exports/") && (request.method == "GET" || request.method == "HEAD") ->
                handleExportDownload(path, output, request.headers[IF_NONE_MATCH_HEADER])

            path.startsWith("/exports/") -> writeJson(
                output,
                JsonObject().apply { addProperty("error", "Method Not Allowed") },
                status = "405 Method Not Allowed",
                extraHeaders = mapOf("Allow" to "GET, HEAD", "Connection" to "close"),
            )

            // /logs is a one-way SSE stream: only GET opens it. A POST used to be accepted and
            // then held a stream slot until the client gave up.
            path == "/logs" && request.method != "GET" -> writeJson(
                output,
                JsonObject().apply { addProperty("error", "Method Not Allowed") },
                status = "405 Method Not Allowed",
                extraHeaders = mapOf("Allow" to "GET", "Connection" to "close"),
            )

            path == "/logs" -> {
                // Optional server-side filters: a client that only cares about errors stops
                // receiving (and paying for) every debug line at the source.
                val levelText = request.query["level"]?.trim()?.uppercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
                val level = parseLogLevel(levelText)

                // Reconnect support. Every event of this stream now carries `id: <log line id>`,
                // so a browser EventSource (or any SSE client that follows the spec) sends
                // `Last-Event-ID` when it reconnects, and `?since_id=` is the explicit form for
                // clients that cannot set a header on a stream (curl, fetch).
                val sinceIdText = request.query["since_id"]?.trim()?.takeIf { it.isNotEmpty() }
                val lastEventId = request.headers[LAST_EVENT_ID_HEADER]?.trim()?.toLongOrNull()?.takeIf { it >= 0 }
                val sinceId = if (sinceIdText != null) sinceIdText.toLongOrNull()?.takeIf { it >= 0 } else lastEventId

                if (levelText != null && level == null) {
                    writeJson(
                        output,
                        JsonObject().apply { addProperty("error", "Unknown level: $levelText (V/D/I/W/E/F/S)") },
                        status = "400 Bad Request",
                    )
                } else if (sinceIdText != null && sinceId == null) {
                    // An explicit argument that cannot be honoured is refused, not ignored: a
                    // client that asked for "only what I missed" must never silently get "from
                    // now on" instead
                    writeJson(
                        output,
                        JsonObject().apply {
                            addProperty("error", "Invalid since_id: $sinceIdText (expected a log line id)")
                        },
                        status = "400 Bad Request",
                    )
                } else {
                    handleLogsSse(
                        output = output,
                        client = client,
                        level = level,
                        tagFilter = request.query["tag"]?.trim()?.takeIf { it.isNotEmpty() },
                        sinceId = sinceId,
                    )
                }
            }

            // State-changing endpoints must be POST: a bare GET is what a cross-site
            // <img>/<script> can trigger without an Origin header, which isAllowedOrigin
            // cannot reject.
            //
            // These are thin aliases over the tools: one implementation, one response shape
            // ({ok, content, data}).
            path == "/logs/clear" && request.method == "POST" ->
                handleToolByName("logs", CLEAR_LOGS_BODY, output)

            path == "/query" && (request.method == "GET" || request.method == "HEAD") ->
                handleToolByName("query", QUERY_GET_BODY, output)

            path == "/query/set" && request.method == "POST" ->
                handleToolByName("query", querySetBody(request.body), output)

            // get_filters was folded into server_info (the environment report); the alias keeps
            // the endpoint (its `data.filters` field is the old response)
            path == "/filters" && (request.method == "GET" || request.method == "HEAD") ->
                handleToolByName(TOOL_SERVER_INFO, "", output)

            path == "/query" || path == "/filters" -> writeJson(
                output,
                JsonObject().apply { addProperty("error", "Method Not Allowed") },
                status = "405 Method Not Allowed",
                extraHeaders = mapOf("Allow" to "GET, HEAD", "Connection" to "close"),
            )

            // `?detail=names|brief|full` (default full, the historical payload): a client that
            // only wants the tool names should not have to parse 20 JSON schemas per poll
            path == "/tools" -> {
                val detail = normalizeToolsDetail(request.query["detail"])

                if (detail == TOOLS_DETAIL_FULL) {
                    writeRawJson(
                        output,
                        cachedToolsListBytes,
                        etag = cachedToolsListEtag,
                        ifNoneMatch = request.headers[IF_NONE_MATCH_HEADER],
                        gzipped = cachedToolsListGzipBytes,
                    )
                } else {
                    writeJson(
                        output,
                        toolsListJson(detail),
                        ifNoneMatch = request.headers[IF_NONE_MATCH_HEADER],
                    )
                }
            }

            path.startsWith("/tools/") && path.endsWith("/call") && request.method == "POST" ->
                handleToolByName(
                    path.removePrefix("/tools/").removeSuffix("/call"),
                    request.body,
                    output,
                    parsed = request.parsedJson.value,
                )

            else -> writeJson(
                output,
                JsonObject().apply {
                    addProperty("error", "Not found: $path")
                    add("endpoints", endpointDescriptions())
                },
                status = "404 Not Found",
            )
        }
    }

    // region MCP transport

    /**
     * Closes the socket of a stream that makes no write progress.
     *
     * A socket has a read timeout but no write timeout: with a client that stops reading (closed
     * lid, frozen app, paused emulator) `flush()` blocks for up to [STREAM_MAX_LIFETIME_MS] while
     * the stream holds a thread and a stream slot. Closing the socket makes the blocked write
     * throw, which ends the stream and frees the slot. One watchdog per stream, always cancelled
     * with it.
     */
    private inner class StreamWriteWatchdog(private val client: Socket) {
        @Volatile
        private var lastProgressAt = SystemClock.elapsedRealtime()

        private var job: Job? = null

        /** Recorded after every successful write/flush. */
        fun progress() {
            lastProgressAt = SystemClock.elapsedRealtime()
        }

        fun start() {
            job = scope.launch {
                while (running.get()) {
                    delay(WRITE_STALL_TICK_MS)

                    if (SystemClock.elapsedRealtime() - lastProgressAt > WRITE_STALL_MS) {
                        streamStalls.incrementAndGet()

                        Timber.w("[MCP] Stream write stalled for %d ms, closing the socket", WRITE_STALL_MS)
                        runCatching { client.close() }

                        return@launch
                    }
                }
            }
        }

        fun stop() {
            job?.cancel()
            job = null
        }
    }

    /**
     * UTF-8 length of [text] - what the socket actually writes - instead of `length * 2`.
     *
     * One CJK character is 1 UTF-16 unit but 3 UTF-8 bytes, so the old estimate let a session
     * queue up to ~1.5x its byte budget when the responses carried Chinese text (log lines,
     * diagnosis reports). Four-byte characters (surrogate pairs) count as 4.
     */
    private fun utf8Length(text: String): Int = mcpUtf8Length(text)

    /**
     * Queues one JSON-RPC response for the session's SSE writer.
     *
     * The payload is serialised here (once) so its size is known: the session queue is bounded
     * in bytes, not in messages. A client that stops reading used to accumulate suspended
     * coroutines and their payloads until the process ran out of memory; now the response is
     * refused with -32000 and counted in /health.
     *
     * Bounded wait: a send that cannot make progress is abandoned instead of pinning the caller.
     */
    private suspend fun enqueueSessionResponse(session: McpSession, response: JsonObject, label: String) {
        // A detached POST handler can reach here after the SSE stream closed and cancelled it.
        if (session.channel.isClosedForSend) return

        val payload = gson.toJson(response)
        val cost = utf8Length(payload)

        if (!session.reserve(cost)) {
            sessionQueueRejects.incrementAndGet()

            // Notifications are droppable: answering a notification with an error frame would
            // put {"id":null,"error":...} on the SSE stream, which matches no pending request.
            if (!shouldSendQueueBudgetRefusal(response)) {
                Timber.d("[MCP] Session queue over its byte budget, dropping notification %s", label)
                return
            }

            Timber.w("[MCP] Session queue over its byte budget, refusing a %d byte response for %s", cost, label)

            if (session.channel.isClosedForSend) return

            // Tell the client why it got nothing, in a compact answer that always fits
            val refusal = gson.toJson(
                errorResponse(
                    response.get("id"),
                    -32000,
                    "Session queue over budget: a response of $cost bytes was refused",
                ),
            )
            val refusalCost = utf8Length(refusal)

            if (session.reserve(refusalCost)) {
                var queued = false

                try {
                    if (!session.channel.isClosedForSend) {
                        queued = withTimeoutOrNull(CHANNEL_SEND_TIMEOUT_MS) {
                            session.channel.send(QueuedResponse(refusal, refusalCost))
                        } != null
                    }
                } catch (closed: ClosedSendChannelException) {
                    // The SSE stream closed between the isClosedForSend check and send()
                    queued = false
                } finally {
                    // The SSE reader releases the cost only after it takes an element off the
                    // channel, so release here exactly when the handoff did not happen.
                    if (!queued) session.release(refusalCost)
                }
            }

            return
        }

        var queued = false

        try {
            if (!session.channel.isClosedForSend) {
                queued = withTimeoutOrNull(CHANNEL_SEND_TIMEOUT_MS) {
                    session.channel.send(QueuedResponse(payload, cost))
                } != null
            }
        } catch (closed: ClosedSendChannelException) {
            // Same TOCTOU as the refusal path: treat a closed stream as "nothing was queued"
            queued = false
        } finally {
            if (!queued) session.release(cost)
        }
    }

    private suspend fun handleSse(output: OutputStream, client: Socket) {
        val session = McpSession(
            id = UUID.randomUUID().toString(),
            messageToken = UUID.randomUUID().toString(),
        )

        sessions[session.id] = session
        sessionTokens[session.messageToken] = session.id

        // Buffered: an event is three writes (prefix, payload, terminator), and every response
        // used to turn into three syscalls on the raw socket
        val buffered = BufferedOutputStream(output, SSE_BUFFER_BYTES)

        // Events go through a char writer: a response used to be serialised to a String and then
        // copied into a byte array before it reached the socket
        val writer = OutputStreamWriter(buffered, Charsets.UTF_8)

        val watchdog = StreamWriteWatchdog(client)
        watchdog.start()

        try {
            // Both writes are inside try: they used to sit outside, so a client that
            // disconnected immediately left a session in the map forever and every later
            // POST kept pushing responses into a channel nobody reads
            writeSseHeaders(buffered)
            watchdog.progress()

            // The message URL carries a one-time token of this session, not the shared secret:
            // the URL ends up in client logs, shell history and proxy logs, and the long-lived
            // token must never travel there. A client that sends the main token still works.
            val endpointSuffix = token.takeIf { it.isNotEmpty() }?.let { "&token=${session.messageToken}" }.orEmpty()

            writeEventText(writer, EVENT_ENDPOINT, "/messages?sessionId=${session.id}$endpointSuffix")
            writer.flush()
            watchdog.progress()

            Timber.d("[MCP] SSE opened, sessionId=%s", session.id)

            // A socket has a read timeout but no write timeout: a client that stops reading
            // (frozen app, paused laptop) blocks flush() forever and the stream slot is never
            // released. The stream is therefore time-bounded - SSE clients reconnect.
            val deadline = SystemClock.elapsedRealtime() + STREAM_MAX_LIFETIME_MS

            while (running.get() && SystemClock.elapsedRealtime() < deadline) {
                // select: withTimeoutOrNull { channel.receive() } can drop an element that was
                // resumed in the same instant the timeout cancelled the coroutine - that lost a
                // JSON-RPC response the client was waiting for
                val response = select<QueuedResponse?> {
                    session.channel.onReceive { it }
                    onTimeout(SSE_KEEPALIVE_MS) { null }
                }

                if (response == null) {
                    writer.write(SSE_KEEPALIVE_TEXT)
                    writer.flush()
                    watchdog.progress()
                } else {
                    // The queue's byte budget is released as soon as the response left it -
                    // with the cost measured at enqueue time instead of measuring the string again
                    session.release(response.cost)

                    writeEventText(writer, EVENT_MESSAGE, response.payload)
                    writer.flush()
                    watchdog.progress()
                }
            }
        } catch (throwable: Throwable) {
            if (throwable is CancellationException) throw throwable

            Timber.d("[MCP] SSE closed for %s: %s", session.id, throwable.message)
        } finally {
            watchdog.stop()

            // Cancel derived message-processing jobs before closing the channel so none of
            // them can send into a closed channel or keep running for an abandoned session
            session.cancelJobs()
            sessions.remove(session.id)
            sessionTokens.remove(session.messageToken)
            session.channel.close()

            Timber.d("[MCP] SSE closed for %s", session.id)
        }
    }

    /**
     * `GET /mcp` (Streamable HTTP server-to-client stream, protocol 2025-03-26 / 2025-06-18).
     *
     * Unlike legacy `/sse`, closing this stream does NOT end the session: a Streamable HTTP
     * client may reconnect `GET /mcp` at any time with the same `Mcp-Session-Id` and keeps its
     * `logging/setLevel` threshold, resource subscriptions and queued notifications. Only
     * `DELETE /mcp`, LRU eviction or server stop ends the session (which closes [McpSession.channel]
     * and wakes the `onReceiveCatching` branch immediately, without waiting for a 15 s keepalive).
     *
     * Only one GET stream may read a session's queue at a time (a second one gets 409): two
     * readers competing on one channel would split the notifications between them, losing
     * messages on both streams.
     */
    private suspend fun handleMcpStreamGet(request: HttpRequest, output: OutputStream, client: Socket) {
        val sessionId = request.headers[HEADER_SESSION_ID.lowercase(Locale.ROOT)]
        val session = sessionId?.let(::findHttpSession)

        val preRejection = streamableGetRejection(
            sessionId = sessionId,
            sessionKnown = session != null,
            accept = request.headers["accept"],
            streamAlreadyOpen = false,
        )
        if (preRejection != null) {
            writeJson(
                output,
                JsonObject().apply { addProperty("error", preRejection.message) },
                status = preRejection.status,
                extraHeaders = mapOf("Connection" to "close"),
            )
            return
        }

        session!!

        if (!session.tryAcquireGetStream()) {
            val conflict = streamableGetRejection(
                sessionId = sessionId,
                sessionKnown = true,
                accept = request.headers["accept"],
                streamAlreadyOpen = true,
            )!!
            writeJson(
                output,
                JsonObject().apply { addProperty("error", conflict.message) },
                status = conflict.status,
                extraHeaders = mapOf("Connection" to "close"),
            )
            return
        }

        val buffered = BufferedOutputStream(output, SSE_BUFFER_BYTES)
        val writer = OutputStreamWriter(buffered, Charsets.UTF_8)
        val watchdog = StreamWriteWatchdog(client)
        watchdog.start()

        try {
            writeSseHeaders(buffered)
            // Immediate comment frame: confirms the stream to the client (and flushes proxy
            // buffers) without delivering a JSON-RPC message that has no meaning.
            writer.write(SSE_KEEPALIVE_TEXT)
            writer.flush()
            watchdog.progress()

            val deadline = SystemClock.elapsedRealtime() + STREAM_MAX_LIFETIME_MS

            coroutineScope {
                // Watch for peer TCP close (FIN/RST) so a reconnecting client can reopen GET /mcp
                // immediately instead of waiting up to SSE_KEEPALIVE for the next write to fail.
                val peerClosed = launch(Dispatchers.IO) {
                    runInterruptible {
                        runCatching {
                            val input = client.getInputStream()
                            val scratch = ByteArray(64)
                            while (true) {
                                if (input.read(scratch) < 0) break
                            }
                        }
                    }
                }
                try {
                    while (running.get() && SystemClock.elapsedRealtime() < deadline) {
                        val response = select<Any?> {
                            session.channel.onReceive { it }
                            peerClosed.onJoin { PeerDisconnected }
                            onTimeout(SSE_KEEPALIVE_MS) { null }
                        }

                        when {
                            response === PeerDisconnected -> break

                            response == null -> {
                                writer.write(SSE_KEEPALIVE_TEXT)
                                writer.flush()
                                watchdog.progress()
                            }

                            response is QueuedResponse -> {
                                session.release(response.cost)
                                writeEventText(writer, EVENT_MESSAGE, response.payload)
                                writer.flush()
                                watchdog.progress()
                            }
                        }
                    }
                } finally {
                    peerClosed.cancel()
                }
            }
        } catch (throwable: Throwable) {
            if (throwable is CancellationException) throw throwable
            Timber.d("[MCP] /mcp stream closed for %s: %s", session.id, throwable.message)
        } finally {
            watchdog.stop()
            session.releaseGetStream()
        }
    }

    private suspend fun handleMessagePost(request: HttpRequest, output: OutputStream) {
        val sessionId = request.query["sessionId"]

        if (sessionId.isNullOrEmpty()) {
            writeJson(
                output,
                JsonObject().apply { addProperty("error", "Missing sessionId") },
                status = "400 Bad Request",
            )
            return
        }

        val session = sessions[sessionId]

        if (session == null) {
            writeJson(
                output,
                JsonObject().apply { addProperty("error", "Unknown sessionId: $sessionId") },
                status = "404 Not Found",
            )
            return
        }

        // Same answer as /mcp: a batch array is a valid JSON value but not a JSON-RPC request
        if (request.body.trimStart().startsWith("[")) {
            writeJson(
                output,
                errorResponse(null, -32600, "JSON-RPC batches are not supported by protocol $PROTOCOL_VERSION"),
                status = "400 Bad Request",
            )
            return
        }

        // Parsed at most once per request: admission and routing already share this result
        val parsedBody = request.parsedJson.value

        if (parsedBody.tooDeep) {
            writeJson(
                output,
                errorResponse(null, -32700, "JSON nesting too deep (max $MAX_JSON_DEPTH)"),
                status = "400 Bad Request",
            )
            return
        }

        val message = parsedBody.value

        if (message == null) {
            writeJson(
                output,
                JsonObject().apply { addProperty("error", "Invalid JSON") },
                status = "400 Bad Request",
            )
            return
        }
        Timber.d("[MCP] Processing msg for %s", sessionId)

        // Non-blocking bounded admission BEFORE 202 Accepted and BEFORE scope.launch:
        // a flood that exceeds the global (64) or per-session (16) pending queue budget gets an
        // immediate HTTP 429 with Retry-After and creates no coroutine and no JSON-RPC task.
        // Normal serial clients have 1-4 in flight and never hit this cap.
        val globalPendingAcquired = messagePendingSemaphore.tryAcquire()
        val sessionPendingAcquired = if (globalPendingAcquired) session.tryAcquirePending() else false

        if (!sessionPendingAcquired) {
            if (globalPendingAcquired) messagePendingSemaphore.release()
            rejectedBusy.incrementAndGet()

            writeJson(
                output,
                JsonObject().apply { addProperty("error", "Too many pending messages, retry later") },
                status = "429 Too Many Requests",
                extraHeaders = mapOf("Retry-After" to "1"),
            )
            return
        }

        // Idempotent, thread-safe release of the two pending-queue slots only (the execution
        // admission semaphore below has its own independent acquire/release pair).
        val pendingReleased = AtomicBoolean(false)
        val releasePendingSlots: () -> Unit = {
            if (pendingReleased.compareAndSet(false, true)) {
                session.releasePending()
                messagePendingSemaphore.release()
            }
        }

        try {
            writeResponse(output, "202 Accepted", CONTENT_TYPE_TEXT, "Accepted".toByteArray())

            val job = scope.launch {
                // Register this detached job with the session so closing the SSE stream can cancel
                // the in-flight tool call instead of leaving it to finish into a closed channel.
                val currentJob = currentCoroutineContext()[Job]

                if (currentJob != null) session.track(currentJob)

                try {
                    // The HTTP request's permit is released as soon as 202 is written, so the work done
                    // here must take a permit of its own: otherwise a single SSE connection could run
                    // unlimited concurrent tool calls outside the request budget.
                    // A long poll takes the long-poll budget instead, exactly like the /mcp path.
                    // Decided from the parsed message: the path-based admission classifies every
                    // /messages post as plain metadata, so long polls on the legacy SSE transport
                    // used to hold request permits for their whole 20 s wait.
                    val rpcToolName = if (message.stringOrNull("method") == "tools/call") {
                        message.objOrNull("params")?.stringOrNull("name")
                    } else {
                        null
                    }
                    val rpcArgs = message.objOrNull("params")?.objOrNull("arguments") ?: JsonObject()
                    val admission = if (rpcToolName != null && isLongPollCall(rpcToolName, rpcArgs)) {
                        longPollSemaphore
                    } else {
                        requestSemaphore
                    }
                    val admitted = withTimeoutOrNull(QUEUE_TIMEOUT_MS) { admission.acquire() } != null

                    if (!admitted) {
                        rejectedBusy.incrementAndGet()

                        val busyError = jsonRpcRequestErrorOrNull(
                            message,
                            -32000,
                            "Server busy, retry later",
                        )
                        if (busyError != null) {
                            enqueueSessionResponse(session, busyError, "sse:$sessionId")
                        }

                        return@launch
                    }

                    // The permit is released as soon as the tool work finishes (see the finally on
                    // this inner try). The old code released it in an outer finally that wrapped the
                    // channel.send as well, so a client that stopped reading held a permit for up to
                    // 10 s per request and 16 such sessions starved the whole server.
                    val response = try {
                        try {
                            // A tool that never returns (a hung terminal, a blocking file read) used to
                            // hold a permit forever. Bound the work itself, not the HTTP hop.
                            // RpcOutcome keeps "completed with no response" (a notification) apart from
                            // "timed out": withTimeoutOrNull returns null for both, so every notification
                            // was answered with a -32603 Request timed out error
                            val outcome = withTimeoutOrNull(toolTimeoutMs(rpcToolName(message))) {
                                RpcOutcome(withCancellable("sse:$sessionId", message.get("id")) { handleJsonRpc(message, "sse:$sessionId", session) })
                            }
                            if (outcome == null) {
                                jsonRpcRequestErrorOrNull(message, -32603, "Request timed out")
                            } else {
                                outcome.value
                            }
                        } catch (cancelled: RequestCancelledException) {
                            // notifications/cancelled: JSON-RPC forbids a response for a cancelled request
                            null
                        } catch (duplicate: DuplicateRequestException) {
                            jsonRpcRequestErrorOrNull(message, -32600, "Duplicate in-flight request id")
                        } catch (e: Throwable) {
                            // Throwable, not Exception: an Error (OOM while building a big result, ...)
                            // escaping this detached launch killed the whole process (the scope has a
                            // handler now, but the client would still get no JSON-RPC error)
                            if (e is CancellationException) throw e
                            Timber.e(e, "[MCP] Failed to process message for $sessionId")

                            // The HTTP layer already answered 202: without a JSON-RPC error the client
                            // waits on the SSE channel until its own timeout, with nothing to correlate
                            // (the /mcp endpoint answers -32603 in the same situation)
                            jsonRpcRequestErrorOrNull(
                                message,
                                -32603,
                                "Internal error (${e::class.java.simpleName})",
                            )
                        }
                    } finally {
                        admission.release()
                    }

                    if (response != null) {
                        enqueueSessionResponse(session, response, "sse:$sessionId")
                    }
                } finally {
                    if (currentJob != null) session.untrack(currentJob)
                    releasePendingSlots()
                }
            }

            job.invokeOnCompletion { releasePendingSlots() }
        } catch (t: Throwable) {
            // writeResponse(202) failed, or launch was rejected/cancelled before starting
            releasePendingSlots()
            throw t
        }
    }

    /**
     * Streamable HTTP endpoint (protocol 2025-06-18).
     *
     * One endpoint handles every JSON-RPC message. `initialize` opens a session and returns
     * it in the `Mcp-Session-Id` header; later requests may echo it (an unknown id is a 404,
     * as the spec requires). Responses are plain JSON here - the spec lets a server choose
     * JSON or an SSE stream for a POST, and JSON is what every client accepts.
     */
    private suspend fun handleMcpPost(request: HttpRequest, output: OutputStream) {
        if (!acceptsMcpResponse(request)) {
            writeJson(
                output,
                JsonObject().apply {
                    addProperty("error", "Not Acceptable: send Accept: application/json or text/event-stream")
                },
                status = "406 Not Acceptable",
            )
            return
        }

        // 2025-06-18 removed JSON-RPC batching from the protocol. Parsing an array as a
        // single object used to produce a confusing "invalid request"; say what happened.
        if (request.body.trimStart().startsWith("[")) {
            writeJson(
                output,
                errorResponse(null, -32600, "JSON-RPC batches are not supported by protocol $PROTOCOL_VERSION"),
                status = "400 Bad Request",
            )
            return
        }

        // Parsed at most once per request: admission and routing already share this result
        val parsedBody = request.parsedJson.value

        if (parsedBody.tooDeep) {
            writeJson(
                output,
                errorResponse(null, -32700, "JSON nesting too deep (max $MAX_JSON_DEPTH)"),
                status = "400 Bad Request",
            )
            return
        }

        val message = parsedBody.value

        if (message == null) {
            writeJson(
                output,
                errorResponse(null, -32700, "Parse error"),
                status = "400 Bad Request",
            )
            return
        }

        val method = message.stringOrNull("method")
        val isInitialize = method == METHOD_INITIALIZE

        // 2026-07-28 (stateless): every request names the revision it speaks, in params._meta
        // or in the Mcp-Protocol-Version header - both must agree when both are present. A
        // revision this server cannot speak is refused before anything runs (the spec's
        // UnsupportedProtocolVersionError) instead of silently answering in an older dialect.
        val metaProtocol = message.objOrNull("params")?.objOrNull("_meta")
            ?.stringOrNull(META_PROTOCOL_VERSION)
        val headerProtocol = request.headers[McpProtocol.HEADER_PROTOCOL_VERSION]?.takeIf { it.isNotBlank() }
        val requestedProtocol = metaProtocol ?: headerProtocol

        if (metaProtocol != null && headerProtocol != null && metaProtocol != headerProtocol) {
            writeJson(
                output,
                errorResponse(
                    message.get("id"),
                    -32602,
                    "Protocol version mismatch: params._meta says $metaProtocol, " +
                        "${McpProtocol.HEADER_PROTOCOL_VERSION} header says $headerProtocol",
                ),
                status = "400 Bad Request",
            )
            return
        }

        if (requestedProtocol != null && requestedProtocol !in SUPPORTED_PROTOCOL_VERSIONS) {
            writeJson(
                output,
                errorResponse(
                    message.get("id"),
                    -32602,
                    "Unsupported protocol version: $requestedProtocol " +
                        "(supported: ${SUPPORTED_PROTOCOL_VERSIONS.joinToString()})",
                ),
                status = "400 Bad Request",
            )
            return
        }

        val providedSession = request.headers[HEADER_SESSION_ID.lowercase(Locale.ROOT)]

        // A client that sends a session id we do not know must be told so, otherwise it keeps
        // retrying against a server that pretends everything is fine. Lookup + LRU touch is
        // one atomic operation inside findHttpSession.
        val existingHttpSession = if (!isInitialize && providedSession != null) {
            findHttpSession(providedSession) ?: run {
                writeJson(
                    output,
                    JsonObject().apply { addProperty("error", "Unknown session") },
                    status = "404 Not Found",
                )
                return
            }
        } else {
            null
        }

        var pushSession: McpSession? = existingHttpSession
        val newSessionId = if (isInitialize) {
            // Re-initializing on an existing session must not leave the old id in the map.
            // Bounded atomically: a client looping on initialize must not grow this map forever;
            // the least recently used sessions are closed and forgotten (next request -> 404).
            providedSession?.let { removeHttpSession(it) }
            val negotiated = negotiateProtocolVersion(
                message.objOrNull("params")?.stringOrNull("protocolVersion"),
            )
            val (id, session) = createHttpSession(negotiated)
            pushSession = session
            id
        } else {
            null
        }

        // In-flight requests are scoped by session: JSON-RPC ids are only unique per session, so
        // a global id map let another client's notifications/cancelled (or a same-id request)
        // abort this session's long tool call
        val sessionScope = pushSession?.let { "http:${it.id}" }
            ?: "http-anon:${request.peerHost}:${request.connectionId}"

        val hints = ToolHints()
        val response = try {
            val outcome = withTimeoutOrNull(toolTimeoutMs(rpcToolName(message))) {
                RpcOutcome(
                    withCancellable(sessionScope, message.get("id")) {
                        handleJsonRpc(
                            message,
                            sessionScope,
                            session = pushSession,
                            clientProtocolVersion = requestedProtocol ?: pushSession?.negotiatedProtocol,
                            hints = hints,
                        )
                    },
                )
            }
            if (outcome == null) {
                // A notification that ran past its timeout must not be answered with an
                // `id:null` error object (JSON-RPC forbids responding to notifications).
                jsonRpcRequestErrorOrNull(message, -32603, "Request timed out")
            } else {
                outcome.value
            }
        } catch (cancelled: RequestCancelledException) {
            // notifications/cancelled: JSON-RPC forbids a response for a cancelled request
            null
        } catch (duplicate: DuplicateRequestException) {
            // The same id is still running: answering -32600 tells the client that the first
            // request is alive instead of silently replacing it
            jsonRpcRequestErrorOrNull(message, -32600, "Duplicate in-flight request id")
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.e(e, "[MCP] /mcp error")
            // The exception text can contain absolute paths and SQL fragments; the class name
            // is enough for a client to tell "my request is wrong" from "the device failed"
            jsonRpcRequestErrorOrNull(
                message,
                -32603,
                "Internal error (${e::class.java.simpleName})",
            )
        }

        // If initialize failed or was cancelled, no client ever received this session id:
        // drop it now instead of letting it occupy a slot until LRU eviction.
        if (newSessionId != null && (response == null || response.get("result") == null)) {
            removeHttpSession(newSessionId)
        }

        val extraHeaders = if (newSessionId != null && response?.get("result") != null) {
            mapOf(HEADER_SESSION_ID to newSessionId)
        } else {
            emptyMap()
        }

        if (response == null) {
            writeResponse(output, "202 Accepted", CONTENT_TYPE_TEXT, ByteArray(0), extraHeaders)
        } else {
            writeJson(
                output,
                response,
                extraHeaders = extraHeaders,
                payloadHint = hints.payloadHint,
                contentBytesHint = hints.contentBytesHint,
            )
        }
    }

    /** Open SSE streams (`/sse`, `/logs`, `GET /mcp` push stream) for stream-slot admission. */
    private val activeStreams = java.util.concurrent.atomic.AtomicInteger()

    private fun handleMcpDelete(request: HttpRequest, output: OutputStream) {
        val sessionId = request.headers[HEADER_SESSION_ID.lowercase(Locale.ROOT)]

        // Streamable HTTP: DELETE on an unknown session is 404; a 204 would tell the client the
        // session was terminated normally, so a client with a stale id would never re-initialize
        if (sessionId == null || !removeHttpSession(sessionId)) {
            writeJson(
                output,
                JsonObject().apply { addProperty("error", "Unknown session") },
                status = "404 Not Found",
            )
            return
        }

        writeResponse(output, "204 No Content", CONTENT_TYPE_TEXT, ByteArray(0))
    }

    private fun acceptsMcpResponse(request: HttpRequest): Boolean {
        val accept = request.headers["accept"] ?: return true

        return accept.contains("application/json", ignoreCase = true) ||
            accept.contains("text/event-stream", ignoreCase = true) ||
            accept.contains("*/*")
    }

    private suspend fun handleJsonRpc(
        message: JsonObject,
        scope: String,
        session: McpSession? = null,
        clientProtocolVersion: String? = null,
        hints: ToolHints? = null,
    ): JsonObject? {
        val method = message.stringOrNull("method")
        val id = message.get("id")

        Timber.d("[MCP] JSON-RPC: method=%s", method)

        // JSON-RPC 2.0 allows a string, a number or null as id. An arbitrary JSON tree was
        // echoed back as-is, and Gson writes nested arrays recursively: one 1 MB deeply nested
        // id blew the stack with a StackOverflowError (an Error, not caught by Exception).
        if (id != null && !id.isJsonNull &&
            !(id.isJsonPrimitive && (id.asJsonPrimitive.isNumber || id.asJsonPrimitive.isString))
        ) {
            return errorResponse(null, -32600, "Invalid Request: id must be a string, number or null")
        }

        if (method == null) {
            return errorResponse(id, -32600, "Invalid Request")
        }

        // JSON-RPC 2.0 requires jsonrpc:"2.0". Only a *present but wrong* value is rejected: a
        // client that omits the field entirely keeps working exactly as it did.
        val jsonrpc = message.stringOrNull("jsonrpc")

        if (jsonrpc != null && jsonrpc != JSONRPC_VERSION) {
            return errorResponse(id, -32600, "Invalid Request: jsonrpc must be \"$JSONRPC_VERSION\"")
        }

        // Notifications never receive a response
        if (id == null || id.isJsonNull) {
            // notifications/cancelled is the one notification with a side effect: abort the
            // in-flight request it names so a long tool call frees its request permit now
            if (method == METHOD_NOTIFICATIONS_CANCELLED) {
                val requestId = message.objOrNull("params")?.get("requestId")
                requestKey(scope, requestId)?.let { key -> inFlightRequests.remove(key)?.cancel() }
            }

            return null
        }

        // params must be an object when present: silently reading non-object params as null made
        // e.g. `"params": "x"` answer "Missing resource uri" instead of "params must be an object"
        nonObjectParamsError(message)?.let { return errorResponse(id, -32602, it) }

        val response = when (method) {
            // 2026-07-28: there is no initialize handshake, so a client learns the supported
            // revisions, capabilities and server identity with this stateless RPC
            METHOD_SERVER_DISCOVER -> successResponse(id, serverDiscoverResult())
            METHOD_INITIALIZE -> successResponse(
                id,
                initializeResult(message.objOrNull("params")?.stringOrNull("protocolVersion")),
            )
            METHOD_PING -> successResponse(id, JsonObject())
            // Optional `params.detail` = names|brief|full (default full): the tool list is
            // polled, and the full schema payload is the biggest context block of this server
            METHOD_TOOLS_LIST -> successResponse(
                id,
                toolsListJson(message.objOrNull("params")?.stringOrNull("detail")),
            )
            METHOD_TOOLS_CALL -> handleToolsCall(id, message.objOrNull("params"), session, hints)
            METHOD_RESOURCES_LIST -> successResponse(id, resourcesListJson())
            METHOD_RESOURCES_READ -> {
                val params = message.objOrNull("params")
                val uri = params?.stringOrNull("uri")

                // Errors belong to the JSON-RPC envelope: embedding a full errorResponse inside
                // a success result produced a "success" without contents
                when {
                    uri.isNullOrEmpty() -> errorResponse(id, -32602, "Missing resource uri")

                    else -> readResource(uri)?.let { successResponse(id, it) }
                        ?: errorResponse(id, -32602, "Unknown resource: $uri")
                }
            }
            METHOD_RESOURCES_TEMPLATES_LIST ->
                successResponse(id, JsonObject().apply { add("resourceTemplates", JsonArray()) })
            METHOD_RESOURCES_SUBSCRIBE -> handleResourcesSubscribe(id, message.objOrNull("params"), session)
            METHOD_RESOURCES_UNSUBSCRIBE -> handleResourcesUnsubscribe(id, message.objOrNull("params"), session)
            METHOD_PROMPTS_LIST -> successResponse(id, promptsListJson())
            METHOD_PROMPTS_GET -> handlePromptsGet(id, message.objOrNull("params"))
            METHOD_COMPLETION_COMPLETE -> handleCompletionComplete(id, message.objOrNull("params"))
            METHOD_LOGGING_SET_LEVEL -> handleLoggingSetLevel(id, message.objOrNull("params"), session)
            METHOD_NOTIFICATIONS_INITIALIZED -> successResponse(id, JsonObject())
            else -> errorResponse(id, -32601, "Method not found: $method")
        }

        // 2026-07-28: a result carries the server identity in `_meta` - the stateless revision
        // has no initialize response to do it. Only for that revision, so an older client gets
        // byte-for-byte the payload it always got (and the cached tool/resource payloads are
        // never mutated, see withServerInfoMeta).
        return if (clientProtocolVersion == PROTOCOL_VERSION) withServerInfoMeta(response) else response
    }

    /**
     * Copy of [response] whose `result._meta` carries `io.modelcontextprotocol/serverInfo`.
     *
     * The result object is copied (shallow, entries only) because tools/list and resources/list
     * are cached JsonObject instances shared by every request.
     */
    private fun withServerInfoMeta(response: JsonObject): JsonObject {
        val resultElement = response.get("result") ?: return response

        if (!resultElement.isJsonObject) return response

        val result = resultElement.asJsonObject
        val meta = JsonObject()

        result.objOrNull("_meta")?.entrySet()?.forEach { (key, value) -> meta.add(key, value) }

        if (meta.has(META_SERVER_INFO)) return response

        meta.add(META_SERVER_INFO, serverInfoJson())

        val copiedResult = JsonObject()

        result.entrySet().forEach { (key, value) -> if (key != "_meta") copiedResult.add(key, value) }

        copiedResult.add("_meta", meta)

        val copied = JsonObject()

        response.entrySet().forEach { (key, value) ->
            if (key != "result") copied.add(key, value)
        }

        copied.add("result", copiedResult)

        return copied
    }

    /** `server/discover` result of the stateless 2026-07-28 revision. */
    private fun serverDiscoverResult(): JsonObject = JsonObject().apply {
        add("protocolVersions", JsonArray().apply { SUPPORTED_PROTOCOL_VERSIONS.forEach { add(it) } })
        add("capabilities", capabilitiesJson())
        add("serverInfo", serverInfoJson())
    }

    private fun serverInfoJson(): JsonObject = JsonObject().apply {
        addProperty("name", SERVER_NAME)
        addProperty("version", SERVER_VERSION)
    }

    private fun capabilitiesJson(): JsonObject = JsonObject().apply {
        add("tools", JsonObject().apply { addProperty("listChanged", false) })

        // Read-only views of the server state. They exist so a client can ask "what is
        // in the buffer / which filters are enabled" without spending a tool call or
        // putting that state into the model's context on every turn.
        add(
            "resources",
            JsonObject().apply {
                // `logfox://buffer` emits `notifications/resources/updated` to subscribers
                addProperty("subscribe", true)
                addProperty("listChanged", false)
            },
        )

        // Ready-made playbooks (crash triage, log investigation, APK audit): a client can
        // offer them as slash commands without burning a turn to figure out which tool calls
        // the task needs. The list is static, so there is no listChanged notification.
        add(
            "prompts",
            JsonObject().apply { addProperty("listChanged", false) },
        )

        // Prompt argument auto-completion (`completion/complete` with ref/prompt)
        add("completions", JsonObject())

        // `logging/setLevel` + `notifications/message` (per session, opt-in only)
        add("logging", JsonObject())
    }

    /** Distinguishes "finished with no response" (a notification) from "timed out". */
    private class RpcOutcome(val value: JsonObject?)

    /** Raised when notifications/cancelled aborted the request that is running now. */
    private class RequestCancelledException : Exception()

    /** Raised when a JSON-RPC id that is still in flight is sent again. */
    private class DuplicateRequestException : Exception()

    /** In-flight JSON-RPC requests by id, so notifications/cancelled can find and cancel one. */
    private val inFlightRequests = ConcurrentHashMap<String, Job>()

    private fun requestKey(scope: String, id: JsonElement?): String? {
        if (id == null || id.isJsonNull || !id.isJsonPrimitive) return null

        val primitive = id.asJsonPrimitive
        // 1 (number) and "1" (string) are different JSON-RPC ids
        val kind = when {
            primitive.isNumber -> "n"
            primitive.isString -> "s"
            else -> return null
        }

        val raw = runCatching { primitive.asString }.getOrNull() ?: return null

        // Bounded: a huge id used to build an equally huge map key
        if (raw.length > MAX_REQUEST_ID_CHARS) return null

        return scope + "\u0000" + kind + ":" + raw
    }

    private suspend fun <T> withCancellable(scope: String, id: JsonElement?, block: suspend () -> T): T {
        val key = requestKey(scope, id) ?: return block()

        return coroutineScope {
            // The map points at a Job of our own, which is the parent of the work. Two things
            // follow: notifications/cancelled still reaches the running work through it, and a
            // duplicate id is rejected before any work starts - putting the deferred in
            // unconditionally let the second request overwrite (and orphan) the first one, so
            // neither could be cancelled and the wrong entry was removed afterwards.
            val slot = Job(coroutineContext[Job])

            if (inFlightRequests.putIfAbsent(key, slot) != null) {
                slot.cancel()

                throw DuplicateRequestException()
            }

            slot.invokeOnCompletion { inFlightRequests.remove(key, slot) }

            val deferred = async(slot) { block() }

            try {
                deferred.await()
            } catch (cancellation: CancellationException) {
                // Parent cancelled (timeout / server stop) -> propagate as-is. The caller is
                // still alive, so the deferred was cancelled by notifications/cancelled.
                currentCoroutineContext().ensureActive()

                throw RequestCancelledException()
            } finally {
                // The slot is a child Job of this coroutineScope: a Job() stays Active until it
                // is completed, so without this the scope never returned after a successful
                // await and every id-carrying RPC hung until the request timeout. Completing it
                // also fires invokeOnCompletion and removes the map entry.
                slot.complete()
            }
        }
    }

    private fun initializeResult(requestedVersion: String? = null): JsonObject = JsonObject().apply {
        addProperty("protocolVersion", negotiateProtocolVersion(requestedVersion))

        add("capabilities", capabilitiesJson())

        add("serverInfo", serverInfoJson())

        addProperty(
            "instructions",
            "Tools are merged by domain with an `action` argument. Use logs(action=read|search|clear) " +
                "for live logcat, log_stats(action=summary|timeline|search) for statistics, " +
                "export_logs(action=export|stored) for exports and stored crash/recording logs, " +
                "crashes for crash records and diagnosis, apk/dex for APK analysis, " +
                "network for DNS/HTTP captures, server(action=info|diagnostics) for server state, " +
                "notes, query, pcap, process_info, activity_chain, ui_dump and virtual_display.",
        )
    }

    /**
     * `tools/call`: validates the envelope before anything runs.
     *
     * An unknown tool and a non-object `arguments` value are protocol errors (-32602) in the MCP
     * specification - the tool never ran. Answering them with a tool *result* (`isError: true`)
     * left a client unable to tell "my call was malformed" from "the tool failed": the first
     * needs a fix on its side, the second is data. The message still lists the available tools.
     */
    private suspend fun handleToolsCall(
        id: JsonElement,
        params: JsonObject?,
        session: McpSession? = null,
        hints: ToolHints? = null,
    ): JsonObject {
        val name = params?.stringOrNull("name")

        if (name.isNullOrEmpty()) {
            return errorResponse(id, -32602, "Invalid params: missing tool name")
        }

        if (!tools.containsKey(name)) {
            return errorResponse(id, -32602, "Unknown tool: $name (available: ${tools.keys.joinToString()})")
        }

        nonObjectArgumentsError(params)?.let { return errorResponse(id, -32602, it) }

        // Optional opt-in: `_meta.omit_text = true` drops the duplicated `content[].text` when
        // the same rows are already in `structuredContent`. Both copies used to be sent on every
        // read/search/stat call, doubling response bytes and the client's context; clients that
        // only read `content[].text` keep the default (full text) unchanged.
        val omitText = params
            .get("_meta")
            ?.takeIf { it.isJsonObject }
            ?.asJsonObject
            ?.get("omit_text")
            ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }
            ?.asBoolean == true

        val startedAtMs = SystemClock.elapsedRealtime()
        val envelope = callTool(params, omitText)
        val durationMs = SystemClock.elapsedRealtime() - startedAtMs
        hints?.let {
            it.payloadHint = envelope.payloadHint
            it.contentBytesHint = envelope.contentBytesHint
        }
        val response = successResponse(id, envelope.json)

        // MCP progress: a client that sent `_meta.progressToken` gets a notification carrying it
        // on the session's SSE stream before the result. A single long tool call runs to
        // completion, so there is one notification (progress 1 of 1) - enough for clients that
        // enable progress display / reset their timeout on it. Sessions without a queue (plain
        // POST /mcp) have no push channel, so nothing is sent there.
        if (session != null) {
            val token = params
                .get("_meta")
                ?.takeIf { it.isJsonObject }
                ?.asJsonObject
                ?.get("progressToken")
                ?.takeIf {
                    it.isJsonPrimitive &&
                        (it.asJsonPrimitive.isString || it.asJsonPrimitive.isNumber)
                }

            if (token != null) {
                val notification = JsonObject().apply {
                    addProperty("jsonrpc", JSONRPC_VERSION)
                    addProperty("method", "notifications/progress")
                    add("params", JsonObject().apply {
                        add("progressToken", token)
                        addProperty("progress", 1)
                        addProperty("total", 1)
                    })
                }

                try {
                    enqueueSessionResponse(session, notification, "progress:${session.id}")
                } catch (e: Throwable) {
                    if (e is CancellationException) throw e
                    Timber.w(e, "[MCP] Failed to enqueue progress notification")
                }
            }
        }

        // MCP protocol logging: only sessions that explicitly opted in with logging/setLevel.
        // Errors go out at `warning`, routine calls at `info`, both filtered by session.logLevel.
        if (session != null) {
            val configured = session.logLevel
            val messageLevel = if (envelope.json.get("isError")?.let { it.isJsonPrimitive && it.asBoolean } == true) {
                "warning"
            } else {
                "info"
            }

            if (shouldSendMcpLog(configured, messageLevel)) {
                val logNotification = loggingNotificationJson(
                    messageLevel,
                    "logfox.mcp.tools",
                    JsonObject().apply {
                        addProperty("tool", name)
                        addProperty("durationMs", durationMs)
                        addProperty("isError", messageLevel == "warning")
                    },
                )

                try {
                    enqueueSessionResponse(session, logNotification, "log:${session.id}")
                } catch (e: Throwable) {
                    if (e is CancellationException) throw e
                    Timber.w(e, "[MCP] Failed to enqueue log notification")
                }
            }
        }

        return response
    }

    private suspend fun callTool(params: JsonObject?, omitText: Boolean = false): ToolEnvelope {
        val name = params?.stringOrNull("name").orEmpty()
        val tool = tools[name]

        if (tool == null) {
            // handleToolsCall already answered -32602 for an unknown tool; this is the safety
            // net for a direct callTool (a resource resolving a tool by name)
            return ToolEnvelope(toolErrorJson("Unknown tool: $name (available: ${tools.keys.joinToString()})"))
        }

        val arguments = params?.objOrNull("arguments") ?: JsonObject()

        val result = try {
            tool.call(arguments)
        } catch (invalid: IllegalArgumentException) {
            // Unified parameter-error contract (previously only honoured by the tools that
            // remembered their own try/catch): tools like `logs` / `log_timeline` throw
            // IllegalArgumentException for a bad level, from_ms > to_ms or a bad span_ms, and
            // those escaped to the outer handler as `-32603 Internal error (IllegalArgumentException)`
            // plus a scary ERROR log line. Return the field-naming message as a normal tool
            // error (isError=true) just like ReadLogsTool / ExportLogsTool already do.
            // The message comes from our own strict* / LogQuerySpec validators and is written
            // for the caller, never an internal stack trace or file path.
            ToolResult.Error(invalid.message ?: "Invalid argument", badRequest = true)
        }

        afterToolCallResourceCaches(name, arguments, result)

        return toolResultJson(result, tool.outputSchema, omitText)
    }

    private val resourcesListCache: JsonObject by lazy { buildResourcesListJson() }

    private fun resourcesListJson(): JsonObject = resourcesListCache

    private val promptsListCache: JsonObject by lazy { promptsListJson(McpPrompts.ALL) }

    private fun promptsListJson(): JsonObject = promptsListCache

    /**
     * `prompts/get`: renders the named prompt with the caller's arguments.
     *
     * Unknown prompt names and missing required arguments are -32602 (invalid params), the
     * error class MCP clients map to a user-visible "bad request", not a server fault.
     */
    private fun handlePromptsGet(id: JsonElement?, params: JsonObject?): JsonObject {
        nonObjectArgumentsError(params)?.let { return errorResponse(id, -32602, it) }

        val name = params?.stringOrNull("name").orEmpty()
        val prompt = McpPrompts.ALL.firstOrNull { it.name == name }

        if (prompt == null) {
            return errorResponse(
                id,
                -32602,
                "Unknown prompt: $name (available: ${McpPrompts.ALL.joinToString { it.name }})",
            )
        }

        val argumentsObject = params?.objOrNull("arguments")
        val missing = firstMissingPromptArgument(prompt, argumentsObject)

        if (missing != null) {
            return errorResponse(id, -32602, "Missing required argument: $missing")
        }

        val arguments = resolvedPromptArguments(prompt, argumentsObject)

        return successResponse(id, promptGetJson(prompt, arguments))
    }

    /** `completion/complete`: prompt argument suggestions (see [evaluateCompletionComplete]). */
    private val toolCompletionSchemas: Map<String, JsonObject> by lazy {
        tools.mapValues { (_, tool) -> tool.inputSchema }
    }

    private fun handleCompletionComplete(id: JsonElement?, params: JsonObject?): JsonObject {
        val result = evaluateCompletionComplete(
            params,
            McpPrompts.ALL,
            RESOURCES.map { it.uri },
            toolCompletionSchemas,
        )

        result.error?.let { return errorResponse(id, -32602, it) }

        return successResponse(id, completionResultJson(result))
    }

    private fun handleLoggingSetLevel(
        id: JsonElement?,
        params: JsonObject?,
        session: McpSession?,
    ): JsonObject {
        loggingSetLevelError(params)?.let { return errorResponse(id, -32602, it) }

        if (session == null) {
            return errorResponse(
                id,
                SESSION_REQUIRED_ERROR_CODE,
                LOGGING_SESSION_REQUIRED_MESSAGE,
            )
        }

        session.logLevel = params?.stringOrNull("level")

        return successResponse(id, JsonObject())
    }

    private fun buildResourcesListJson(): JsonObject = JsonObject().apply {
        add(
            "resources",
            JsonArray().apply {
                RESOURCES.forEach { resource ->
                    add(
                        JsonObject().apply {
                            addProperty("uri", resource.uri)
                            addProperty("name", resource.name)
                            addProperty("description", resource.description)
                            addProperty("mimeType", CONTENT_TYPE_JSON_MIME)
                        },
                    )
                }
            },
        )
    }

    /**
     * `resources/read`. The payloads are produced by calling the tool that already owns the
     * data and reusing its `structuredContent`, so a resource never drifts from a tool and the
     * server keeps exactly one implementation of "what is the buffer / which filters are on".
     */
    private suspend fun readResource(uri: String): JsonObject? {
        // The `text` of a resource is a JSON *document inside a JSON string*, so it has to be
        // serialised once; the cached resources hand out the document they serialised when
        // their cache entry was built, instead of re-serialising the same tree on every poll
        val text = when (uri) {
            RESOURCE_STATUS -> cachedServerInfoResourceText()
            RESOURCE_BUFFER -> bufferStateJson()?.let { gson.toJson(it) }
            RESOURCE_VIRTUAL_DISPLAY -> gson.toJson(virtualDisplayJson())
            // A polled resource used to hit the database on every read; the listing changes
            // only when a tool writes, so a short cache costs nothing visible
            RESOURCE_NOTES -> cachedNotesResourceText()
            else -> null
        } ?: return null

        return JsonObject().apply {
            add(
                "contents",
                JsonArray().apply {
                    add(
                        JsonObject().apply {
                            addProperty("uri", uri)
                            addProperty("mimeType", CONTENT_TYPE_JSON_MIME)
                            addProperty("text", text)
                        },
                    )
                },
            )
        }
    }

    private suspend fun toolStructured(
        name: String,
        arguments: JsonObject = JsonObject(),
    ): JsonElement? {
        val tool = tools[name] ?: return null

        return when (val result = tool.call(arguments)) {
            is ToolResult.Value -> result.structured
                ?: result.content.firstOrNull()?.text?.let { text ->
                    runCatching { JsonParser.parseString(text) }.getOrNull()
                }

            is ToolResult.Error -> JsonObject().apply { addProperty("error", result.message) }
        }
    }

    /**
     * `resources/subscribe`: registers the session for `notifications/resources/updated`
     * pushes. Supported URIs: `logfox://buffer` (buffer changes), `logfox://notes` (a note
     * write succeeded) and `logfox://virtual_display` (a virtual_display tool call succeeded).
     * Anything else would promise pushes that never come and is rejected with -32602.
     */
    private fun handleResourcesSubscribe(
        id: JsonElement?,
        params: JsonObject?,
        session: McpSession?,
    ): JsonObject {
        val uri = params?.stringOrNull("uri")

        return when {
            uri.isNullOrEmpty() -> errorResponse(id, -32602, "Missing resource uri")

            // Sessionless request (stateless /mcp without session header): the method exists,
            // so -32601 ("Method not found") would be wrong; -32602 names what is missing.
            session == null -> errorResponse(
                id,
                SESSION_REQUIRED_ERROR_CODE,
                SUBSCRIBE_SESSION_REQUIRED_MESSAGE,
            )

            !isSubscribableResourceUri(uri) -> errorResponse(
                id,
                -32602,
                "Resource does not emit updates: subscribable URIs are $SUBSCRIBABLE_URIS_DESCRIPTION",
            )

            else -> {
                session.subscribedResources.add(uri)

                successResponse(id, JsonObject())
            }
        }
    }

    /** `resources/unsubscribe`: idempotent — removing an absent uri still succeeds. */
    private fun handleResourcesUnsubscribe(
        id: JsonElement?,
        params: JsonObject?,
        session: McpSession?,
    ): JsonObject {
        val uri = params?.stringOrNull("uri")

        return when {
            uri.isNullOrEmpty() -> errorResponse(id, -32602, "Missing resource uri")

            session == null -> errorResponse(
                id,
                SESSION_REQUIRED_ERROR_CODE,
                UNSUBSCRIBE_SESSION_REQUIRED_MESSAGE,
            )

            else -> {
                session.subscribedResources.remove(uri)

                successResponse(id, JsonObject())
            }
        }
    }

    /**
     * One collector per server: every buffer revision pushes a
     * `notifications/resources/updated` to each subscribed session through the same bounded
     * queue the JSON-RPC responses use, so a client that stopped reading back-pressures and
     * gets the notification dropped by the existing budget instead of leaking memory.
     *
     * Throttled: logcat batches can land many times per second and a notification only says
     * "re-read the resource", so at most one push per [RESOURCE_UPDATE_MIN_INTERVAL_MS] is
     * sent and the rest are conflated — the subscriber always ends up with the latest state
     * on the next read.
     */
    /**
     * Invalidates resource caches after a successful tool call and pushes
     * `notifications/resources/updated` to sessions subscribed to the affected resource.
     *
     * - `notes`: only mutating actions (`create`/`update`/`delete`) invalidate - previously
     *   every read (`get`/`list`) dropped the cache too, defeating the 2 s window entirely.
     *   Failed calls never invalidate (nothing on disk changed).
     * - `virtual_display`: every successful call invalidates `virtualDisplayCache` so an
     *   agent that ran `start`/`stop` and immediately read `logfox://virtual_display` no longer
     *   gets the stale pre-start `running` state for the rest of the 2 s TTL.
     */
    private suspend fun afterToolCallResourceCaches(
        toolName: String,
        arguments: JsonObject,
        result: ToolResult,
    ) {
        if (result !is ToolResult.Value) return

        when (toolName) {
            TOOL_NOTES -> if (isNotesMutationArguments(arguments)) {
                notesResourceCache = null
                notifyResourceSubscribers(RESOURCE_NOTES)
            }

            TOOL_VIRTUAL_DISPLAY -> {
                virtualDisplayCache = null
                notifyResourceSubscribers(RESOURCE_VIRTUAL_DISPLAY)
            }
        }
    }

    /** Pushes `notifications/resources/updated` for [uri] to every session subscribed to it. */
    private suspend fun notifyResourceSubscribers(uri: String) {
        for (session in sessions.values.toList() + httpSessionList()) {
            if (uri in session.subscribedResources) {
                try {
                    enqueueSessionResponse(
                        session,
                        resourceUpdatedNotification(uri),
                        "resource update $uri",
                    )
                } catch (e: Throwable) {
                    if (e is CancellationException) throw e
                    Timber.d(e, "[MCP] Failed to push resource update for %s", uri)
                }
            }
        }
    }

    private fun launchResourceUpdateWatcher() {
        scope.launch {
            var lastSentAt = 0L

            try {
                getLogsFlowUseCase()
                    .conflate()
                    .collect {
                        val now = SystemClock.elapsedRealtime()

                        if (now - lastSentAt < RESOURCE_UPDATE_MIN_INTERVAL_MS) return@collect

                        lastSentAt = now

                        notifyResourceSubscribers(RESOURCE_BUFFER)
                    }
            } catch (throwable: Throwable) {
                if (throwable is CancellationException) throw throwable

                Timber.d(throwable, "[MCP] Resource update watcher stopped")
            }
        }
    }

    /**
     * The buffer window without copying it: the flow's current value already is the shared
     * immutable snapshot, so this is O(1) and gives a polling client its next `since_id`.
     */
    @Volatile
    private var virtualDisplayCache: Pair<Long, JsonObject>? = null

    /**
     * `logfox://virtual_display`: whether the hidden display is running, and on which id.
     *
     * Cached for the same short window as the notes resource: a polling client used to cause
     * one privileged `cat` per read whenever no host was running.
     */
    private suspend fun virtualDisplayJson(): JsonObject {
        val now = SystemClock.elapsedRealtime()
        val logRecording = virtualDisplayLogRecorder.state.value == VirtualDisplayLogRecordingState.RECORDING

        // The cache is consulted *before* anything expensive. It used to be checked after
        // `runningDisplayId()` and `logWindowOnDisplay()`, i.e. after two privileged shell
        // probes: a client polling the resource every 2 s paid for both on every read even
        // though the answer was already cached. The recording state is process-local and free,
        // so a start/stop is still visible immediately.
        virtualDisplayCache?.let { (at, value) ->
            val cachedRecording = runCatching { value.get("log_recording")?.asBoolean }.getOrNull()

            if (now - at < RESOURCE_CACHE_MS && cachedRecording == logRecording) return value
        }

        val displayId = runCatchingCancellable { virtualDisplayUseCase.runningDisplayId() }.getOrNull()

        // Real state: the process-local flag is false after a restart while the window is still
        // on the display, and true for a window that was killed from outside. Nothing running
        // means nothing to show.
        val windowVisible = displayId != null &&
            runCatchingCancellable { virtualDisplayUseCase.logWindowOnDisplay() }.getOrDefault(false)

        val size = if (displayId != null) {
            runCatchingCancellable { virtualDisplayUseCase.runningDisplaySize() }.getOrNull()
        } else {
            null
        }

        val json = JsonObject().apply {
            addProperty("running", displayId != null)
            displayId?.let { addProperty("display_id", it) }
            size?.let { addProperty("size", it) }
            addProperty("log_window", displayId != null && windowVisible)
            addProperty("log_recording", logRecording)
        }

        virtualDisplayCache = now to json

        return json
    }

    private suspend fun bufferStateJson(): JsonObject? {
        val lines = getLogsFlowUseCase().firstOrNull() ?: return null

        return JsonObject().apply {
            addProperty("size", lines.size)

            if (lines.isNotEmpty()) {
                addProperty("first_id", lines.first().id)
                addProperty("last_id", lines.last().id)
            }
        }
    }

    /**
     * Lines currently buffered, for `/health`.
     *
     * Bounded: the flow is not a state holder, so a stalled upstream must not make a health
     * check hang. An unknown count (-1) is more useful than a hung endpoint.
     */
    private suspend fun bufferedLineCount(): Int =
        withTimeoutOrNull(HEALTH_BUFFER_LOOKUP_MS) {
            getLogsFlowUseCase().firstOrNull()?.size
        } ?: -1

    /**
     * The one /health payload: also served as `structuredContent` by the `server_diagnostics`
     * tool (through [McpRuntimeStats]), so there is a single definition of "what the server is
     * doing".
     *
     * Every field is either an atomic counter or a JVM counter: no PSS/procfs read, no GC
     * trigger, no allocation beyond the JSON itself. /health is polled at 1 Hz by several
     * clients, and a "cheap metrics endpoint" that costs 5 ms of file I/O per poll is not cheap.
     */
    private suspend fun metricsJson(): JsonObject = JsonObject().apply {
        addProperty("status", if (running.get()) "ok" else "stopped")
        addProperty("server", SERVER_NAME)
        addProperty("version", SERVER_VERSION)
        addProperty("port", port)
        addProperty("tools", tools.size)
        addProperty("protocol_version", PROTOCOL_VERSION)

        // Lets a client (or the user) tell whether the server is actually being
        // exercised, and whether responses are getting slow
        addProperty("requests", requestsServed.get())
        addProperty("connections", connectionsServed.get())
        addProperty("active_connections", activeClients.size)

        val timed = timedResponses.get()
        addProperty(
            "avg_response_ms",
            if (timed == 0L) 0L else responseNanos.get() / timed / 1_000_000,
        )
        // Time spent waiting for an execution slot: the difference between
        // "queued" and "busy scanning"
        val waits = queueWaits.get()
        addProperty("avg_queue_ms", if (waits == 0L) 0L else queueNanos.get() / waits / 1_000_000)
        addProperty("active_requests", activeRequests.get())
        addProperty("long_polls_active", MAX_CONCURRENT_LONG_POLLS - longPollSemaphore.availablePermits)
        // One look at /health is enough to tell "queued" from "busy scanning"
        addProperty("active_streams", activeStreams.get())
        addProperty("free_request_slots", requestSemaphore.availablePermits)
        addProperty("free_client_slots", clientSemaphore.availablePermits)

        // How much of the server's own IO budget is in use: the accept loop, every connection
        // and every tool run on this dispatcher, so its parallelism is the real ceiling
        addProperty("io_parallelism", IO_PARALLELISM)
        addProperty("work_parallelism", IO_PARALLELISM)
        // Blocking socket reads have their own budget now (see ioDispatcher): 8 idle keep-alive
        // sockets can no longer take every work thread
        addProperty("connection_parallelism", CONNECTION_PARALLELISM)
        // Admitted requests that are waiting for a work thread: >0 means the work budget is the
        // bottleneck (the old counter could not tell "queued for a permit" from "queued for a
        // thread", because both were the same 8 threads)
        addProperty(
            "queued_requests",
            (MAX_CONCURRENT_REQUESTS - requestSemaphore.availablePermits - activeRequests.get())
                .coerceAtLeast(0),
        )
        addProperty("threads", Thread.activeCount())

        addProperty("sse_sessions", sessions.size)
        addProperty("http_sessions", synchronized(httpSessionLock) { httpSessions.size })

        // Failures, so "is the server healthy" is answerable without reading logcat
        addProperty("errors", errorResponses.get())
        addProperty("write_timeouts", writeTimeouts.get())
        addProperty("stream_stalls", streamStalls.get())
        addProperty("rejected_busy", rejectedBusy.get())
        addProperty("rejected_streams", rejectedStreams.get())

        // A silent drop used to be the only symptom of a slow /logs client or a slow SSE reader
        addProperty("logs_stream_dropped", logsStreamDropped.get())
        addProperty("session_queue_rejects", sessionQueueRejects.get())

        // Malformed frames the connection layer answered itself (400/408/431/505): a climbing
        // number here means a broken client, a port scanner or a smuggling attempt - none of
        // which ever reached a tool
        addProperty("rejected_malformed", requestRejects.get())

        // Transport capabilities a client can rely on without probing for them
        addProperty("gzip", true)
        addProperty("gzip_min_bytes", GZIP_MIN_BYTES)
        addProperty("sse_last_event_id", true)

        addProperty("uptime_s", (SystemClock.elapsedRealtime() - startedAtMs) / 1_000)
        addProperty("buffer_lines", bufferedLineCount())

        // JVM heap, not RSS: total/free/max are three field reads, while an RSS number needs a
        // /proc/self/statm read (and Debug.MemoryInfo collects a full PSS sample)
        val runtime = Runtime.getRuntime()
        val totalBytes = runtime.totalMemory()
        val freeBytes = runtime.freeMemory()
        val maxBytes = runtime.maxMemory()

        addProperty("heap_used_kb", (totalBytes - freeBytes) / 1024)
        addProperty("heap_total_kb", totalBytes / 1024)
        addProperty("heap_max_kb", maxBytes / 1024)
    }

    /**
     * `(when, serialised document)` of the last notes listing.
     *
     * The cache holds the JSON text instead of the tree: `resources/read` embeds that document
     * as a string, so a cache hit used to re-serialise the whole (multi-hundred KB) notes
     * payload on every poll just to throw the result away a moment later.
     */
    @Volatile
    private var notesResourceCache: Pair<Long, String?>? = null

    @Volatile
    private var serverInfoResourceCache: Pair<Long, String>? = null

    /**
     * `logfox://status` polls the buffer count and the enabled filters (a DB query each); a
     * client polling every second paid for that every read. Same short window as the notes.
     */
    private suspend fun cachedServerInfoResourceText(): String {
        val now = SystemClock.elapsedRealtime()

        serverInfoResourceCache?.let { (at, text) ->
            if (now - at < RESOURCE_CACHE_MS) return text
        }

        // `server_info` reads the buffer count and every enabled filter from the database and
        // used to have no bound at all: a stuck query hung the resource read (and its request
        // permit) forever. A timed-out read is not cached.
        val value = withTimeoutOrNull(SERVER_INFO_LOOKUP_MS) { toolStructured(TOOL_SERVER_INFO) }
            ?: return gson.toJson(JsonObject().apply { addProperty("error", "server_info timed out") })

        val text = gson.toJson(value)

        serverInfoResourceCache = now to text

        return text
    }

    private suspend fun cachedNotesResourceText(): String? {
        val now = SystemClock.elapsedRealtime()

        notesResourceCache?.let { (at, text) ->
            if (now - at < RESOURCE_CACHE_MS) return text
        }

        val value = toolStructured(
            TOOL_NOTES,
            JsonObject().apply {
                addProperty("action", "list")
                // The notes tool reads `count` - passing `limit` silently fell back to the
                // default (50 notes) instead of the 20 this resource promises
                addProperty("count", NOTES_RESOURCE_LIMIT)
                // A resource read answers "what is there", so one line per note is enough
                addProperty("preview_length", NOTES_RESOURCE_PREVIEW)
            },
        )

        val text = value?.let { gson.toJson(it) }

        notesResourceCache = now to text

        return text
    }

    /**
     * The MCP tool result envelope: `content` blocks plus `structuredContent`.
     *
     * [outputSchema] is the tool's declared `outputSchema`. When the machine-readable payload no
     * longer fits the response budget, a client that was promised one gets its skeleton
     * (`required` fields with empty values + `truncated: true`) instead of nothing at all -
     * protocol 2025-06-18 says a tool that declares `outputSchema` returns `structuredContent`.
     * Only when even that does not fit the answer becomes `isError`.
     */
    private suspend fun toolResultJson(
        result: ToolResult,
        outputSchema: JsonObject? = null,
        omitText: Boolean = false,
    ): ToolEnvelope =
        when (result) {
            is ToolResult.Value -> {
                // Structured-first budget reservation: fitStructured decides Full vs schema
                // skeleton against the response budget first, then blocksJson gets whatever
                // budget remains after reserving exact structured bytes + envelope overhead.
                // Text-first budgeting used to eat all MAX_CONTENT_BYTES and Drop structuredContent
                // even on tools whose outputSchema promised it. Each structured payload is still
                // measured only once (structuredBytes inside fitStructured).
                val fit = fitStructured(result.structured, MAX_CONTENT_BYTES, outputSchema)

                if (fit is StructuredFit.Fail) {
                    return ToolEnvelope(
                        toolErrorJson(
                            "The result does not fit the $MAX_CONTENT_BYTES byte response budget; " +
                                "narrow the query (count, limit, since_id, ...)",
                        ),
                    )
                }

                val fitBytes = when (fit) {
                    is StructuredFit.Full -> fit.bytes
                    is StructuredFit.Skeleton -> fit.bytes
                    StructuredFit.Drop -> 0
                    StructuredFit.Fail -> 0
                }
                val textBudget = (MAX_CONTENT_BYTES - STRUCTURED_ENVELOPE_OVERHEAD_BYTES - fitBytes).coerceAtLeast(0)

                // Opt-in (`_meta.omit_text`): the caller asked for structured data only, and
                // structuredContent is present, so the text copy is replaced by a one-block note
                // instead of repeating the same rows. Decided BEFORE the blocks are built: they
                // used to be measured (a full escape walk over up to 512 KB of text) and then
                // thrown away by the note.
                val structuredPresent = fit is StructuredFit.Full || fit is StructuredFit.Skeleton
                val omitting = omitText && structuredPresent
                val blocks = if (omitting) null else blocksJson(result.content, textBudget)

                val envelope = JsonObject()

                if (blocks != null) {
                    envelope.add("content", blocks.content)
                }

                when (fit) {
                    is StructuredFit.Full -> envelope.add("structuredContent", fit.value)
                    is StructuredFit.Skeleton -> envelope.add("structuredContent", fit.value)
                    StructuredFit.Drop -> Unit
                    StructuredFit.Fail -> Unit // handled above
                }

                if (omitting) {
                    val blockCount = result.content.size
                    val note = JsonObject().apply {
                        addProperty("type", ContentBlock.TYPE_TEXT)
                        addProperty(
                            "text",
                            "$blockCount text block(s) omitted (omit_text=true); " +
                                "the data is in structuredContent",
                        )
                    }

                    envelope.add("content", JsonArray().apply { add(note) })
                }

                ToolEnvelope(
                    json = envelope,
                    payloadHint = fitBytes,
                    contentBytesHint = blocks?.usedBytes ?: 0,
                )
            }

            is ToolResult.Error -> ToolEnvelope(toolErrorJson(result.message))
        }

    /** What is left of the machine-readable payload after the response budget was applied. */
    private sealed interface StructuredFit {
        /**
         * Fits: send it as it is. [bytes] is its exact serialised size - measured once to reach
         * this decision and reused as the pre-size of the response buffer instead of being
         * measured and then serialised again.
         */
        class Full(val value: JsonElement, val bytes: Int) : StructuredFit

        /** Too big, but the tool declares an outputSchema: send its skeleton ([bytes] = exact UTF-8 size). */
        class Skeleton(val value: JsonElement, val bytes: Int) : StructuredFit

        /** Too big and no schema was declared: drop it (the text block carries the same JSON). */
        object Drop : StructuredFit

        /** Too big, a schema was declared, and not even the skeleton fits: answer isError. */
        object Fail : StructuredFit
    }

    private fun fitStructured(
        structured: JsonElement?,
        remaining: Int,
        outputSchema: JsonObject?,
    ): StructuredFit {
        if (structured == null || structured.isJsonNull) return StructuredFit.Drop

        // `remaining` is the response budget offered to structuredContent (the caller reserves
        // structured bytes first and hands the rest to blocksJson). Subtract envelope room once
        // here so Full never claims more than `remaining - STRUCTURED_ENVELOPE_OVERHEAD_BYTES`.
        val budget = (remaining - STRUCTURED_ENVELOPE_OVERHEAD_BYTES).coerceAtLeast(0)

        if (budget > 0) {
            // One traversal, two uses: the size decides the fit and then sizes the buffer the
            // answer is written into (see [writeJson])
            val bytes = structuredBytes(structured, budget)

            if (bytes <= budget) return StructuredFit.Full(structured, bytes)
        }

        if (outputSchema == null || budget <= 0) {
            Log.w(TAG, "Dropping structuredContent: no room left in the $MAX_CONTENT_BYTES byte budget")

            return StructuredFit.Drop
        }

        val skeleton = structuredSkeleton(outputSchema)
        val skeletonLimit = minOf(budget, MAX_STRUCTURED_SKELETON_BYTES)
        val skeletonBytes = structuredBytes(skeleton, skeletonLimit)

        if (skeletonBytes > skeletonLimit) {
            Log.w(TAG, "structuredContent over budget and the skeleton does not fit either")

            return StructuredFit.Fail
        }

        Log.w(TAG, "structuredContent over budget: sending the schema skeleton (truncated=true)")

        return StructuredFit.Skeleton(skeleton, skeletonBytes)
    }

    /**
     * A minimal payload that still satisfies a tool's `outputSchema`: every `required` property
     * with an empty value of its declared type, plus `truncated: true`.
     */
    private fun structuredSkeleton(outputSchema: JsonObject): JsonObject {
        val skeleton = JsonObject()
        val properties = outputSchema.objOrNull("properties")

        outputSchema.jsonArrayOrNull("required")?.forEach { element ->
            val name = runCatching { element.asString }.getOrNull() ?: return@forEach

            if (name == STRUCTURED_TRUNCATED_FIELD) return@forEach

            skeleton.add(
                name,
                when (properties?.objOrNull(name)?.stringOrNull("type")) {
                    "integer", "number" -> JsonPrimitive(0)
                    "boolean" -> JsonPrimitive(false)
                    "array" -> JsonArray()
                    "object" -> JsonObject()
                    else -> JsonPrimitive("")
                },
            )
        }

        skeleton.addProperty(STRUCTURED_TRUNCATED_FIELD, true)

        return skeleton
    }

    private fun toolErrorJson(message: String): JsonObject = JsonObject().apply {
        add(
            "content",
            JsonArray().apply {
                add(
                    JsonObject().apply {
                        addProperty("type", ContentBlock.TYPE_TEXT)
                        addProperty("text", message)
                    },
                )
            },
        )

        addProperty("isError", true)
    }

    /**
     * The serialised size of [structured] in UTF-8 bytes, or `limit + 1` once it is known that
     * it does not fit [limit].
     *
     * Measuring used to call toString() - a full serialization into a temporary String that
     * writeJson then repeated. The counting writer measures without building the text, and it
     * now also stops Gson's traversal the moment the budget is over: an oversized payload (a
     * whole-buffer dump of several MB) was walked to its very end just to be thrown away and
     * replaced by its skeleton.
     */
    private fun structuredBytes(structured: JsonElement, limit: Int): Int {
        val counter = CountingWriter(limit)

        return try {
            gson.toJson(structured, counter)

            if (counter.bytes > Int.MAX_VALUE) Int.MAX_VALUE else counter.bytes.toInt()
        } catch (over: BudgetExceededSignal) {
            // The answer is "does not fit", which is exactly what the caller needs to know
            limit + 1
        } catch (e: Exception) {
            // A serialiser that wraps our early-out in an exception of its own (or fails while
            // finishing the document): if the payload had already passed the limit the honest
            // answer is still "does not fit" - anything else must not be swallowed
            if (counter.bytes > limit) {
                limit + 1
            } else {
                throw e
            }
        }
    }

    /**
     * Thrown by [CountingWriter] to abandon a traversal that is already over budget.
     *
     * No stack trace: it is a control-flow signal raised on a hot path, not a failure.
     */
    private class BudgetExceededSignal : RuntimeException() {
        override fun fillInStackTrace(): Throwable = this
    }

    /**
     * Sink that only counts UTF-8 bytes, used to measure JSON payloads without building them.
     *
     * Bytes, not chars: the budget is a wire budget, and a payload of Chinese text or emoji is
     * up to 3 bytes per UTF-16 char.
     */
    private class CountingWriter(private val limit: Int = Int.MAX_VALUE) : java.io.Writer() {
        var bytes: Long = 0L
            private set

        override fun write(cbuf: CharArray, off: Int, len: Int) {
            var added = 0
            val end = off + len
            var index = off

            while (index < end) {
                val char = cbuf[index]
                val code = char.code

                if (Character.isHighSurrogate(char) && index + 1 < end &&
                    Character.isLowSurrogate(cbuf[index + 1])
                ) {
                    // A valid surrogate pair is one 4-byte UTF-8 character; counting each half
                    // as 3 charged 2 extra bytes and could truncate responses near the cap.
                    added += 4
                    index += 2
                    continue
                }

                added += when {
                    code < 0x80 -> 1
                    code < 0x800 -> 2
                    else -> 3
                }

                index++
            }

            bytes += added

            // Over budget: nothing that follows can make the payload fit again, so stop now
            if (bytes > limit) throw BudgetExceededSignal()
        }

        override fun flush() = Unit

        override fun close() = Unit
    }

    /**
     * The content blocks of one tool result together with the bytes they used.
     *
     * The caller keeps the rest of the response budget for `structuredContent`, which used to
     * have a full [MAX_CONTENT_BYTES] of its own.
     */
    private class BudgetedBlocks(val content: JsonArray, val usedBytes: Int)

    private fun blocksJson(blocks: List<ContentBlock>, maxBytes: Int = MAX_CONTENT_BYTES): BudgetedBlocks {
        val array = JsonArray()

        // One wire budget for every content block - text and images alike - measured from the
        // actual JSON each block emits (wrapper keys, escapes, base64 data, separators). The
        // old version counted only escaped text chars and kept image bytes in a separate
        // counter, so images were never charged to the response budget at all.
        var used = 2 // "[]"
        var imageCharsUsed = 0

        /** Adds [block] only if its exact JSON (plus comma) fits the remaining budget. */
        fun addBlock(block: JsonObject, remaining: Int): Boolean {
            val comma = if (array.size() > 0) 1 else 0
            val bytes = structuredBytes(block, remaining - comma)

            if (comma + bytes > remaining) return false

            array.add(block)
            used += comma + bytes
            return true
        }

        for (block in blocks) {
            val remaining = maxBytes - used

            if (remaining <= 0) break

            if (block.type == ContentBlock.TYPE_IMAGE) {
                val data = block.base64.orEmpty()

                // MAX_IMAGE_CHARS is an additional cap on base64 characters; the shared
                // MAX_CONTENT_BYTES budget above still applies to every image on the wire.
                val imageCap = (MAX_IMAGE_CHARS - imageCharsUsed).coerceAtLeast(0)

                if (data.length <= imageCap) {
                    val imageBlock = JsonObject().apply {
                        addProperty("type", ContentBlock.TYPE_IMAGE)
                        addProperty("data", data)
                        addProperty("mimeType", block.mimeType ?: "image/png")
                    }

                    if (addBlock(imageBlock, remaining)) {
                        imageCharsUsed += data.length
                        continue
                    }
                }

                // The image did not fit: tell the client why, without blowing the budget
                val notice = "[image omitted: ${data.length} base64 chars, " +
                    "image budget $imageCap, remaining $remaining bytes]"
                addBlock(textBlockJson(notice), remaining)
                continue
            }

            val text = block.text.orEmpty()
            val comma = if (array.size() > 0) 1 else 0
            val textBudget = remaining - comma - TEXT_BLOCK_WRAPPER_BYTES

            // The block is measured exactly once, inside addBlock: it walks the text through
            // Gson's escaper into the counting writer and stops as soon as the budget is over.
            // A separate "cheap" pre-check (jsonEscapedUtf8Length on the same text, same cost
            // function) used to scan every accepted block a second time before this.
            if (textBudget >= 0 && addBlock(textBlockJson(text), remaining)) {
                continue
            }

            // Over budget: take the longest prefix whose escaped JSON fits the wrapper-inclusive
            // budget, then add the truncation notice if it fits too.
            val prefix = takeWithinEscapedBudget(text, textBudget.coerceAtLeast(0))

            if (!addBlock(textBlockJson(prefix), remaining)) break

            val notice = "\n[TRUNCATED: response exceeded $MAX_CONTENT_BYTES bytes, " +
                "narrow the query (count/limit/since_id)]"
            addBlock(textBlockJson(notice), maxBytes - used)
            break
        }

        // Exact bytes used by the content array, including its brackets: the caller subtracts
        // this from MAX_CONTENT_BYTES to decide whether structuredContent (or its skeleton) fits.
        return BudgetedBlocks(array, used)
    }

    private fun textBlockJson(text: String): JsonObject = JsonObject().apply {
        addProperty("type", ContentBlock.TYPE_TEXT)
        addProperty("text", text)
    }

    /** Longest prefix of [text] whose JSON-escaped UTF-8 length fits [budget]. */
    private fun takeWithinEscapedBudget(text: String, budget: Int): String {
        if (budget <= 0) return ""

        // One forward pass answers both "does it fit" and "where to cut". The old binary search
        // recounted `substring(0, mid)` on every step: O(n log n) characters allocated for a
        // single over-budget response, on the hot path of every truncated tool result.
        val fit = McpLogLine.prefixFittingEscapedUtf8Budget(text, budget)

        // Never split a surrogate pair (the helper already guarantees it)
        return if (fit >= text.length) text else text.substring(0, fit)
    }

    // endregion

    // region REST endpoints

    private suspend fun handleLogsSse(
        output: OutputStream,
        client: Socket,
        level: LogLevel? = null,
        tagFilter: String? = null,
        sinceId: Long? = null,
    ) {
        // A raw socket stream made every write() a syscall, and one log line is three writes.
        // A 16 KB buffer turns a burst of lines into a handful of syscalls.
        val buffered = BufferedOutputStream(output, SSE_BUFFER_BYTES)

        writeSseHeaders(buffered)

        // A client that stops reading blocks flush() for the whole stream lifetime. Started
        // right before the loop that owns the matching `stop()` in its finally, so a failure
        // above cannot leave a watchdog running.
        val watchdog = StreamWriteWatchdog(client)
        watchdog.progress()

        Timber.d("[MCP] GET /logs")

        // Bounded: a slow client used to grow an UNLIMITED channel for as long as it stayed
        // connected, which could end in an OOM.
        // Carries LogLine references (no copies): the consumer serialises each one with the
        // hand-written writer below, so a busy device no longer allocates a snapshot object
        // plus a Gson String per line.
        // DROP_OLDEST dropped lines silently: the consumer could not tell a gap from a quiet
        // device. The channel is suspended-full instead, and a line that does not fit is counted
        // (`event: dropped` in the stream, `logs_stream_dropped` in /health).
        val lines = Channel<Any>(capacity = LOGS_STREAM_BUFFER_LINES)
        val dropped = java.util.concurrent.atomic.AtomicLong()
        // The reset marker must never be lost when the bounded channel is full: a sticky flag
        // is emitted by the writer before the next data line, so a client can never receive
        // new-generation lines without seeing `event: reset` first.
        val resetPending = java.util.concurrent.atomic.AtomicBoolean(false)

        val collecting = scope.launch {
            // Cursor is anchored by the last row's identity (id + dateAndTime + contentHash) plus
            // real `sessionGeneration` when present, not by last().id alone: a clear+restart whose
            // new ids quickly overtake `lastSeenId` is still detected, the cursor resets, the
            // client gets an explicit `event: reset` (data {"reset":true}) and the whole current
            // window is replayed from index 0. Reconnect (`sinceId` without anchor) uses the
            // stateless resolveSince (bounded stamp LRU + generation + last().id check).
            var lastSeenId: Long? = sinceId
            var anchor: LogCursorAnchor? = null
            var clearedSinceLastBatch = false

            try {
                getLogsFlowUseCase().collect { batch ->
                    if (batch.isEmpty()) {
                        // Buffer cleared / collection restarted from id 0: keeping the old anchor
                        // made the new ids 0..previous disappear (only the tail above it was sent).
                        // A client that has not seen any data yet keeps its "from now on"
                        // baseline (lastSeenId stays null): an empty first snapshot used to set
                        // it to -1 and replay the whole next window with a bogus reset event.
                        if (lastSeenId != null) {
                            if (lastSeenId != -1L || anchor != null) clearedSinceLastBatch = true
                            lastSeenId = -1L
                        }
                        anchor = null
                        return@collect
                    }

                    val gen = batch.sessionGenerationOrNull()
                    val previous = lastSeenId
                    val previousAnchor = anchor

                    lastSeenId = batch.last().id
                    anchor = batch.last().toCursorAnchor(gen)

                    // The connection starts from "now": the first snapshot is only remembered
                    if (previous == null) return@collect

                    var reset = clearedSinceLastBatch
                    clearedSinceLastBatch = false

                    val start: Int = if (previousAnchor != null) {
                        val resolved = batch.resolveSince(
                            previous,
                            anchor = previousAnchor,
                            sessionGeneration = gen,
                        )
                        reset = reset || resolved.second
                        if (reset) 0 else resolved.first
                    } else {
                        val resolved = batch.resolveSince(previous, sessionGeneration = gen)
                        reset = reset || resolved.second
                        if (reset) 0 else resolved.first
                    }

                    if (reset) {
                        val sent = lines.trySend(LOGS_RESET_SENTINEL)
                        if (sent.isFailure) {
                            if (lines.isClosedForSend) return@collect

                            // The channel is full of old-generation lines. A sticky resetPending
                            // flag written by the consumer before the next dequeued item used to
                            // emit `event: reset` and then one of those stale lines, breaking the
                            // "what follows reset is the current window" contract. This collector
                            // is the only producer, so draining the queue here cannot lose a
                            // current-generation line and guarantees only the marker stays ahead.
                            while (lines.tryReceive().isSuccess) {
                                // discard stale generation
                            }

                            if (lines.trySend(LOGS_RESET_SENTINEL).isFailure) {
                                if (lines.isClosedForSend) return@collect
                                resetPending.set(true)
                            }
                        }
                    }

                    for (position in start until batch.size) {
                        val line = batch[position]

                        if (level != null && line.level != level) continue
                        if (tagFilter != null && !line.tag.contains(tagFilter, ignoreCase = true)) continue

                        if (lines.trySend(line).isFailure) {
                            // The stream is over (the writer closed the channel): stop collecting
                            if (lines.isClosedForSend) return@collect

                            dropped.incrementAndGet()
                            logsStreamDropped.incrementAndGet()
                        }
                    }
                }
            } catch (throwable: Throwable) {
                if (throwable is CancellationException) throw throwable

                Timber.e(throwable, "[MCP] /logs error")
            } finally {
                // Closing the channel wakes the write loop below. Without it a dead collection
                // kept the SSE connection alive forever with keepalives and no log lines.
                lines.close()
            }
        }

        // Batched flushing: per-line flush meant one flush per buffered line on top of the
        // syscalls. Lines now leave the process at most SSE_FLUSH_INTERVAL_MS late (or in
        // batches of SSE_BATCH_MAX_EVENTS), which no log consumer can notice.
        //
        // The writer encodes chars straight into the socket buffer: the old path built a
        // Gson String, then a byte array, then a second array for UTF-8 - three copies per
        // line. The StringBuilder is reused for every event.
        val writer = OutputStreamWriter(buffered, Charsets.UTF_8)
        val eventBuilder = StringBuilder(512)

        var pendingEvents = 0
        // Bounded lifetime: see handleSse - a non-reading client blocks flush() forever
        val deadline = SystemClock.elapsedRealtime() + STREAM_MAX_LIFETIME_MS

        watchdog.start()

        try {
            while (running.get() && SystemClock.elapsedRealtime() < deadline) {
                val wait = if (pendingEvents > 0) SSE_FLUSH_INTERVAL_MS else SSE_KEEPALIVE_MS
                // select, not withTimeoutOrNull { receive() }: a line resumed at the same instant
                // as the timeout was dropped by the cancelled continuation
                val item = select<Any?> {
                    lines.onReceive { it }
                    onTimeout(wait) { null }
                }

                if (resetPending.getAndSet(false)) {
                    writer.write(EVENT_RESET_TEXT)
                    writer.flush()
                    watchdog.progress()
                    pendingEvents = 0
                }

                if (item == null) {
                    if (pendingEvents > 0) {
                        writer.flush()
                        watchdog.progress()
                        pendingEvents = 0
                    } else {
                        writer.write(SSE_KEEPALIVE_TEXT)
                        writer.flush()
                        watchdog.progress()
                    }
                } else if (item === LOGS_RESET_SENTINEL) {
                    // Flushed immediately so it is guaranteed to arrive before any replayed
                    // window line written below.
                    resetPending.set(false)
                    writer.write(EVENT_RESET_TEXT)
                    writer.flush()
                    watchdog.progress()
                    pendingEvents = 0
                } else {
                    val line = item as LogLine

                    // `id: <log line id>` makes a reconnect resumable: an SSE client that
                    // follows the spec answers a new connection with Last-Event-ID: <that id>
                    // and only gets what it has not seen yet. The id is the log line id, so it
                    // is meaningful across reconnects and needs no separate sequence counter.
                    //
                    // The whole frame is assembled in the reused builder and written in one call:
                    // the previous code allocated a String for the id and made five writer calls
                    // (each a lock + bounds check) for every log line.
                    eventBuilder.setLength(0)
                    eventBuilder.append(EVENT_MESSAGE_ID_PREFIX_TEXT)
                    eventBuilder.append(line.id)
                    eventBuilder.append(EVENT_DATA_PREFIX_TEXT)
                    McpLogLine.appendJson(eventBuilder, line)
                    eventBuilder.append(SSE_END_TEXT)
                    writer.append(eventBuilder)

                    pendingEvents++

                    if (pendingEvents >= SSE_BATCH_MAX_EVENTS) {
                        writer.flush()
                        watchdog.progress()
                        pendingEvents = 0
                    }
                }

                // A bounded buffer means lines can be lost when the client stops reading; it is
                // told how many, so a gap in the stream is never silent
                val missed = dropped.getAndSet(0)

                if (missed > 0) {
                    writer.write(EVENT_DROPPED_PREFIX_TEXT)
                    writer.write(missed.toString())
                    writer.write(EVENT_DROPPED_SUFFIX_TEXT)
                    pendingEvents++
                }
            }
        } catch (throwable: Throwable) {
            if (throwable is CancellationException) throw throwable

            Timber.d("[MCP] /logs stream closed: %s", throwable.message)
        } finally {
            // Keep the watchdog alive during the final flush: stopping it first let a client
            // that stopped reading block flush() forever while still occupying a stream slot.
            // Only after the flush returns (or the watchdog closed the socket) is it safe to
            // stop the watchdog and close the client.
            runCatching { writer.flush() }
            watchdog.stop()
            runCatching { client.close() }
            collecting.cancel()
            lines.close()
        }
    }

    /**
     * `GET /exports/<name>`: the file that `export_logs` wrote.
     *
     * The name comes from the URL, so it is whitelisted and then resolved canonically: a path
     * that escapes `filesDir/exports` (`..`, an absolute path, an encoded separator) is refused
     * before the file is touched. The body is streamed in [EXPORT_COPY_BUFFER_BYTES] chunks
     * (never read into memory), every chunk re-checks cancellation and the transfer keeps its
     * own wall-clock budget, so a client that reads a byte a second cannot hold the request
     * permit until the outer write deadline; the connection is closed afterwards, so nothing
     * follows this response on the socket.
     */
    private suspend fun handleExportDownload(
        path: String,
        output: OutputStream,
        ifNoneMatch: String? = null,
    ) {
        val name = path.removePrefix("/exports/")

        if (!isSafeExportName(name)) {
            writeJson(
                output,
                JsonObject().apply { addProperty("error", "Invalid export name") },
                status = "400 Bad Request",
                extraHeaders = mapOf("Connection" to "close"),
            )

            return
        }

        val directory = exportsDir.canonicalFile
        val file = File(directory, name).canonicalFile

        // Canonical form: only a file that really lives in the export directory is served
        if (file.parentFile != directory || !file.isFile) {
            writeJson(
                output,
                JsonObject().apply { addProperty("error", "Not found: $path") },
                status = "404 Not Found",
                extraHeaders = mapOf("Connection" to "close"),
            )

            return
        }

        val size = file.length().coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

        // Validator built from size + mtime: an export name is written once, so this describes
        // exactly the bytes this response would send without hashing up to 16 MB of file that
        // the copy below has to read anyway
        val etag = "\"" + size.toString(16) + "-" + file.lastModified().toString(16) + "\""
        val headers = mapOf(
            "Connection" to "close",
            // Exports are the user's own log data: never cached by a proxy or a browser
            "Cache-Control" to EXPORT_CACHE_CONTROL,
            "ETag" to etag,
        )

        if (ifNoneMatch != null && etagMatches(ifNoneMatch, etag)) {
            writeHead(output, STATUS_NOT_MODIFIED, CONTENT_TYPE_TEXT, 0, headers)
            markClosing(output)
            output.flush()
            return
        }

        writeHead(output, "200 OK", CONTENT_TYPE_TEXT, size, headers)

        // The head promised `Connection: close` and `size` bytes, so the keep-alive loop has to
        // stop after this response: it used to read the next request on a socket the client was
        // already closing, which cost every download an idle socket and a timeout
        markClosing(output)

        // HEAD repeats the head of the GET answer and nothing else: copying the file into an
        // output stream that drops every byte read up to 16 MB of flash for nothing
        if (output is HeadOnlyOutputStream) {
            output.flush()
            return
        }

        val startedAt = SystemClock.elapsedRealtime()

        file.inputStream().use { input ->
            val buffer = ByteArray(EXPORT_COPY_BUFFER_BYTES)
            var remaining = size.toLong()

            // Exactly `size` bytes: the file can be appended to while it is being sent (the
            // export tool writes it), and bytes past the announced Content-Length would be
            // parsed as the head of the next response by a keep-alive client
            while (remaining > 0) {
                // A multi-megabyte export is copied in [EXPORT_COPY_BUFFER_BYTES] steps and
                // used to ignore cancellation until the end: a client that went away kept the
                // copy (and the request permit) until the whole file had been read and written
                currentCoroutineContext().ensureActive()

                // Its own wall-clock budget, below the outer write deadline: a reader that
                // trickles bytes would otherwise keep the permit for the full deadline, and the
                // connection is closed right after either way
                if (SystemClock.elapsedRealtime() - startedAt > EXPORT_COPY_DEADLINE_MS) {
                    Timber.w(
                        "[MCP] export %s: transfer budget of %d ms used up, %d bytes not sent",
                        name,
                        EXPORT_COPY_DEADLINE_MS,
                        remaining,
                    )

                    break
                }

                val wanted = minOf(buffer.size.toLong(), remaining).toInt()
                val count = input.read(buffer, 0, wanted)

                if (count <= 0) break

                output.write(buffer, 0, count)
                remaining -= count
            }

            if (remaining > 0) {
                Timber.w("[MCP] export %s ended %d bytes before its announced size", name, remaining)
            }
        }

        output.flush()
    }

    /**
     * Tells [writeHead] (and the keep-alive loop) that this connection ends with this response.
     * Works for the HEAD variant of the same response as well.
     */
    private fun markClosing(output: OutputStream) {
        when (output) {
            is ConnectionOutput -> output.closing = true
            is HeadOnlyOutputStream -> output.closing = true
            else -> Unit
        }
    }

    /** Letters, digits and `. _ -` only, one of the export suffixes, no `..`, no separator. */
    private fun isSafeExportName(name: String): Boolean =
        name.length in 5..MAX_EXPORT_NAME_CHARS &&
            EXPORT_SUFFIXES.any { suffix -> name.endsWith(suffix) } &&
            !name.contains("..") &&
            EXPORT_NAME.matches(name)

    /**
     * REST alias for a tool call.
     *
     * The REST surface used to re-implement each tool (clear logs, query, filters), so the same
     * behaviour lived twice and could drift. Every alias now runs the tool and
     * returns one envelope: `{"ok": true, "content": [...], "data": <structuredContent>}`
     * or `{"ok": false, "error": "..."}`.
     */
    private suspend fun handleToolByName(
        name: String,
        body: String,
        output: OutputStream,
        /** Pre-parsed body (the request's shared lazy), or null to parse [body]. */
        parsed: JsonBody? = null,
    ) {
        val tool = tools[name]

        if (tool == null) {
            writeJson(
                output,
                JsonObject().apply {
                    addProperty("ok", false)
                    addProperty("error", "Unknown tool: $name")
                },
                status = "404 Not Found",
            )
            return
        }

        val arguments = if (body.isBlank()) {
            JsonObject()
        } else {
            val parsedBody = (parsed ?: parseJsonBody(body)).value

            when {
                parsedBody == null -> {
                    writeJson(
                        output,
                        JsonObject().apply {
                            addProperty("ok", false)
                            addProperty("error", "Invalid JSON body")
                        },
                        status = "400 Bad Request",
                    )
                    return
                }

                else -> parsedBody
            }
        }

        val result = try {
            withTimeoutOrNull(toolTimeoutMs(name)) { tool.call(arguments) }
                ?: ToolResult.Error("Tool timed out")
        } catch (invalid: IllegalArgumentException) {
            // Argument errors are client errors (400), never 500s: previously they fell into the
            // generic branch below, logged at ERROR and relied on restStatus guessing keywords in
            // the message ("out of range" matched nothing and answered 500).
            Timber.d("[MCP] tool %s rejected arguments: %s", name, invalid.message)

            ToolResult.Error(invalid.message ?: "Invalid argument", badRequest = true)
        } catch (e: Exception) {
            if (e is CancellationException) throw e

            Timber.e(e, "[MCP] tool $name failed")

            ToolResult.Error(e.message ?: "Tool failed")
        }

        // Same invalidation as the JSON-RPC path: writes never leave a stale 2 s resource cache
        afterToolCallResourceCaches(name, arguments, result)

        writeRestResult(output, result, tool.outputSchema)
    }

    private suspend fun writeRestResult(
        output: OutputStream,
        result: ToolResult,
        outputSchema: JsonObject? = null,
    ) {
        // Exact size of the payload that has already been measured: handed to writeJson so the
        // response buffer is allocated at the right size instead of doubling ~10 times
        var payloadHint = 0
        var contentHint = 0

        val json = JsonObject().apply {
            when (result) {
                is ToolResult.Value -> {
                    // Same structured-first reservation as toolResultJson: reserve exact
                    // structured bytes (+ skeleton fallback) before sizing content blocks so
                    // `data` is not Dropped merely because text filled the 512 KB budget.
                    val fit = fitStructured(result.structured, MAX_CONTENT_BYTES, outputSchema)
                    val fitBytes = when (fit) {
                        is StructuredFit.Full -> fit.bytes
                        is StructuredFit.Skeleton -> fit.bytes
                        StructuredFit.Drop, StructuredFit.Fail -> 0
                    }
                    val textBudget = (MAX_CONTENT_BYTES - STRUCTURED_ENVELOPE_OVERHEAD_BYTES - fitBytes).coerceAtLeast(0)
                    val blocks = blocksJson(result.content, textBudget)
                    contentHint = blocks.usedBytes

                    addProperty("ok", true)
                    add("content", blocks.content)

                    when (fit) {
                        is StructuredFit.Full -> {
                            add("data", fit.value)
                            payloadHint = fit.bytes
                        }

                        is StructuredFit.Skeleton -> {
                            add("data", fit.value)
                            payloadHint = fit.bytes
                        }

                        StructuredFit.Drop -> Unit
                        // REST has no isError: say so in the payload instead
                        StructuredFit.Fail -> addProperty("data_truncated", true)
                    }
                }

                is ToolResult.Error -> {
                    addProperty("ok", false)
                    addProperty("error", result.message)
                    val blocks = blocksJson(listOf(ContentBlock.text(result.message)))
                    contentHint = blocks.usedBytes
                    add("content", blocks.content)
                }
            }
        }

        writeJson(
            output,
            json,
            status = restStatus(result),
            payloadHint = payloadHint,
            contentBytesHint = contentHint,
        )
    }

    /**
     * REST alias status: argument/semantic errors are 400 (not 500) so clients and gateways
     * do not treat them as server failures and retry them.
     */
    private fun restStatus(result: ToolResult): String {
        if (result !is ToolResult.Error) return "200 OK"
        if (result.badRequest) return "400 Bad Request"

        val message = result.message.lowercase(Locale.ROOT)
        val clientError = listOf(
            "unknown", "invalid", "missing", "required", "must ", "not found", "unsupported",
            "no such file", "no note with", "limited to", "is required",
        ).any { message.contains(it) }

        return if (clientError) "400 Bad Request" else "500 Internal Server Error"
    }

    // Tool definitions never change for the lifetime of a server instance: rebuilding the
    // whole schema tree on every tools/list call (clients poll it) was pure allocation
    private val cachedToolsList: JsonObject by lazy { buildToolsListJson() }

    // The reduced payloads are tiny, but without this they were rebuilt on every poll
    private val toolsListsByDetail = java.util.concurrent.ConcurrentHashMap<String, JsonObject>()

    // Discovery endpoints are pure, immutable data and clients poll them: re-serialising every
    // tool schema (and the whole help document, which embeds them as strings) on every request
    // was pure waste.
    private val cachedToolsListBytes: ByteArray by lazy {
        gson.toJson(cachedToolsList).toByteArray(Charsets.UTF_8)
    }

    // The tool list is immutable for the lifetime of a server instance, so both the validator
    // and the compressed body are computed once: clients poll `tools/list` (and hit /tools) and
    // re-compressing the same 40 KB of schemas per request is pure CPU.
    private val cachedToolsListEtag: String by lazy { etagOf(cachedToolsListBytes) }

    private val cachedToolsListGzipBytes: ByteArray? by lazy { gzipBytes(cachedToolsListBytes) }

    /** `/help`: same payload as the JSON-RPC help document, serialised and compressed once. */
    private val cachedHelpDocBytes: ByteArray by lazy {
        gson.toJson(cachedHelpDoc).toByteArray(Charsets.UTF_8)
    }

    private val cachedHelpDocEtag: String by lazy { etagOf(cachedHelpDocBytes) }

    private val cachedHelpDocGzipBytes: ByteArray? by lazy { gzipBytes(cachedHelpDocBytes) }

    private val cachedHelpDoc: JsonObject by lazy { buildHelpDoc() }

    /**
     * Answers with the client's revision when we speak it, otherwise with our newest one -
     * that is how the spec expects an unsupported/absent version to be resolved.
     */
    /**
     * Answer to `initialize`: the revision the client asked for when it is one we speak, else
     * the last revision that *has* an initialize handshake (2025-06-18). Answering the
     * stateless 2026-07-28 revision here would tell a handshake client to expect a protocol
     * without a handshake.
     */
    private fun negotiateProtocolVersion(requested: String?): String =
        McpProtocol.negotiateSessionVersion(requested)

    /**
     * `tools/list` payloads by detail level. `full` is the pre-existing payload and stays the
     * default, so no client breaks; `brief` and `names` exist because the schemas of ~20 tools
     * are the single largest block of context a client pays for on every poll.
     */
    private fun normalizeToolsDetail(detail: String?): String =
        when (detail?.trim()?.lowercase(Locale.ROOT)) {
            TOOLS_DETAIL_BRIEF -> TOOLS_DETAIL_BRIEF
            TOOLS_DETAIL_NAMES -> TOOLS_DETAIL_NAMES
            else -> TOOLS_DETAIL_FULL
        }

    private fun toolsListJson(detail: String? = null): JsonObject {
        val level = normalizeToolsDetail(detail)

        if (level == TOOLS_DETAIL_FULL) return cachedToolsList

        return toolsListsByDetail.getOrPut(level) { buildToolsListJson(level) }
    }

    private fun buildToolsListJson(detail: String = TOOLS_DETAIL_FULL): JsonObject = JsonObject().apply {
        add(
            "tools",
            JsonArray().apply {
                tools.values.forEach { tool ->
                    add(
                        JsonObject().apply {
                            addProperty("name", tool.name)

                            // `names` is exactly that: the names, for a client that only needs to
                            // know which tools exist - it should not pay for ~20 schemas
                            if (detail != TOOLS_DETAIL_NAMES) {
                                addProperty("description", tool.description)

                                if (detail == TOOLS_DETAIL_FULL) {
                                    add("inputSchema", tool.inputSchema)

                                    // Protocol 2025-06-18: describe the machine-readable result too
                                    tool.outputSchema?.let { add("outputSchema", it) }
                                }

                                // Protocol 2025-06-18 tool annotations: a client can auto-approve
                                // read-only tools and keep destructive ones behind a confirmation
                                add(
                                    "annotations",
                                    JsonObject().apply {
                                        addProperty("readOnlyHint", tool.name in READ_ONLY_TOOLS)
                                        addProperty("destructiveHint", tool.name in DESTRUCTIVE_TOOLS)
                                        addProperty("idempotentHint", tool.name in READ_ONLY_TOOLS)
                                        // Everything this server exposes is local device data
                                        addProperty("openWorldHint", false)
                                    },
                                )
                            }
                        },
                    )
                }
            },
        )
    }

    private fun buildHelpDoc(): JsonObject = JsonObject().apply {
        addProperty("server", "LogFox MCP Server")
        addProperty("port", port)
        addProperty(
            "description",
            "LogFox MCP Server - Streamable HTTP (POST /mcp), legacy SSE (GET /sse) and REST API",
        )
        // Tools can be listed with less detail: see the tools/list params.detail field
        addProperty("tools_detail_values", "full, brief, names (default full)")

        addProperty("protocol_version", PROTOCOL_VERSION)

        add(
            "mcp_transport",
            JsonObject().apply {
                addProperty("streamable_http_endpoint", "POST /mcp")
                addProperty("streamable_http_session_header", HEADER_SESSION_ID)
                addProperty("sse_endpoint", "GET /sse (legacy)")
                addProperty("message_endpoint", "POST /messages?sessionId=<id> (legacy)")
                addProperty("protocol_version", PROTOCOL_VERSION)
                add(
                    "supported_protocol_versions",
                    JsonArray().apply { SUPPORTED_PROTOCOL_VERSIONS.forEach { add(it) } },
                )
            },
        )

        add("endpoints", endpointDescriptions())

        add(
            "tools",
            JsonArray().apply {
                tools.values.forEach { tool ->
                    add(
                        JsonObject().apply {
                            addProperty("name", tool.name)
                            addProperty("description", tool.description)
                            addProperty("params", tool.inputSchema.toString())
                        },
                    )
                }
            },
        )
    }

    private fun endpointDescriptions(): JsonArray = JsonArray().apply {
        ENDPOINTS.forEach { (path, method, description) ->
            add(
                JsonObject().apply {
                    addProperty("path", path)
                    addProperty("method", method)
                    addProperty("description", description)
                },
            )
        }
    }

    // endregion

    // region HTTP plumbing

    private class LineTooLongException : Exception()

    private class HeaderTimeoutException : Exception()

    private class BodyTimeoutException : Exception()

    private class IncompleteBodyException : Exception()

    private class WriteDeadlineException : Exception()

    /**
     * Outcome of reading one request off a connection.
     *
     * `readRequest` used to hand back a nullable [HttpRequest]: a header line over the limit, a
     * slowloris trickle, an unparsable Content-Length - everything collapsed into `null` and the
     * socket was closed without a word, so a client could not tell "my request is malformed"
     * from "the server died" (and neither could anyone reading the logcat). Each rejection now
     * carries the status code that describes it.
     */
    private sealed interface RequestReadResult {

        class Ok(val request: HttpRequest) : RequestReadResult

        /** The peer sent nothing usable (or closed the socket): close without an answer. */
        object Eof : RequestReadResult

        /** The request was malformed or unacceptable: answer [status] and close. */
        class Failure(val status: String, val message: String) : RequestReadResult
    }

    private fun readRequest(input: HttpInput, socket: Socket): RequestReadResult {
        val receivedBefore = input.receivedBytes

        return try {
            readRequestInner(input, socket)
        } catch (tooLong: LineTooLongException) {
            // A header line over the limit used to end the header block mid-way: the rest of the
            // headers was read as the body, or as the next request line on a reused socket
            RequestReadResult.Failure(STATUS_HEADER_TOO_LARGE, "Request header line too large")
        } catch (incomplete: IncompleteBodyException) {
            // Fewer body bytes than Content-Length announced: the request is incomplete, not
            // merely short (a partial JSON body used to reach the tool handlers)
            RequestReadResult.Failure(STATUS_BAD_REQUEST, "Incomplete request body")
        } catch (timeout: HeaderTimeoutException) {
            // Slowloris: a socket read timeout only fires between reads, so one byte every 14 s
            // kept a connection alive forever. The header block now has a hard wall-clock
            // deadline, and the client is told that it ran out of time
            timedOut(input, receivedBefore)
        } catch (bodyTimeout: BodyTimeoutException) {
            // Same slow-send trick for the body: the socket read timeout alone let a client drip
            // one byte every 14 s for hours while holding a client slot. A body phase always
            // follows a complete request head, so a 408 is due here even though the socket only
            // went quiet
            RequestReadResult.Failure(STATUS_REQUEST_TIMEOUT, "Request body not received in time")
        } catch (socketTimeout: java.net.SocketTimeoutException) {
            timedOut(input, receivedBefore)
        }
    }

    /**
     * A header phase that ran out of time.
     *
     * An answer is only due when the client actually started a request: an idle keep-alive
     * socket that simply expired is closed silently, because writing 408 there would turn every
     * idle reconnect into an error in the client's log.
     */
    private fun timedOut(input: HttpInput, receivedBefore: Long): RequestReadResult =
        if (input.receivedBytes > receivedBefore) {
            RequestReadResult.Failure(STATUS_REQUEST_TIMEOUT, "Request not received in time")
        } else {
            RequestReadResult.Eof
        }

    /**
     * End of stream before the request head was complete.
     *
     * A peer that half-closed the connection (`shutdown(WR)` is what a client does when it gives
     * up) still reads, so it gets the 400; one that never sent a byte is just an idle socket.
     */
    private fun incompleteOrEof(input: HttpInput, receivedAtStart: Long): RequestReadResult =
        if (input.receivedBytes > receivedAtStart) {
            RequestReadResult.Failure(STATUS_BAD_REQUEST, "Incomplete request")
        } else {
            RequestReadResult.Eof
        }

    /** RFC 9110 tchar: the only characters a method or a header name may consist of. */
    private fun isToken(text: String): Boolean {
        if (text.isEmpty()) return false

        for (index in 0 until text.length) {
            val code = text[index].code

            if (code >= TOKEN_CHARS.size || !TOKEN_CHARS[code]) return false
        }

        return true
    }

    /**
     * A request target must be visible ASCII.
     *
     * The request line has already been split on spaces, so a space cannot appear here; control
     * characters can ("/he\u0000alth"), and they must not reach a path comparison.
     */
    private fun isRequestTarget(text: String): Boolean {
        if (text.isEmpty()) return false

        for (index in 0 until text.length) {
            val code = text[index].code

            if (code <= 0x20 || code == 0x7F) return false
        }

        return true
    }

    /**
     * A header value: printable ASCII plus HTAB.
     *
     * obs-text (bytes >= 0x80) reaches this point as UTF-8 replacement characters and stays
     * legal - some clients send raw UTF-8 in a header - but NUL, VT, FF and DEL do not.
     */
    private fun isFieldValue(text: String): Boolean {
        for (index in 0 until text.length) {
            val code = text[index].code

            if (code == 0x7F) return false
            if (code < 0x20 && code != '\t'.code) return false
        }

        return true
    }

    /**
     * `HTTP/<major>.<minor>` packed as `major * 10 + minor`, or `null` when the token is not a
     * version at all.
     *
     * Both numbers are a single digit (RFC 9112 2.3), so "HTTP/1.01", "HTTP/2" or "hTtP/1.1" are
     * syntax errors (400) rather than versions to guess at; anything well-formed that is not
     * 1.0/1.1 is answered 505.
     */
    private fun parseHttpVersion(token: String): Int? {
        if (token.length != 8) return null
        if (!token.startsWith("HTTP/") || token[6] != '.') return null

        val major = token[5]
        val minor = token[7]

        if (major !in '0'..'9' || minor !in '0'..'9') return null

        return (major - '0') * 10 + (minor - '0')
    }

    /**
     * Answers a request that never became an [HttpRequest].
     *
     * Shape of the body matches every other error answer (`{"error": "..."}`), the connection is
     * closed afterwards and a failed write is ignored - the peer may already be gone (that is
     * what a 408 usually answers to).
     */
    private fun writeRequestFailure(output: OutputStream, failure: RequestReadResult.Failure) {
        requestRejects.incrementAndGet()

        // A previous request on this keep-alive socket may have negotiated gzip. The reject body
        // is a few dozen bytes, far below GZIP_MIN_BYTES, and saying so keeps the answer free of
        // a Content-Encoding the client would have to undo
        if (output is ConnectionOutput) output.gzipAllowed = false

        runCatching {
            writeJson(
                output,
                JsonObject().apply { addProperty("error", failure.message) },
                status = failure.status,
                extraHeaders = mapOf("Connection" to "close"),
            )
        }
    }

    private fun readRequestInner(input: HttpInput, socket: Socket): RequestReadResult {
        val receivedAtStart = input.receivedBytes
        val headerDeadline = SystemClock.elapsedRealtime() + HEADER_PHASE_TIMEOUT_MS

        var requestLine = input.readLine(headerDeadline, socket)
            ?: return incompleteOrEof(input, receivedAtStart)

        // RFC 9112 2.2: a server should ignore at least one empty line before the request line
        // (plenty of clients leave a stray CRLF behind after a POST body). Only a couple are
        // skipped: a stream of empty lines would otherwise spend the whole header budget.
        var blankLines = 0

        while (requestLine.isEmpty()) {
            if (++blankLines > MAX_LEADING_BLANK_LINES) {
                return RequestReadResult.Failure(STATUS_BAD_REQUEST, "Malformed request line")
            }

            requestLine = input.readLine(headerDeadline, socket)
                ?: return incompleteOrEof(input, receivedAtStart)
        }

        val parts = requestLine.split(' ')

        // request-line = method SP request-target SP HTTP-version: a missing version, a target
        // with a space in it ("GET /a b HTTP/1.1") or a doubled space is not a request line
        if (parts.size != 3) {
            return RequestReadResult.Failure(STATUS_BAD_REQUEST, "Malformed request line")
        }

        val rawMethod = parts[0]
        val target = parts[1]
        val version = parts[2]

        if (!isToken(rawMethod)) {
            return RequestReadResult.Failure(STATUS_BAD_REQUEST, "Malformed method")
        }

        if (!isRequestTarget(target)) {
            return RequestReadResult.Failure(STATUS_BAD_REQUEST, "Malformed request target")
        }

        val versionNumber = parseHttpVersion(version)
            ?: return RequestReadResult.Failure(STATUS_BAD_REQUEST, "Malformed HTTP version")

        // HTTP/1.0 and HTTP/1.1 are the only versions this server speaks. An h2c client starts
        // with "PRI * HTTP/2.0", which used to be read as an unknown method and answered 404 -
        // 505 is what tells it to fall back to HTTP/1.1.
        if (versionNumber != HTTP_VERSION_1_0 && versionNumber != HTTP_VERSION_1_1) {
            return RequestReadResult.Failure(STATUS_VERSION_NOT_SUPPORTED, "HTTP version not supported")
        }

        val http10 = versionNumber == HTTP_VERSION_1_0
        val method = rawMethod.uppercase(Locale.ROOT)

        val headers = LinkedHashMap<String, String>()

        var headerCount = 0
        var headerBytes = requestLine.length + 2

        while (true) {
            val line = input.readLine(headerDeadline, socket)
                ?: return incompleteOrEof(input, receivedAtStart)

            if (line.isEmpty()) {
                break
            }

            headerBytes += line.length + 2

            // Both budgets answer 431: a client that sends 100 headers of 8 KB each is told its
            // request head is too large instead of being dropped without a word
            if (++headerCount > MAX_HEADERS || headerBytes > MAX_HEADER_BYTES) {
                return RequestReadResult.Failure(STATUS_HEADER_TOO_LARGE, "Too many or too large headers")
            }

            val index = line.indexOf(':')

            // No colon at all, or an "obs-fold" continuation line that starts with SP/HTAB
            // (index == 0 is a name of length 0 once the colon is at position 0): RFC 9112 5.1
            // tells a server to reject both with 400
            if (index <= 0) {
                return RequestReadResult.Failure(STATUS_BAD_REQUEST, "Malformed header line")
            }

            val rawName = line.substring(0, index)

            // The name is taken verbatim (it used to be trimmed, so "Host : x" was accepted):
            // whitespace before the colon is a request-smuggling vector, and any other stray
            // character is not a tchar - isToken refuses both
            if (!isToken(rawName)) {
                return RequestReadResult.Failure(STATUS_BAD_REQUEST, "Malformed header name")
            }

            val value = line.substring(index + 1).trim()

            if (!isFieldValue(value)) {
                return RequestReadResult.Failure(STATUS_BAD_REQUEST, "Malformed header value")
            }

            val name = rawName.lowercase(Locale.ROOT)

            // Duplicate Content-Length / Transfer-Encoding is the classic request-smuggling
            // shape: the later value used to win, shifting the body into the next request.
            // Two identical Content-Lengths are tolerated (RFC 9112 6.3), two different ones are
            // not; a repeated Transfer-Encoding and a repeated Host never are
            val previous = headers[name]

            if (previous != null) {
                if (name == "content-length" && previous != value) {
                    return RequestReadResult.Failure(STATUS_BAD_REQUEST, "Conflicting Content-Length headers")
                }

                if (name == "transfer-encoding") {
                    return RequestReadResult.Failure(STATUS_BAD_REQUEST, "Duplicate Transfer-Encoding headers")
                }

                // Two Host headers: one of them is the real origin and nobody can tell which
                if (name == "host") {
                    return RequestReadResult.Failure(STATUS_BAD_REQUEST, "Duplicate Host headers")
                }
            }

            headers[name] = value
        }

        val rawContentLength = headers["content-length"]
        val rawTransferEncoding = headers["transfer-encoding"]

        // HTTP/1.1 requires a Host header: a request without one cannot be attributed to an
        // origin, and isAllowedOrigin() cannot check a header that is absent
        if (!http10 && headers["host"].isNullOrEmpty()) {
            return RequestReadResult.Failure(STATUS_BAD_REQUEST, "Missing Host header")
        }

        // An unparsable or overflowing Content-Length used to become 0: the body was left in
        // the socket and parsed as the next request line. Refuse the request (closes the
        // connection) instead of misreading it.
        val contentLengthLong = parseContentLengthHeader(rawContentLength)

        if (rawContentLength != null && contentLengthLong == null) {
            return RequestReadResult.Failure(STATUS_BAD_REQUEST, "Invalid Content-Length")
        }

        // Content-Length together with Transfer-Encoding is the textbook smuggling shape:
        // RFC 9112 6.3 tells a server to refuse such a message instead of picking a winner and
        // letting a proxy in front pick the other one
        if (rawContentLength != null && rawTransferEncoding != null) {
            return RequestReadResult.Failure(STATUS_BAD_REQUEST, "Content-Length with Transfer-Encoding")
        }

        // `chunked` is recognised (and answered 411 Length Required in route(), because these
        // endpoints only ever receive Content-Length bodies); gzip, deflate, "chunked, chunked"
        // and everything else would need a decoder this server does not have
        val chunked = rawTransferEncoding?.trim().equals("chunked", ignoreCase = true)

        if (rawTransferEncoding != null && !chunked) {
            return RequestReadResult.Failure(STATUS_BAD_REQUEST, "Unsupported Transfer-Encoding")
        }

        val contentLength = (contentLengthLong ?: 0L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

        if (contentLength > MAX_BODY_BYTES) {
            // The body was not drained, so the remaining bytes would be parsed as the next
            // request line: this connection must not be reused. route() answers 413 Payload Too
            // Large with Connection: close for it (the path has been doing that since before the
            // connection layer learned to classify its own failures)
            return RequestReadResult.Ok(
                HttpRequest(
                    method = method,
                    path = target.substringBefore('?'),
                    query = emptyMap(),
                    body = "",
                    oversized = true,
                    headers = headers,
                    keepAlive = false,
                ),
            )
        }

        val path = target.substringBefore('?')
        val queryString = target.substringAfter('?', "")

        val query = if (queryString.isEmpty()) {
            emptyMap()
        } else {
            queryString.split('&').mapNotNull { pair ->
                if (pair.isEmpty()) {
                    return@mapNotNull null
                }

                val key = decode(pair.substringBefore('='))
                val value = decode(pair.substringAfter('=', ""))

                key to value
            }.toMap()
        }

        // HTTP/1.1 defaults to keep-alive; HTTP/1.0 only when it asked for it explicitly.
        // A chunked body is never decoded, so the socket still holds unread bytes and must not
        // be reused for another request either (route() answers 411 for it).
        val connectionTokens = parseConnectionTokens(headers["connection"])

        val keepAlive = when {
            chunked -> false
            "close" in connectionTokens -> false
            http10 -> "keep-alive" in connectionTokens
            else -> true
        }

        val unread = HttpRequest(
            method = method,
            path = path,
            query = query,
            body = "",
            headers = headers,
            keepAlive = keepAlive,
        )

        // Authorize BEFORE allocating the body. Allocating ByteArray(contentLength) first
        // let any device on the LAN (no token needed) make the app reserve up to
        // MAX_BODY_BYTES per connection - 32 concurrent ones were enough to OOM the process.
        // The body is never read for a request that is going to be rejected anyway.
        //
        // The verdict is carried on the request so route() does not hash the token a second
        // time for the same request.
        val authorized = isAuthorized(unread)
        val originAllowed = isAllowedOrigin(unread)
        val checked = unread.copy(authorized = authorized, originAllowed = originAllowed)

        if (!authorized || !originAllowed) {
            // Rejected before the body was read: the leftover bytes must not be parsed as a
            // follow-up request on this socket
            return RequestReadResult.Ok(checked.copy(keepAlive = false))
        }

        // Throws BodyTimeoutException (408) or IncompleteBodyException (400): both are caught by
        // readRequest, which turns them into the matching answer.
        //
        // `parsedJson` must be built here, from the body that was actually read. It is a
        // constructor parameter whose default `lazy { parseJsonBody(body) }` closes over the
        // `body` value of the instance being built - `unread` was constructed with `body = ""`,
        // so `copy(body = ...)` kept that same lazy and every POST answered "Invalid JSON" /
        // "Parse error" without ever looking at its body.
        val body = input.readBody(
            contentLength,
            SystemClock.elapsedRealtime() + BODY_PHASE_TIMEOUT_MS,
            socket,
        )

        return RequestReadResult.Ok(
            checked.withBody(body, MAX_JSON_DEPTH),
        )
    }

    /**
     * The socket reader: a byte window that survives from one line to the next.
     *
     * The header parser used to read through a `BufferedInputStream` in 512-byte chunks and
     * return as soon as it saw `\n`, dropping everything after the newline that the chunk also
     * contained. A request head that arrives in a single TCP segment (the normal case: request
     * line + headers + body in one segment) therefore lost the rest of its own headers, and the
     * next `readLine` resumed in the middle of a header. The window lives here instead, so bytes
     * read but not consumed stay available for the next line and then for the body.
     *
     * One buffer, no per-line allocation of a chunk array, and the body is copied straight out of
     * the window instead of going through a second stream.
     */
    private class HttpInput(private val source: java.io.InputStream) {

        private val window = ByteArray(HTTP_INPUT_BUFFER_BYTES)

        private var position = 0
        private var limit = 0

        /** Reused by [readLine]: reset before every line, never shared across connections. */
        private val lineBuffer = ByteArrayOutputStream(LINE_INITIAL_BYTES)

        /**
         * Bytes the socket has handed over since this connection was accepted.
         *
         * Lets [readRequest] tell a peer that never said anything (an idle keep-alive socket
         * that simply expired: no answer is due) from one that sent half a request and then
         * stopped or half-closed (408 / 400). One Long increment per socket read.
         */
        var receivedBytes = 0L
            private set

        /**
         * Fills the window. [socket] is armed with what is left of [deadlineAt] before every
         * blocking read: a socket read timeout only fires between reads, so a client that sent
         * one byte every 14 s (just under [SOCKET_TIMEOUT_MS]) kept a connection slot alive for
         * minutes, and checking the deadline only every 32 bytes *after* they arrived did not
         * stop it either. A deadline that has already passed clamps to a 1 ms timeout, so the
         * read fails at once instead of blocking again.
         *
         * @return the number of bytes now in the window, or -1 at end of stream
         */
        private fun fill(deadlineAt: Long, socket: Socket?): Int {
            if (socket != null) armReadDeadline(socket, deadlineAt)

            val read = source.read(window, 0, window.size)

            if (read <= 0) return -1

            position = 0
            limit = read
            receivedBytes += read

            return read
        }

        /**
         * Reads one CRLF/LF terminated line, or `null` at end of stream.
         *
         * Throws [LineTooLongException] for a line over [MAX_LINE_BYTES] (a header without a
         * newline used to grow the buffer until the process ran out of memory) and
         * [HeaderTimeoutException] when the header deadline expires - either by passing it
         * mid-line or because the armed socket timeout fired, which is the same event seen from
         * the kernel side.
         */
        fun readLine(deadlineAt: Long, socket: Socket?): String? {
            // One reusable accumulator for every header line of the connection: allocating a
            // fresh ByteArrayOutputStream (128-byte array + object) per line meant 6-10 of them
            // per request, plus the String copy. `used` tells an empty line from no data.
            lineBuffer.reset()
            var used = false
            var checked = 0
            var pendingCarriageReturn = false

            while (true) {
                if (position >= limit) {
                    val filled = try {
                        fill(deadlineAt, socket)
                    } catch (timeout: java.net.SocketTimeoutException) {
                        throw HeaderTimeoutException()
                    }

                    if (filled < 0) {
                        if (!used && !pendingCarriageReturn) return null

                        // A trailing CR without LF is a bare CR, not CRLF. Returning it lets
                        // isFieldValue reject the line; dropping it silently accepted a
                        // malformed header as if the peer had sent a clean line.
                        if (pendingCarriageReturn) {
                            if (lineBuffer.size() >= MAX_LINE_BYTES) throw LineTooLongException()
                            lineBuffer.write('\r'.code)
                            used = true
                        }

                        return if (lineBuffer.size() == 0) null else lineBuffer.toString("UTF-8")
                    }
                }

                val byte = window[position++].toInt() and 0xFF

                // Checked every 32 bytes: reading the clock for every byte of a header would
                // cost more than the parse itself (the armed socket deadline is what really
                // bounds a trickling client)
                if ((++checked and 0x1F) == 0 && SystemClock.elapsedRealtime() > deadlineAt) {
                    throw HeaderTimeoutException()
                }

                if (byte == '\n'.code) {
                    return if (used) lineBuffer.toString("UTF-8") else ""
                }

                // Only the CR directly before the LF belongs to CRLF. Every CR used to be
                // dropped, so a bare CR inside a header value reached the field validators as
                // if it had never been there (RFC 9112 requires rejecting it).
                if (pendingCarriageReturn) {
                    pendingCarriageReturn = false

                    if (lineBuffer.size() >= MAX_LINE_BYTES) throw LineTooLongException()

                    lineBuffer.write('\r'.code)
                    used = true
                }

                if (byte == '\r'.code) {
                    pendingCarriageReturn = true
                    continue
                }

                if (lineBuffer.size() >= MAX_LINE_BYTES) throw LineTooLongException()

                lineBuffer.write(byte)
                used = true
            }
        }

        /**
         * Reads one request body of exactly [length] bytes.
         *
         * Bytes left in the window by [readLine] are consumed first - the body of a request
         * whose head and body arrived in the same segment starts there.
         *
         * Throws [BodyTimeoutException] when the body deadline expires mid-transfer and
         * [IncompleteBodyException] when the stream ends before the announced Content-Length:
         * a truncated body used to be handed to the tool handlers as a short (and therefore
         * confusingly invalid) JSON document instead of being reported as a broken request.
         */
        fun readBody(length: Int, deadlineAt: Long, socket: Socket): String {
            if (length <= 0) return ""

            val target = ByteArray(length)
            var read = 0
            var checks = 0

            while (read < length) {
                val buffered = limit - position

                if (buffered > 0) {
                    val take = minOf(buffered, length - read)

                    System.arraycopy(window, position, target, read, take)

                    position += take
                    read += take

                    // Four bytes per second trickles used to bypass the idle socket timeout
                    if ((++checks and 0x1F) == 0 && SystemClock.elapsedRealtime() > deadlineAt) {
                        throw BodyTimeoutException()
                    }

                    continue
                }

                val filled = try {
                    fill(deadlineAt, socket)
                } catch (timeout: java.net.SocketTimeoutException) {
                    throw BodyTimeoutException()
                }

                if (filled < 0) throw IncompleteBodyException()
            }

            return String(target, 0, read, Charsets.UTF_8)
        }
    }

    // URLDecoder is form decoding: a '+' in a query value (e.g. tag=foo+bar) used to turn into
    // a space. Protect literal plus signs first.
    private fun decode(value: String): String {
        // Most query values have nothing to decode: skip the allocation-heavy path
        if (value.indexOf('%') < 0 && value.indexOf('+') < 0) return value

        // On a malformed escape ("%") fall back to the ORIGINAL value: the old fallback returned
        // the intermediate string where '+' had already been rewritten to "%2B"
        return runCatching { URLDecoder.decode(value.replace("+", "%2B"), "UTF-8") }.getOrDefault(value)
    }

    private fun writeResponse(
        output: OutputStream,
        status: String,
        contentType: String,
        body: ByteArray,
        extraHeaders: Map<String, String> = emptyMap(),
    ) {
        val noBody = status.startsWith("204") || status.startsWith("304")

        if (noBody) {
            writeHead(output, status, contentType, 0, extraHeaders)
            output.flush()
            return
        }

        // Small, fixed bodies (202/204/4xx): compression is decided once for the whole server,
        // and everything below the threshold travels as-is
        val compressed = gzipIfWorthIt(output, body)

        if (compressed != null) {
            writeHead(
                output,
                status,
                contentType,
                compressed.size,
                extraHeaders + GZIP_HEADERS,
            )
            output.write(compressed)
        } else {
            writeHead(output, status, contentType, body.size, extraHeaders + varyHeader(output))
            output.write(body)
        }

        output.flush()
    }

    private fun writeHead(
        output: OutputStream,
        status: String,
        contentType: String,
        contentLength: Int,
        extraHeaders: Map<String, String>,
    ) {
        val noBody = status.startsWith("204") || status.startsWith("304")

        val header = buildString {
            append("HTTP/1.1 ").append(status).append("\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            if (!noBody) append("Content-Length: ").append(contentLength).append("\r\n")

            // e.g. Mcp-Session-Id on initialize
            extraHeaders.forEach { (name, value) ->
                append(name).append(": ").append(value).append("\r\n")
            }

            // The connection is reused by handleClient until the client closes it, the idle
            // timeout fires, or the per-connection request cap is reached. A caller that needs
            // to close it right away (rejected body, bad request) passes Connection: close in
            // extraHeaders and wins over this default.
            if (extraHeaders.keys.none { it.equals("connection", ignoreCase = true) }) {
                // The last response of a capped connection announces the close it is about to do
                val closing = when (output) {
                    is ConnectionOutput -> output.closing
                    is HeadOnlyOutputStream -> output.closing
                    else -> false
                }

                if (closing) {
                    append("Connection: close\r\n")
                } else {
                    append("Connection: keep-alive\r\n")
                }
            }
            // No Access-Control-Allow-Origin: a wildcard let any web page opened on the
            // device read the whole logcat stream (and clear it) via fetch(). Native MCP
            // clients do not need CORS, browsers must not get through.
            append("\r\n")
        }

        // A caller that answers with `Connection: close` has ended this socket, so the
        // keep-alive loop has to stop instead of blocking in read() until the socket timeout on
        // a connection the client is closing anyway (every 401/403/405/413/429/503 answer and
        // the export downloads pass Connection: close). Announcing it in the header and telling
        // the loop are two halves of the same decision.
        if (extraHeaders.keys.any { it.equals("connection", ignoreCase = true) }) {
            markClosing(output)
        }

        // Explicit charset: the head is ASCII but the platform default charset is not something
        // a wire format should depend on
        when (output) {
            is ConnectionOutput -> output.responseStarted = true
            is HeadOnlyOutputStream -> output.responseStarted = true
            else -> Unit
        }
        output.write(header.toByteArray(Charsets.UTF_8))
    }

    private fun writeJson(
        output: OutputStream,
        value: JsonElement,
        status: String = "200 OK",
        extraHeaders: Map<String, String> = emptyMap(),
        ifNoneMatch: String? = null,
        payloadHint: Int = 0,
        contentBytesHint: Int = 0,
    ) {
        // gson.toJson(value) builds the whole response as a String and .toByteArray() then
        // copies it again: for a 2000-line log dump (~1 MB) that is 3 MB of peak garbage per
        // request. Gson can serialise straight into the byte buffer instead - and the buffer
        // is then written to the socket as-is (no second copy for Content-Length).
        //
        // The buffer used to start at 1 KB and double ~10 times for a big result, copying
        // itself on every step; the size hint below avoids that. [payloadHint] is the exact
        // size of a part of the answer that was already measured elsewhere (the structured
        // payload): it replaces that part's estimate instead of being added to it.
        val buffer = ResponseBuffer(estimateJsonBytes(value, payloadHint, contentBytesHint))

        OutputStreamWriter(buffer, Charsets.UTF_8).use { writer -> gson.toJson(value, writer) }

        // Compression: a log dump is ~10-20x smaller gzipped, and the client parses it anyway.
        // Only above GZIP_MIN_BYTES - below that the header+trailer cost more than the saving.
        //
        // Whether the answer *would* be gzipped is part of the validator (the two
        // representations are different bytes, see GZIP_ETAG_SUFFIX), but the deflate itself
        // only happens after the conditional-request check: a 304 needs the validator, not the
        // compressed body, and compressing a 512 KB payload just to throw it away on every
        // revalidation was pure waste.
        val gzipEligible = gzipAllowed(output) && buffer.size() >= GZIP_MIN_BYTES

        // Conditional GET. The ETag is a hash of exactly these bytes: it is computed here, not
        // cached, so it can never describe an older payload. Checking the identity validator
        // before compressing keeps 304 free of deflate work; only the representation actually
        // sent gets the -gzip suffix (an incompressible payload that falls back to identity
        // must not claim to be the gzip variant).
        val identityEtag = if (ifNoneMatch != null) etagFor(buffer, false) else null

        if (identityEtag != null && etagMatches(ifNoneMatch.orEmpty(), identityEtag)) {
            writeHead(output, STATUS_NOT_MODIFIED, CONTENT_TYPE_JSON, 0, notModifiedHeaders(identityEtag, extraHeaders))
            output.flush()
            return
        }

        var compressed = if (gzipEligible) gzipStream(buffer, buffer.size()) else null
        val etag = when {
            identityEtag == null -> null
            compressed != null -> {
                val gzipEtag = identityEtag + GZIP_ETAG_SUFFIX
                if (etagMatches(ifNoneMatch.orEmpty(), gzipEtag)) {
                    writeHead(output, STATUS_NOT_MODIFIED, CONTENT_TYPE_JSON, 0, notModifiedHeaders(gzipEtag, extraHeaders))
                    output.flush()
                    return
                }
                gzipEtag
            }
            else -> identityEtag
        }

        val headers = if (etag == null) extraHeaders else extraHeaders + ("ETag" to etag)

        if (compressed != null) {
            writeHead(output, status, CONTENT_TYPE_JSON, compressed.size, headers + GZIP_HEADERS)
            output.write(compressed)
        } else {
            writeHead(output, status, CONTENT_TYPE_JSON, buffer.size(), headers + varyHeader(output))
            buffer.writeTo(output)
        }

        output.flush()
    }

    /**
     * Rough byte size of the JSON response, without serialising it.
     *
     * Only the text payloads of the response envelope are looked at (`content[].text`), which is
     * where 99% of a tool result lives. Deliberately shallow: measuring exactly would cost the
     * serialisation this is meant to save. [payloadHint] is an already-measured exact size for
     * the structured/data part and replaces its tree estimate instead of being added to it.
     */
    private fun estimateJsonBytes(
        value: JsonElement,
        payloadHint: Int = 0,
        contentHint: Int = 0,
    ): Int {
        var estimate = 512

        // The envelope lives at the top level on the REST surface ({ok, content, data}) and one
        // level down in JSON-RPC ({jsonrpc, id, result: {content, structuredContent}}). Only
        // the first shape was recognised, so every tool answer on /mcp - the main path - started
        // its buffer at 512 bytes and doubled its way up to half a megabyte (~10 copies of the
        // whole payload).
        val envelope = (value as? JsonObject)?.let { root ->
            val result = root.get("result")

            if (result != null && result.isJsonObject) result.asJsonObject else root
        } ?: return estimate

        estimate += payloadBytesOf(envelope, payloadHint, contentHint)

        return estimate.coerceIn(512, MAX_JSON_PREALLOC_BYTES)
    }

    /** Sum of the `content[].text` (and `structuredContent`/`data`) sizes of one response envelope. */
    private fun payloadBytesOf(
        envelope: JsonObject,
        measuredPayloadBytes: Int = 0,
        measuredContentBytes: Int = 0,
    ): Int {
        var estimate = 0

        // blocksJson already walked every content[].text through Gson's escaper to enforce the
        // response budget. Reuse that exact byte count instead of re-measuring the whole text
        // payload here (a second 512 KB escape walk per response).
        if (measuredContentBytes > 0) {
            estimate += measuredContentBytes
        } else {
            val content = envelope.get("content")

            if (content != null && content.isJsonArray) {
                for (element in content.asJsonArray) {
                    if (element !is JsonObject) continue

                    val text = element.get("text") ?: continue

                    if (!text.isJsonPrimitive) continue

                    // Escaped UTF-8 bytes, not UTF-16 chars: a CJK log line is 3 bytes per char
                    // (6 when escaped) and the old `length + length / 2` under-estimated it by half,
                    // making the buffer double its way up with full-array copies. The same cost
                    // function the log formatter budgets with already existed.
                    estimate += McpLogLine.jsonEscapedUtf8Length(text.asString)
                }
            }
        }

        // structuredContent/data is a JSON *tree*, so its size is the sum of its scalars - not a
        // string length. When the caller already measured it exactly, that hint replaces the
        // walk entirely (and is never added on top of it).
        if (measuredPayloadBytes > 0) {
            estimate += measuredPayloadBytes
        } else {
            envelope.get("structuredContent")?.let { estimate += jsonTreeBytes(it) }
            envelope.get("data")?.let { estimate += jsonTreeBytes(it) }
        }

        return estimate
    }

    /**
     * Rough serialised size of a JSON tree, without building a single string.
     *
     * Iterative on purpose: a response tree can be a few hundred thousand nodes deep in the worst
     * case (`read_logs` with a big count) and recursion would put that on the stack.
     */
    private fun jsonTreeBytes(root: JsonElement): Int {
        var total = 0

        val stack = java.util.ArrayDeque<JsonElement>()
        stack.addLast(root)

        while (stack.isNotEmpty()) {
            when (val element = stack.removeLast()) {
                is JsonObject -> {
                    total += 3 // { }

                    for ((key, value) in element.entrySet()) {
                        // "key": value,
                        total += key.length + 5
                        stack.addLast(value)
                    }
                }

                is JsonArray -> {
                    total += 3 // [ ]

                    for (value in element) {
                        total += 1 // ,
                        stack.addLast(value)
                    }
                }

                is JsonPrimitive -> total += if (element.isString) element.asString.length + 3 else 6
                // JsonNull (and any future element type)
                else -> total += 4
            }
        }

        return total
    }

    private fun writeRawJson(
        output: OutputStream,
        body: ByteArray,
        status: String = "200 OK",
        extraHeaders: Map<String, String> = emptyMap(),
        etag: String? = null,
        ifNoneMatch: String? = null,
        gzipped: ByteArray? = null,
    ) {
        // `gzipped` is the pre-computed compressed form of an immutable body (the tool list is
        // built once per server instance and polled by every client): compressing it again on
        // every request would burn CPU on bytes that never change.
        val compressed = when {
            !gzipAllowed(output) -> null
            gzipped != null -> gzipped
            else -> gzipIfWorthIt(output, body)
        }

        // The gzip form is a different representation, so it carries its own validator: sharing
        // one ETag between the identity and the compressed body let a cache hand out the wrong
        // bytes for the Accept-Encoding the client sent.
        val variantEtag = etag?.let { if (compressed != null) it + GZIP_ETAG_SUFFIX else it }

        if (variantEtag != null && ifNoneMatch != null && etagMatches(ifNoneMatch, variantEtag)) {
            writeHead(output, STATUS_NOT_MODIFIED, CONTENT_TYPE_JSON, 0, notModifiedHeaders(variantEtag, extraHeaders))
            output.flush()
            return
        }

        val headers = if (variantEtag == null) extraHeaders else extraHeaders + ("ETag" to variantEtag)

        if (compressed != null) {
            writeHead(output, status, CONTENT_TYPE_JSON, compressed.size, headers + GZIP_HEADERS)
            output.write(compressed)
        } else {
            writeHead(output, status, CONTENT_TYPE_JSON, body.size, headers + varyHeader(output))
            output.write(body)
        }

        output.flush()
    }

    // region response compression & conditional requests

    /** Whether the request being answered advertised gzip in `Accept-Encoding`. */
    private fun gzipAllowed(output: OutputStream): Boolean = when (output) {
        is ConnectionOutput -> output.gzipAllowed
        is HeadOnlyOutputStream -> output.gzipAllowed
        else -> false
    }

    /** `Vary: Accept-Encoding` whenever the response *could* have been compressed. */
    private fun varyHeader(output: OutputStream): Map<String, String> =
        if (gzipAllowed(output)) VARY_ACCEPT_ENCODING else emptyMap()

    private fun notModifiedHeaders(
        etag: String,
        extraHeaders: Map<String, String>,
    ): Map<String, String> = extraHeaders + ("ETag" to etag) + VARY_ACCEPT_ENCODING

    /**
     * `Accept-Encoding: gzip` (also `x-gzip` and `*`), honouring `q=0`.
     *
     * Hand-rolled because the header is a comma-separated list with parameters and the usual
     * `contains("gzip")` shortcut accepts `gzip;q=0` - a client asking *not* to be compressed.
     */
    /** Memoised `Accept-Encoding` verdict: the header is identical on every request of a client. */
    private class GzipVerdict(val header: String?, val accepted: Boolean)

    @Volatile
    private var cachedGzipVerdict: GzipVerdict? = null

    private fun acceptsGzip(header: String?): Boolean {
        if (header.isNullOrEmpty()) return false

        // One volatile reference for both fields: two separate ones could interleave across
        // concurrent connections and pair a "gzip;q=0" header with a true verdict.
        cachedGzipVerdict?.let { if (it.header == header) return it.accepted }

        val verdict = parseAcceptsGzip(header)
        cachedGzipVerdict = GzipVerdict(header, verdict)

        return verdict
    }

    private fun parseAcceptsGzip(header: String): Boolean {
        var wildcard = false

        for (raw in header.split(',')) {
            val token = raw.trim().lowercase(Locale.ROOT)

            if (token.isEmpty()) continue

            val name = token.substringBefore(';').trim()
            val quality = token.substringAfter("q=", "1").substringBefore(';').trim().toFloatOrNull() ?: 1f
            val accepted = quality > 0f

            when (name) {
                "gzip", "x-gzip" -> return accepted
                "*" -> wildcard = accepted
            }
        }

        return wildcard
    }

    private fun etagMatches(ifNoneMatch: String, etag: String): Boolean {
        for (candidate in ifNoneMatch.split(',')) {
            val value = candidate.trim()

            if (value.isEmpty()) continue
            if (value == "*") return true

            // Weak comparison (RFC 9110 8.8.3.2): If-None-Match uses it, so a proxy that
            // weakened our tag still gets its 304
            if (value.removePrefix("W/") == etag.removePrefix("W/")) return true
        }

        return false
    }

    private fun etagOf(body: ByteArray): String = "\"${fnv1a(body, body.size)}\""

    /**
     * Validator of a response buffer: the hash is taken from the buffer's own array.
     *
     * `etagOf(buffer.toByteArray())` copied the whole (up to 512 KB) response just to walk it
     * once; [ResponseBuffer] exposes its array instead, so the ETag costs no allocation at all.
     */
    private fun etagFor(buffer: ResponseBuffer, gzipped: Boolean): String {
        val identity = "\"${fnv1a(buffer.buffer, buffer.length)}\""

        return if (gzipped) identity + GZIP_ETAG_SUFFIX else identity
    }

    /** 64-bit FNV-1a over `body[0 until length]`: no allocation, one pass, enough spread. */
    private fun fnv1a(body: ByteArray, length: Int): String {
        var hash = FNV_OFFSET_BASIS

        for (index in 0 until length) {
            hash = hash xor (body[index].toLong() and 0xFF)
            hash *= FNV_PRIME
        }

        return java.lang.Long.toHexString(hash) + "-" + length.toString(16)
    }

    /**
     * [ByteArrayOutputStream] that lets its owner look at the buffer it filled.
     *
     * Used for the response body: hashing it for an ETag must not need a copy of the payload.
     */
    private class ResponseBuffer(initialSize: Int) : ByteArrayOutputStream(initialSize) {
        val buffer: ByteArray get() = buf

        val length: Int get() = count
    }

    /**
     * The compressed form of [body], or `null` when compressing is not wanted or does not pay
     * off (a base64 image is random data: gzip makes it slightly larger, so the client would
     * pay for the bytes *and* the decompression).
     */
    private fun gzipIfWorthIt(output: OutputStream, body: ByteArray): ByteArray? {
        if (!gzipAllowed(output) || body.size < GZIP_MIN_BYTES) return null

        return gzipBytes(body)
    }

    private fun gzipBytes(body: ByteArray): ByteArray? {
        val sink = beginGzip()

        try {
            GZIPOutputStream(sink, GZIP_BUFFER_BYTES).use { stream -> stream.write(body) }

            if (sink.size() >= body.size) return null

            return sink.toByteArray()
        } finally {
            releaseGzipBuffer(sink)
        }
    }

    /** Compresses a buffer that already holds the whole response, without copying it first. */
    private fun gzipStream(source: ByteArrayOutputStream, size: Int): ByteArray? {
        val sink = beginGzip()

        try {
            GZIPOutputStream(sink, GZIP_BUFFER_BYTES).use { stream -> source.writeTo(stream) }

            if (sink.size() >= size) return null

            return sink.toByteArray()
        } finally {
            releaseGzipBuffer(sink)
        }
    }

    /**
     * The staging buffer is per thread, not per request: a 512 KB response would otherwise
     * allocate a second 512 KB array (plus its doubling copies) on every call, and the server
     * answers from a fixed set of IO threads, so one buffer each is enough.
     */
    private fun beginGzip(): ByteArrayOutputStream {
        // withInitial always supplies an instance; the explicit !! silences the Java platform type
        val sink = gzipBuffer.get()!!

        sink.reset()

        return sink
    }

    /** Keeps a huge response from parking its buffer on an IO thread for the process lifetime. */
    private fun releaseGzipBuffer(sink: ByteArrayOutputStream) {
        if (sink.size() > GZIP_MAX_RETAINED_BYTES) gzipBuffer.remove()
    }

    // endregion

    private fun writeSseHeaders(output: OutputStream) {
        val header = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: text/event-stream\r\n")
            append("Cache-Control: no-cache\r\n")
            append("Connection: keep-alive\r\n")
            append("\r\n")
        }

        when (output) {
            is ConnectionOutput -> output.responseStarted = true
            is HeadOnlyOutputStream -> output.responseStarted = true
            else -> Unit
        }
        output.write(header.toByteArray(Charsets.UTF_8))
        output.flush()
    }

    /**
     * @param flush `false` lets the caller batch many events into one socket write. The log
     *    stream writes one event per line, and flushing per line meant one `write`+`flush`
     *    syscall pair per buffered line (hundreds to thousands per second on a busy device).
     */
    private fun writeEvent(output: OutputStream, event: String, data: String, flush: Boolean = true) {
        // The log stream calls this once per line: building "event: X\ndata: $data\n\n" as one
        // String copied the (already serialized) data a second time. Write the pieces instead.
        val prefix = if (event == EVENT_MESSAGE) {
            MESSAGE_PREFIX_BYTES
        } else {
            "event: $event\ndata: ".toByteArray()
        }

        output.write(prefix)
        output.write(data.toByteArray())
        output.write(SSE_END_BYTES)

        if (flush) output.flush()
    }

    /**
     * [writeEvent] for a char writer: `event: X\ndata: <data>\n\n`.
     *
     * The SSE transport writes its payload through an [OutputStreamWriter] straight into the
     * socket buffer instead of serialising it to a String and then copying it into a byte array.
     */
    private fun writeEventText(writer: OutputStreamWriter, event: String, data: String) {
        writer.write("event: ")
        writer.write(event)
        writer.write("\ndata: ")
        writer.write(data)
        writer.write(SSE_END_TEXT)
    }

    /** `/query/set` takes JSON or a raw string body; both become `{"action":"set", ...}`. */
    private fun querySetBody(raw: String): String {
        val parsed = parseJson(raw)

        val body = when {
            parsed != null -> parsed
            // An empty body still means "clear the query", which needs an explicit empty string
            else -> JsonObject().apply { addProperty("query", raw) }
        }

        body.addProperty("action", "set")

        return body.toString()
    }

    private fun parseJson(body: String): JsonObject? = parseJsonBody(body).value

    private fun successResponse(id: JsonElement?, result: JsonElement): JsonObject = JsonObject().apply {
        addProperty("jsonrpc", "2.0")
        add("id", id ?: com.google.gson.JsonNull.INSTANCE)
        add("result", result)
    }

    private fun errorResponse(id: JsonElement?, code: Int, message: String): JsonObject = JsonObject().apply {
        addProperty("jsonrpc", "2.0")
        add("id", id ?: com.google.gson.JsonNull.INSTANCE)
        add(
            "error",
            JsonObject().apply {
                addProperty("code", code)
                addProperty("message", message)
            },
        )
    }

    // endregion

    /**
     * One serialised JSON-RPC response waiting for the session's SSE writer, with the UTF-8
     * size that was already measured when it was queued (released on dequeue).
     */
    private class QueuedResponse(val payload: String, val cost: Int)

    private class McpSession(
        val id: String,
        /** One-time token for this session's `/messages?sessionId=..&token=..` URL. */
        val messageToken: String,
    ) {
        /**
         * Resource URIs this session subscribed to via `resources/subscribe`. Lives on the
         * session on purpose: when the SSE stream ends the whole session object is dropped,
         * so the subscription is cleaned up without a separate unregister walk.
         */
        val subscribedResources: MutableSet<String> =
            java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

        /** Opt-in protocol log threshold from `logging/setLevel` (null = do not push log notifications). */
        @Volatile
        var logLevel: String? = null

        /** Session revision negotiated at `initialize` (used when a later POST omits the header). */
        @Volatile
        var negotiatedProtocol: String? = null

        /** Guards the single active `GET /mcp` reader attached to this Streamable HTTP session. */
        private val getStreamOpen = java.util.concurrent.atomic.AtomicBoolean(false)

        fun tryAcquireGetStream(): Boolean = getStreamOpen.compareAndSet(false, true)

        fun releaseGetStream() {
            getStreamOpen.set(false)
        }

        // Bounded, and blocking instead of dropping. Dropping silently lost responses for
        // requests that already received 202 Accepted - the client just waited until its
        // own timeout. Backpressure suspends the producing coroutine (which holds a request
        // permit), so a slow reader throttles itself instead of losing data or OOMing.
        //
        // The queue holds the *serialised* response: its size is exact, so the byte budget below
        // can be enforced and the writer does not have to serialise the payload again.
        // 16 messages is only an upper bound - 16 x 512 KB x 8 streams was still ~64 MB per
        // session set, which is why [SESSION_QUEUE_MAX_BYTES] caps the real memory use.
        //
        // The entry carries the UTF-8 cost that was measured when it was queued, so releasing
        // the budget does not walk the (up to 512 KB) string a second time.
        val channel = Channel<QueuedResponse>(capacity = SESSION_QUEUE_MAX_MESSAGES)

        /**
         * Detached message-processing coroutines spawned for this session. They outlive the
         * HTTP POST (which answers 202 immediately), so closing the SSE stream has to cancel
         * them before closing [channel] - otherwise a tool still running can send into a closed
         * channel or hang on a full one until its own timeout.
         */
        val jobs = java.util.concurrent.ConcurrentHashMap.newKeySet<Job>()

        private val closed = java.util.concurrent.atomic.AtomicBoolean(false)

        fun track(job: Job) {
            if (closed.get()) {
                // cancelJobs() already ran before this job was registered (SSE ended right
                // after scope.launch); without this check the job would outlive the session,
                // hold a semaphore permit and send into a closed channel.
                job.cancel()
                return
            }

            jobs.add(job)

            if (closed.get() && jobs.remove(job)) job.cancel()
        }

        fun untrack(job: Job) {
            jobs.remove(job)
        }

        fun cancelJobs() {
            closed.set(true)
            val snapshot = jobs.toList()
            jobs.clear()
            snapshot.forEach { it.cancel() }
            // Re-check after clearing: a concurrent track() that added between the snapshot
            // and clear() is already covered by the closed flag in track().
        }

        private val queuedBytes = java.util.concurrent.atomic.AtomicInteger(0)

        /** Reserves room for one response; false when it would exceed the session's budget. */
        fun reserve(bytes: Int): Boolean {
            while (true) {
                val current = queuedBytes.get()

                if (current + bytes > SESSION_QUEUE_MAX_BYTES) return false

                if (queuedBytes.compareAndSet(current, current + bytes)) return true
            }
        }

        fun release(bytes: Int) {
            // Never below zero: a cancelled send can deliver the element anyway and then run
            // the rejection path as well, releasing the same budget twice and disabling the
            // 2 MB queue cap for the rest of the session
            queuedBytes.updateAndGet { (it - bytes).coerceAtLeast(0) }
        }

        /** Non-blocking in-flight /messages count for this session (bounded by MAX_PENDING_PER_SESSION). */
        private val pendingMessages = java.util.concurrent.atomic.AtomicInteger(0)

        fun tryAcquirePending(): Boolean {
            val next = pendingMessages.incrementAndGet()
            if (next > MAX_PENDING_PER_SESSION) {
                pendingMessages.decrementAndGet()
                return false
            }
            return true
        }

        fun releasePending() {
            pendingMessages.decrementAndGet()
        }
    }

    /**
     * Lets the first write (the response head) through and drops everything after it.
     *
     * Used for HEAD: the head is written with the same Content-Length the GET response would
     * carry, but the body is skipped. The head is buffered until its terminating empty line,
     * because writeHead and writeJson call write() separately.
     */
    private class HeadOnlyOutputStream(private val delegate: ConnectionOutput) : OutputStream() {
        private val head = ByteArrayOutputStream(256)
        private var headWritten = false
        private var headerDone = false

        /** Last 4 bytes written, packed; avoids copying the whole head buffer on every write. */
        private var tail = 0

        var closing: Boolean
            get() = delegate.closing
            set(value) {
                delegate.closing = value
            }

        var responseStarted: Boolean
            get() = delegate.responseStarted
            set(value) {
                delegate.responseStarted = value
            }

        /** Same negotiation as the GET response whose head this one repeats. */
        val gzipAllowed: Boolean get() = delegate.gzipAllowed

        override fun write(b: Int) {
            if (headerDone) return

            head.write(b)
            pushTail(b)

            if (tail == CRLFCRLF) finishHead()
        }

        override fun write(b: ByteArray) = write(b, 0, b.size)

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (headerDone) return

            if (head.size() + len > MAX_HEADERS_BYTES_FOR_HEAD) {
                // A single oversized write can contain both a huge response head and its body.
                // Never pass the whole block through: RFC 9110 forbids a body on HEAD, and any
                // leaked bytes would be parsed as the next response on a keep-alive socket.
                // Find the header terminator inside this block and write only up to it.
                var localTail = tail
                var endOfHeader = -1

                for (i in off until off + len) {
                    localTail = (localTail shl 8) or (b[i].toInt() and 0xFF)

                    if (localTail == CRLFCRLF) {
                        endOfHeader = i + 1
                        break
                    }
                }

                if (endOfHeader > off) {
                    if (head.size() > 0) delegate.write(head.toByteArray())
                    delegate.write(b, off, endOfHeader - off)
                }

                headerDone = true
                headWritten = true
                return
            }

            head.write(b, off, len)

            var index = off
            val end = off + len

            while (index < end) {
                pushTail(b[index].toInt() and 0xFF)
                index++
            }

            if (tail == CRLFCRLF) finishHead()
        }

        private fun pushTail(b: Int) {
            tail = (tail shl 8) or (b and 0xFF)
        }

        private fun finishHead() {
            if (headerDone) return

            headerDone = true
            headWritten = true
            val bytes = head.toByteArray()
            delegate.write(bytes)
        }

        override fun flush() {
            if (headWritten) delegate.flush()
        }

        override fun close() = delegate.close()
    }

    /** Delegating output stream that tells writeHead the connection is closing after this response. */
    private class ConnectionOutput(private val delegate: OutputStream) : OutputStream() {
        @Volatile
        var closing = false

        /**
         * Whether the response currently being written may be gzip-compressed.
         *
         * Set from the request's `Accept-Encoding` for every request on this (possibly
         * keep-alive) connection, and never for a stream.
         */
        @Volatile
        var gzipAllowed = false

        /**
         * Set as soon as this request's response head has been written. A later failure must
         * not append a second HTTP response to an already-started body (e.g. a truncated
         * /exports download), so [routeGuarded] only writes 500 while this is false.
         */
        @Volatile
        var responseStarted = false

        override fun write(b: Int) = delegate.write(b)

        override fun write(b: ByteArray) = delegate.write(b)

        override fun write(b: ByteArray, off: Int, len: Int) = delegate.write(b, off, len)

        override fun flush() = delegate.flush()

        override fun close() = delegate.close()
    }

    private data class McpResource(
        val uri: String,
        val name: String,
        val description: String,
    )

    companion object {

    /**
     * RFC 9112 6.3: `Content-Length = 1*DIGIT`.
     *
     * Kotlin's `toLongOrNull` also accepts a leading '+' (and "-0"), which is not a legal
     * Content-Length; accepting it let two different spellings of the same length slip past
     * the duplicate-header check.
     */
    internal fun parseContentLengthHeader(raw: String?): Long? {
        if (raw == null || raw.isEmpty() || raw.any { it !in '0'..'9' }) return null

        return raw.toLongOrNull()
    }

    /** RFC 9112 7.6: a comma-separated list of connection options, compared as whole tokens. */
    internal fun parseConnectionTokens(raw: String?): List<String> = raw
        ?.split(',')
        ?.map { it.trim().lowercase(Locale.ROOT) }
        ?.filter { it.isNotEmpty() }
        .orEmpty()



    /**
     * A parsed request body, or the reason it was rejected.
     *
     * The nesting guard ([jsonNestingTooDeep]) and the parse are one pass over the text now:
     * every caller ran the guard itself and then called [parseJson], which ran the very same
     * character scan a second time on a body of up to [MAX_BODY_BYTES].
     */
    private fun parseJsonBody(body: String): JsonBody =
        parseMcpJsonBody(body, MAX_JSON_DEPTH)

    /**
     * Linear scan for JSON nested deeper than [MAX_JSON_DEPTH].
     *
     * A deeply nested body makes Gson's recursive parser (and a later `toString()` of the parsed
     * tree) overflow the stack; a StackOverflowError is an `Error`, so it escapes every
     * `catch (Exception)` in this file and used to kill the whole app process. Text inside a
     * string is skipped - a `{` in a log message is not nesting.
     */
        // Private ranges only: matches() is a full match, no anchors needed
        private val LAN_HOST = Regex(
            """(10\.\d{1,3}\.\d{1,3}\.\d{1,3}|192\.168\.\d{1,3}\.\d{1,3}|172\.(1[6-9]|2\d|3[01])\.\d{1,3}\.\d{1,3})""",
        )

        /** Newest protocol revision this server speaks (Streamable HTTP transport). */
        const val PROTOCOL_VERSION = McpProtocol.VERSION

        /** Revisions we can answer during initialize, newest first. */
        val SUPPORTED_PROTOCOL_VERSIONS = McpProtocol.SUPPORTED_VERSIONS

        /** Streamable HTTP session header, echoed on initialize and required afterwards. */
        const val HEADER_SESSION_ID = McpProtocol.HEADER_SESSION_ID

        const val SERVER_NAME = "LogFox"
        const val SERVER_VERSION = "2.0"

        private const val TOOL_SERVER_INFO = "server"
        private const val TOOL_NOTES = "notes"
        private const val TOOL_VIRTUAL_DISPLAY = "virtual_display"

        private const val CONTENT_TYPE_JSON_MIME = "application/json"

        private const val RESOURCE_STATUS = "logfox://status"
        private const val RESOURCE_BUFFER = "logfox://buffer"
        private const val RESOURCE_NOTES = "logfox://notes"
        private const val RESOURCE_VIRTUAL_DISPLAY = "logfox://virtual_display"

        /** Minimum gap between two `notifications/resources/updated` pushes (see the watcher). */
        private const val RESOURCE_UPDATE_MIN_INTERVAL_MS = 500L

        private const val NOTES_RESOURCE_LIMIT = 20
        private const val NOTES_RESOURCE_PREVIEW = 160

        /**
         * Resources are the "no tool call needed" path: the same payloads the tools return, but
         * cacheable and readable on demand instead of being pushed into every model turn.
         */
        private val RESOURCES = listOf(
            McpResource(
                uri = RESOURCE_STATUS,
                name = "status",
                description = "Server version, endpoints, request counters and the enabled filters",
            ),
            McpResource(
                uri = RESOURCE_BUFFER,
                name = "buffer",
                description = "Log buffer window: size, first_id, last_id (pass last_id as since_id)",
            ),
            McpResource(
                uri = RESOURCE_NOTES,
                name = "notes",
                description = "The 20 most recent notes, one line each",
            ),
            McpResource(
                uri = RESOURCE_VIRTUAL_DISPLAY,
                name = "virtual_display",
                description = "Whether the hidden virtual display is running, and its display id",
            ),
        )

        /** Body of the `/query` REST alias: the tool reads unless it is told to set. */
        private const val QUERY_GET_BODY = "{\"action\":\"get\"}"

        /** Body of the `/logs/clear` REST alias: `clear_logs` is the `clear` action of `logs`. */
        private const val CLEAR_LOGS_BODY = "{\"action\":\"clear\"}"

        /** The read action of the merged `logs` tool: the only one that can long-poll. */
        private const val ACTION_LOGS_READ = "read"

        private const val BEARER_PREFIX = "Bearer "

        private const val METHOD_OPTIONS = "OPTIONS"

        private const val TAG = "McpHttpServer"

        /** The only JSON-RPC envelope version this server speaks. */
        private const val JSONRPC_VERSION = "2.0"

        private const val METHOD_INITIALIZE = "initialize"
        private const val METHOD_PING = "ping"
        private const val METHOD_TOOLS_LIST = "tools/list"
        private const val METHOD_TOOLS_CALL = "tools/call"
        private const val METHOD_RESOURCES_LIST = "resources/list"
        private const val METHOD_RESOURCES_READ = "resources/read"
        private const val METHOD_RESOURCES_TEMPLATES_LIST = "resources/templates/list"
        private const val METHOD_RESOURCES_SUBSCRIBE = "resources/subscribe"
        private const val METHOD_RESOURCES_UNSUBSCRIBE = "resources/unsubscribe"
        private const val METHOD_PROMPTS_LIST = "prompts/list"
        private const val METHOD_PROMPTS_GET = "prompts/get"
        private const val METHOD_COMPLETION_COMPLETE = "completion/complete"
        private const val METHOD_LOGGING_SET_LEVEL = "logging/setLevel"
        private const val METHOD_NOTIFICATIONS_INITIALIZED = "notifications/initialized"
        private const val METHOD_NOTIFICATIONS_CANCELLED = "notifications/cancelled"

        /** Stateless discovery RPC of the 2026-07-28 revision (no initialize, no session). */
        private const val METHOD_SERVER_DISCOVER = McpProtocol.METHOD_SERVER_DISCOVER

        /** Request `_meta` keys / result `_meta` key of the 2026-07-28 revision. */
        private const val META_PROTOCOL_VERSION = McpProtocol.META_PROTOCOL_VERSION
        private const val META_SERVER_INFO = McpProtocol.META_SERVER_INFO

        /** Tools with no side effects: clients may auto-approve them (annotations.readOnlyHint). */
        private val READ_ONLY_TOOLS = setOf(
            "log_stats",
            "process_info",
            "server",
            "network",
            "ui_dump",
            "activity_chain",
            "pcap",
            "apk",
            "dex",
            "crashes",
        )

        /**
         * Tools that can drop or change user data: clients should ask the user first
         * (destructiveHint). `logs` carries the old `clear_logs` action, so it can no longer be
         * advertised as read-only and stays flagged here.
         */
        private val DESTRUCTIVE_TOOLS = setOf("logs", "notes", "query", "virtual_display")

        private const val EVENT_ENDPOINT = "endpoint"
        private const val EVENT_MESSAGE = "message"

        private const val CONTENT_TYPE_TEXT = "text/plain; charset=utf-8"
        private const val CONTENT_TYPE_JSON = "application/json; charset=utf-8"

        private const val STATUS_NOT_MODIFIED = "304 Not Modified"
        private const val IF_NONE_MATCH_HEADER = "if-none-match"

        /** Answers of the connection layer: malformed frames that never reach a handler. */
        private const val STATUS_BAD_REQUEST = "400 Bad Request"
        private const val STATUS_REQUEST_TIMEOUT = "408 Request Timeout"
        private const val STATUS_HEADER_TOO_LARGE = "431 Request Header Fields Too Large"
        private const val STATUS_VERSION_NOT_SUPPORTED = "505 HTTP Version Not Supported"

        /** `HTTP/1.0` and `HTTP/1.1` as packed by [parseHttpVersion]. */
        private const val HTTP_VERSION_1_0 = 10
        private const val HTTP_VERSION_1_1 = 11

        /** Empty lines tolerated before a request line (RFC 9112 2.2 asks for at least one). */
        private const val MAX_LEADING_BLANK_LINES = 2

        /** RFC 9110 tchar lookup: the only characters a method or a header name may contain. */
        private val TOKEN_CHARS = BooleanArray(128).also { table ->
            for (c in 'a'..'z') table[c.code] = true
            for (c in 'A'..'Z') table[c.code] = true
            for (c in '0'..'9') table[c.code] = true
            for (c in "!#$%&'*+-.^_`|~") table[c.code] = true
        }

        /** What this server accepts anywhere, for the Allow header of 204/405 answers. */
        private const val ALLOW_METHODS = "GET, HEAD, POST, DELETE, OPTIONS"

        /** Methods that reach the router at all: everything else is 405 without a lookup. */
        private val KNOWN_METHODS = setOf("GET", "HEAD", "POST", "DELETE", METHOD_OPTIONS)

        /** Body of the answers that carry none (204/202): one shared array instead of one each. */
        private val EMPTY_BYTES = ByteArray(0)

        /**
         * Below this the gzip header (10 B) + trailer (8 B) plus the client's inflate cost more
         * than the saving: /health, initialize and every error answer travel as-is.
         */
        private const val GZIP_MIN_BYTES = 4 * 1024

        private const val GZIP_BUFFER_BYTES = 8 * 1024

        /** A bigger staging buffer is not kept on the thread that happened to serve a big reply. */
        private const val GZIP_MAX_RETAINED_BYTES = 128 * 1024

        private val GZIP_HEADERS = mapOf(
            "Content-Encoding" to "gzip",
            "Vary" to "Accept-Encoding",
        )

        /** Says "this answer depends on Accept-Encoding" so a cache never mixes variants. */
        private val VARY_ACCEPT_ENCODING = mapOf("Vary" to "Accept-Encoding")

        /**
         * Appended to the ETag of the gzip representation.
         *
         * One validator for two different byte streams let a shared cache answer a request with
         * the other variant's body; a suffix keeps them apart while staying a valid strong tag.
         */
        private const val GZIP_ETAG_SUFFIX = "-gzip"

        /**
         * Gzip staging buffer, shared by every server instance (the IO pool is process-wide).
         *
         * The value is cleared again when a response was big enough to grow it past
         * [GZIP_MAX_RETAINED_BYTES], so a single huge tool result does not pin a megabyte on an
         * IO thread forever.
         */
        private val gzipBuffer: ThreadLocal<ByteArrayOutputStream> =
            ThreadLocal.withInitial<ByteArrayOutputStream> { ByteArrayOutputStream(GZIP_BUFFER_BYTES) }

        /** 64-bit FNV-1a: offset basis, written as a signed long to avoid unsigned literals. */
        private const val FNV_OFFSET_BASIS = -3750763034362895579L
        private const val FNV_PRIME = 1099511628211L

        private const val SSE_KEEPALIVE_MS = 15_000L

        /** Upper bound of one SSE stream: a non-reading client cannot hold a stream slot forever. */
        const val STREAM_MAX_LIFETIME_MS = 30 * 60 * 1000L

        /** Longest a buffered log event may sit before being flushed. */
        private const val SSE_FLUSH_INTERVAL_MS = 100L

        /** Flush immediately after this many events, so huge bursts never fill the whole buffer. */
        private const val SSE_BATCH_MAX_EVENTS = 128

        private const val SSE_BUFFER_BYTES = 16 * 1024

        private val MESSAGE_PREFIX_BYTES = "event: message\ndata: ".toByteArray()
        private val SSE_END_BYTES = "\n\n".toByteArray()

        /**
         * Char forms used by the /logs writer, which encodes straight into the buffer.
         *
         * `event: message\nid: <log line id>\ndata: <json>\n\n`: the id is what an SSE client
         * sends back as Last-Event-ID after a reconnect (see handleLogsSse).
         */
        private const val EVENT_MESSAGE_ID_PREFIX_TEXT = "event: message\nid: "
        private const val EVENT_DATA_PREFIX_TEXT = "\ndata: "
        private const val SSE_END_TEXT = "\n\n"
        private const val LAST_EVENT_ID_HEADER = "last-event-id"
        private const val SSE_KEEPALIVE_TEXT = ": keepalive  \n\n"

        /** How many lines one `/logs` stream buffers before it starts dropping and reporting. */
        private const val LOGS_STREAM_BUFFER_LINES = 1024

        /** `event: dropped` carries {"count":N}: how many lines the buffer had to lose. */
        private const val EVENT_DROPPED_PREFIX_TEXT = "event: dropped\ndata: {\"count\":"
        private const val EVENT_DROPPED_SUFFIX_TEXT = "}\n\n"

        /** In-channel marker (singleton reference, zero per-line boxing/allocation) for cursor resets. */
        private val LOGS_RESET_SENTINEL: Any = Any()

        /** Sent on cross-generation cursor reset: `{"reset":true}` followed by the current window. */
        private const val EVENT_RESET_TEXT = "event: reset\ndata: {\"reset\":true}\n\n"
        private val SSE_KEEPALIVE_BYTES = SSE_KEEPALIVE_TEXT.toByteArray(Charsets.UTF_8)
        const val MAX_CONCURRENT_STREAMS = 8

        /** Longest a request may wait for a free execution slot before it is rejected. */
        private const val QUEUE_TIMEOUT_MS = 15_000L

        /** Wall-clock budget for reading a whole request head (slowloris protection). */
        private const val HEADER_PHASE_TIMEOUT_MS = 8_000L

        /** Beyond this a HEAD response head is considered pathological and is not buffered. */
        private const val MAX_HEADERS_BYTES_FOR_HEAD = 64 * 1024

        /** Wall-clock budget for reading the request body (slow-send protection). */
        private const val BODY_PHASE_TIMEOUT_MS = 8_000L

        /** "\r\n\r\n" packed into an Int by [HeadOnlyOutputStream]. */
        private const val CRLFCRLF = 0x0D0A0D0A

        /** Whole-request budget; a stuck tool must not pin a request permit forever. */
        private const val REQUEST_TIMEOUT_MS = 30_000L

        /**
         * `virtual_display` start deploys the host jar over Shizuku, launches it, waits for its
         * state file and may fall back to the legacy jar; on a slow device that takes longer
         * than the default budget, and a timeout cancels the start (stopping the host it just
         * launched). 120 s covers the worst case measured on the adaptive -> legacy path.
         */
        private const val VIRTUAL_DISPLAY_TIMEOUT_MS = 120_000L

        /** Above the longest tool budget: a client that stops reading cannot pin a permit forever. */
        private const val WRITE_DEADLINE_MS = 125_000L

        private fun toolTimeoutMs(name: String?): Long =
            if (name == TOOL_VIRTUAL_DISPLAY) VIRTUAL_DISPLAY_TIMEOUT_MS else REQUEST_TIMEOUT_MS

        /** JSON-RPC `tools/call` name, for the per-tool timeout (null for every other method). */
        private fun rpcToolName(message: JsonObject): String? {
            val params = message.get("params") as? JsonObject ?: return null
            val name = params.get("name") ?: return null
            return if (name.isJsonPrimitive) name.asString else null
        }

        /** Total bytes of request line + headers; 100 headers of 8 KB would be 800 KB per request. */
        private const val MAX_HEADER_BYTES = 32 * 1024

        /** Sent instead of a bare EOF when every client slot is busy. */
        private val SERVICE_BUSY_RESPONSE_BYTES =
            "HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray()

        /** Hard cap on the JSON content blocks of one tool result, in UTF-8 bytes (~512 KB). */
        private const val MAX_CONTENT_BYTES = 512 * 1024

        /** `{"type":"text","text":""}`: wrapper bytes charged on top of the escaped text. */
        private const val TEXT_BLOCK_WRAPPER_BYTES = 25

        /** Envelope keys/commas/braces around `content` and `structuredContent`/`data`. */
        private const val STRUCTURED_ENVELOPE_OVERHEAD_BYTES = 48

        /**
         * How big the `outputSchema` skeleton that replaces an over-budget structured payload may
         * be. Well below any real payload: a skeleton is a handful of empty fields.
         */
        private const val MAX_STRUCTURED_SKELETON_BYTES = 4 * 1024

        /** Marker of a structured payload that was replaced by its skeleton. */
        private const val STRUCTURED_TRUNCATED_FIELD = "truncated"

        /** Cap on the up-front JSON buffer: a huge payload must not be reserved twice. */
        private const val MAX_JSON_PREALLOC_BYTES = 2 * 1024 * 1024

        /** Deepest JSON nesting accepted in a request body (a stack-overflow guard). */
        private const val MAX_JSON_DEPTH = 32

        const val MAX_CLIENTS = 32
        const val MAX_CONCURRENT_REQUESTS = 16

        /** Global non-blocking pending queue cap for `/messages` POSTs (429 + Retry-After above it). */
        private const val MAX_PENDING_MESSAGES = 64

        /** Per-session cap on pending `/messages` POSTs (serial clients use 1-4). */
        private const val MAX_PENDING_PER_SESSION = 16

        /**
         * Work threads (tools, resource reads, REST aliases) out of the shared IO pool.
         *
         * Equal to [MAX_CONCURRENT_REQUESTS]: a full request budget can now really run at the
         * same time. With 8, 16 admitted requests queued behind each other, and 8 idle
         * keep-alive sockets pinned the whole view (see ioDispatcher).
         */
        private const val IO_PARALLELISM = MAX_CONCURRENT_REQUESTS

        /**
         * Connection threads: the per-connection request loop that sits in a blocking `read()`.
         * One thread per accepted connection - a connection never needs two - so [MAX_CLIENTS]
         * idle sockets can wait at the same time without touching the work budget.
         *
         * Thread budget: `Dispatchers.IO` tops out at max(64, cores) threads and the three views
         * are disjoint: 16 (work) + 32 (connections) + 1 (accept) = 49 < 64. The server can
         * therefore neither starve the app's IO work nor deadlock itself.
         */
        private const val CONNECTION_PARALLELISM = MAX_CLIENTS

        /** Long waits (read_logs with wait_ms / mode=live) that may sleep at the same time. */
        private const val MAX_CONCURRENT_LONG_POLLS = 4

        /**
         * How long a client may make no write progress before its socket is closed.
         *
         * Three times [SSE_KEEPALIVE_MS]: an idle stream still writes a keepalive every 15 s, so
         * a healthy stream never comes close - only a client that stopped reading does.
         */
        private const val WRITE_STALL_MS = 45_000L

        /** How often a stream checks whether its writes are still making progress. */
        private const val WRITE_STALL_TICK_MS = 5_000L

        /** Socket read window of one connection ([HttpInput]). */
        private const val HTTP_INPUT_BUFFER_BYTES = 8 * 1024

        /** Up-front size of the byte buffer behind one header line. An HTTP head line is short. */
        private const val LINE_INITIAL_BYTES = 128

        /**
         * Bounds the *next* blocking read by what is left of `deadlineAt`.
         *
         * A socket read timeout only fires between reads: arming `soTimeout` with the remaining
         * budget of the phase makes the read itself fail when the budget runs out, so a trickle
         * can no longer stretch a header/body phase beyond its deadline.
         *
         * A deadline that has already passed gives a negative `remaining`; it clamps to 1 ms
         * (soTimeout = 0 means "wait forever" on a socket, which would be the opposite of what
         * is wanted here) and the read fails at once instead of blocking again.
         */
        private fun armReadDeadline(socket: Socket, deadlineAt: Long) {
            val remaining = deadlineAt - SystemClock.elapsedRealtime()

            runCatching {
                socket.soTimeout = remaining.coerceIn(1L, SOCKET_TIMEOUT_MS.toLong()).toInt()
            }
        }

        /** Bounded wait for the buffered line count reported by /health. */
        private const val HEALTH_BUFFER_LOOKUP_MS = 250L

        /** Bounded wait for the `server_info` payload behind `logfox://status`. */
        private const val SERVER_INFO_LOOKUP_MS = 2_000L

        /**
         * Suffixes `export_logs` writes and `GET /exports/<name>` serves: `.log` is the txt
         * export, `.csv` / `.json` the structured ones.
         */
        private val EXPORT_SUFFIXES = listOf(".log", ".csv", ".json")
        private const val MAX_EXPORT_NAME_CHARS = 80

        /** Copy chunk of one export download: 64 KB turns a 16 MB file into 256 writes. */
        private const val EXPORT_COPY_BUFFER_BYTES = 64 * 1024

        /**
         * Wall-clock budget of one export download, below [WRITE_DEADLINE_MS] so the transfer
         * stops by itself (with a log) instead of the socket being closed under it.
         */
        private const val EXPORT_COPY_DEADLINE_MS = 30_000L

        /** Exports are the user's own log data: never cached by a proxy or a browser. */
        private const val EXPORT_CACHE_CONTROL = "no-store"

        /** Only these file names may be downloaded from /exports (no separators, no `..`). */
        private val EXPORT_NAME = Regex("[A-Za-z0-9._-]+")

        /** Quoted JSON-RPC method names, used to tell metadata calls from real work. */

        /** `tools/list` / `GET /tools?detail=` levels. */
        private const val TOOLS_DETAIL_FULL = "full"
        private const val TOOLS_DETAIL_BRIEF = "brief"
        private const val TOOLS_DETAIL_NAMES = "names"

        /** Markers of a read_logs call that blocks waiting for output. */

        /** The merged logs tool (its `read` action is the old `read_logs`). */
        private const val TOOL_READ_LOGS = "logs"

        /** `read_logs(mode="live")` streams instead of returning a window. */
        private const val READ_LOGS_MODE_LIVE = "live"

        /** How long a resource read may reuse the last notes listing. */
        private const val RESOURCE_CACHE_MS = 2_000L

        /** ~2.2 MB of image data, base64. A preview is downscaled well below this. */
        private const val MAX_IMAGE_CHARS = 3_000_000
        // Every request this server understands is small: a tool call carries a handful of
        // arguments, query/set carries one string. The old 16 MB limit still allowed 32
        // authenticated-but-hostile clients to make the app reserve 512 MB at once; 1 MB is
        // far above any legitimate payload.
        private const val MAX_BODY_BYTES = 1024 * 1024
        private const val MAX_HEADERS = 100
        private const val MAX_LINE_BYTES = 8 * 1024
        private const val MAX_REQUEST_ID_CHARS = 64
        private const val SOCKET_TIMEOUT_MS = 15_000

        /**
         * Requests served on one keep-alive connection before it is dropped.
         *
         * Keeps a single client from pinning a socket (and the coroutine behind it) forever while
         * still covering the realistic polling bursts an assistant generates.
         */
        private const val MAX_REQUESTS_PER_CONNECTION = 128
        private const val CHANNEL_SEND_TIMEOUT_MS = 10_000L

        /** Upper bound on queued SSE responses per session (the queue is byte-bounded below). */
        private const val SESSION_QUEUE_MAX_MESSAGES = 16

        /**
         * Memory a session's response queue may pin, in UTF-16 bytes (a String is 2 bytes/char).
         *
         * 16 slots x MAX_CONTENT_BYTES per session meant ~8 MB per stream and ~64 MB for the 8
         * allowed streams: a client that simply never read its SSE stream could hold that.
         */
        private const val SESSION_QUEUE_MAX_BYTES = 2 * 1024 * 1024

        private val ENDPOINTS = listOf(
            Triple("/sse", "GET", "MCP SSE transport"),
            Triple("/messages?sessionId=xxx", "POST", "MCP JSON-RPC"),
            Triple("/logs", "GET", "SSE log stream (optional level=, tag= filters)"),
            Triple("/logs/clear", "POST", "Alias of tool clear_logs"),
            Triple("/query", "GET", "Alias of tool query {action:get}"),
            Triple("/query/set", "POST", "Alias of tool query {action:set} (raw body or {\"query\": ...})"),
            Triple("/filters", "GET", "Alias of tool server_info (its filters field is the old get_filters answer)"),
            Triple("/tools", "GET", "List tools"),
            Triple("/tools/{name}/call", "POST", "Call tool"),
            Triple("/exports/{name}", "GET", "Download a file written by export_logs"),
            Triple("/mcp", "POST", "Streamable HTTP JSON-RPC (Mcp-Session-Id from initialize)"),
            Triple(
                "/mcp",
                "GET",
                "SSE stream of server -> client notifications (requires Mcp-Session-Id, Accept: text/event-stream)",
            ),
            Triple("/mcp", "DELETE", "End the Streamable HTTP session"),
            Triple("/", "GET", "Same help document as /help"),
            Triple("/health", "GET", "Health check (counters, queue limits, dropped lines)"),
            Triple("/help", "GET", "This help"),
        )
    }
}

/** Marker emitted by select when the peer closes the TCP socket. */
private object PeerDisconnected
