package com.f0x1d.logfox.mcp.impl

import kotlinx.coroutines.channels.Channel
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * One Streamable HTTP session (`POST /mcp` + `GET /mcp` SSE push stream).
 *
 * A session only ever receives JSON-RPC notifications over its push stream (tool responses
 * are returned directly on the HTTP response of the `tools/call` POST), so an over-budget
 * notification is simply dropped and counted — never turned into a bogus `id:null` error
 * frame on the stream.
 */
internal class McpSession(
    val id: String,
    val negotiatedProtocol: String,
) {
    /** One already-serialised UTF-8 payload; [payload] is written to the SSE socket as-is. */
    class QueuedResponse(val payload: ByteArray)

    val subscribedResources: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Opt-in RFC 5424 threshold from `logging/setLevel` (null = no log push). */
    @Volatile
    var logLevel: String? = null

    private val closed = AtomicBoolean(false)
    private val getStreamOpen = AtomicBoolean(false)
    private val queuedBytes = AtomicInteger(0)

    /** Push queue of pre-encoded SSE payloads. Bounded in bytes by [SESSION_QUEUE_MAX_BYTES]. */
    val channel = Channel<QueuedResponse>(capacity = SESSION_QUEUE_MAX_MESSAGES)

    val isClosed: Boolean get() = closed.get()

    fun tryAcquireGetStream(): Boolean = !closed.get() && getStreamOpen.compareAndSet(false, true)

    fun releaseGetStream() {
        getStreamOpen.set(false)
    }

    /** Non-blocking, byte-budgeted notification enqueue. Returns false when dropped. */
    fun offer(payload: ByteArray): Boolean {
        if (closed.get()) return false

        val cost = payload.size
        if (!reserve(cost)) return false

        val sent = channel.trySend(QueuedResponse(payload))
        if (sent.isSuccess) return true

        release(cost)
        return false
    }

    fun release(bytes: Int) {
        queuedBytes.updateAndGet { (it - bytes).coerceAtLeast(0) }
    }

    private fun reserve(bytes: Int): Boolean {
        while (true) {
            val current = queuedBytes.get()
            if (current + bytes > SESSION_QUEUE_MAX_BYTES) return false
            if (queuedBytes.compareAndSet(current, current + bytes)) return true
        }
    }

    fun close() {
        if (closed.compareAndSet(false, true)) {
            channel.close()
        }
    }

    companion object {
        const val SESSION_QUEUE_MAX_MESSAGES = 64

        /** Maximum UTF-8 bytes queued for a session whose reader is not keeping up (2 MB). */
        const val SESSION_QUEUE_MAX_BYTES = 2 * 1024 * 1024
    }
}
