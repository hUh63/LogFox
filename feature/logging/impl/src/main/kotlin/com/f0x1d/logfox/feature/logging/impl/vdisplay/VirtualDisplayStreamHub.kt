package com.f0x1d.logfox.feature.logging.impl.vdisplay

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * One shared FIFO reader per virtual display, fanning frames out to every active subscriber.
 *
 * A named pipe (FIFO) load-balances bytes across its readers: two concurrent `cat` processes
 * each receive *parts* of the stream, which shreds the 4-byte length-prefixed JPEG framing for
 * both callers. The hub guarantees at most one `cat` reader exists at a time and fans its
 * decoded frames out to every active collector.
 *
 * Lifecycle contract (used by the preview screen's fallback/backoff loop): each subscriber's
 * [stream] completes when the generation it joined ends (EOF, first-frame timeout, stalled
 * reader, last subscriber leaving or host error). Generations are serialised by
 * [generationMutex] so generation N's reader teardown and marker removal always finish before
 * generation N+1 writes a new marker.
 */
internal class VirtualDisplayStreamHub(
    private val ioDispatcher: CoroutineDispatcher,
    private val markerMutex: Mutex,
    private val blockingDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val maxFrameBytes: Int = DEFAULT_MAX_FRAME_BYTES,
    private val firstFrameTimeoutMs: Long = DEFAULT_FIRST_FRAME_TIMEOUT_MS,
    private val idleTimeoutMs: Long = DEFAULT_IDLE_TIMEOUT_MS,
    private val writeMarker: suspend (width: Int) -> Unit,
    private val openReader: suspend () -> Reader?,
    private val removeMarker: suspend () -> Unit,
) {
    /** An open FIFO pipe (`input`) plus how to kill its reader process (`destroy`). */
    class Reader(val input: InputStream, val destroy: () -> Unit)

    private class Subscriber(
        val id: Long,
        val requestedWidth: Int,
        val frames: Channel<ByteArray> = Channel(Channel.CONFLATED),
    )

    private class Generation(
        val id: Long,
        val width: Int,
        val subscribers: LinkedHashSet<Subscriber> = LinkedHashSet(),
        val closing: AtomicBoolean = AtomicBoolean(false),
        val done: CompletableDeferred<Unit> = CompletableDeferred(),
        var job: Job? = null,
    )

    private val lock = Any()
    private val nextSubscriberId = AtomicLong(1L)
    private val nextGenerationId = AtomicLong(1L)
    private val subscribers = LinkedHashMap<Long, Subscriber>()

    /** Serialises whole stream generations so marker removal of N never races marker write of N+1. */
    private val generationMutex = Mutex()
    private val hubScope = CoroutineScope(SupervisorJob() + ioDispatcher)

    @Volatile
    private var current: Generation? = null

    /** Number of currently attached collectors (used to protect live markers from cleanup). */
    fun activeSubscriberCount(): Int = synchronized(lock) { subscribers.size }

    /** Removes a leftover stream marker only when nobody is subscribed, atomically with attach. */
    suspend fun clearStaleMarkerIfIdle() {
        markerMutex.withLock {
            if (activeSubscriberCount() > 0) return@withLock
            removeMarker()
        }
    }

    fun stream(width: Int): Flow<ByteArray> = channelFlow {
        val sub = Subscriber(nextSubscriberId.getAndIncrement(), normalizeStreamWidth(width))
        val generation = attach(sub)

        val forwarder = launch {
            try {
                for (frame in sub.frames) {
                    send(frame)
                }
            } catch (_: ClosedSendChannelException) {
                // Collector cancelled while a frame was being sent.
            }
        }

        try {
            generation.done.await()
        } finally {
            // Non-suspending cleanup first: on downstream `take(n)` cancellation, any
            // suspending join() in a cancelled coroutine would throw before detaching.
            detach(sub, generation)
            forwarder.cancel()
        }
    }

    private fun attach(sub: Subscriber): Generation {
        val generation: Generation
        synchronized(lock) {
            subscribers[sub.id] = sub
            val live = current?.takeIf { !it.closing.get() }
            generation = if (live != null) {
                live.subscribers.add(sub)
                live
            } else {
                createGenerationLocked().also { it.subscribers.add(sub) }
            }
        }
        return generation
    }

    private fun createGenerationLocked(): Generation {
        val width = effectiveStreamWidth(subscribers.values.map { it.requestedWidth })
        val generation = Generation(nextGenerationId.getAndIncrement(), width)
        current = generation
        generation.job = hubScope.launch { runGeneration(generation) }
        return generation
    }

    private fun detach(sub: Subscriber, generation: Generation) {
        sub.frames.close()
        synchronized(lock) {
            subscribers.remove(sub.id)
            generation.subscribers.remove(sub)
        }
    }

    private suspend fun runGeneration(generation: Generation) {
        generationMutex.withLock {
            var reader: Reader? = null
            var pump: Job? = null
            try {
                val hasSubscribers = synchronized(lock) { generation.subscribers.isNotEmpty() }
                if (!hasSubscribers) return@withLock

                markerMutex.withLock {
                    writeMarker(generation.width)
                }

                val opened = openReader() ?: return@withLock
                reader = opened
                currentCoroutineContext().ensureActive()

                // CONFLATED all the way from pipe reader to subscriber: when decoding is slower
                // than encoding, dropping the OLDEST queued frame (and replacing the slot with
                // the newest one) keeps latency bounded. A buffered channel with trySend did
                // the opposite — kept stale frames and dropped fresh ones.
                val frames = Channel<ByteArray>(Channel.CONFLATED)
                val lastFrameAt = AtomicLong(monotonicMs())
                // Detached SupervisorJob so teardown can close the pipe BEFORE joining pump:
                // a blocking pipe read ignores coroutine cancellation until the fd is closed.
                val pumpScope = CoroutineScope(SupervisorJob() + blockingDispatcher)
                pump = pumpScope.launch {
                    try {
                        while (isActive) {
                            val frame = readLengthPrefixedFrame(opened.input, maxFrameBytes) ?: break
                            lastFrameAt.set(monotonicMs())
                            frames.trySend(frame)
                        }
                    } catch (closed: Exception) {
                        if (closed is CancellationException) throw closed
                        // Pipe closed by teardown: normal end of stream.
                    } finally {
                        frames.close()
                    }
                }

                val first: ByteArray? = try {
                    select {
                        frames.onReceive { it }
                        onTimeout(firstFrameTimeoutMs) { null }
                    }
                } catch (_: ClosedReceiveChannelException) {
                    null
                }
                if (first == null) return@withLock

                fanOut(generation, first)

                while (currentCoroutineContext().isActive) {
                    // Short select tick instead of a separate watchdog coroutine: checks
                    // last-unsubscribe teardown and idle silence without extra threads.
                    val next: ByteArray? = try {
                        select {
                            frames.onReceive { it }
                            onTimeout(TICK_MS) { null }
                        }
                    } catch (_: ClosedReceiveChannelException) {
                        break
                    }

                    if (synchronized(lock) { generation.subscribers.isEmpty() }) break
                    if (next != null) {
                        fanOut(generation, next)
                    } else if (monotonicMs() - lastFrameAt.get() >= idleTimeoutMs) {
                        // Host heartbeats a static screen every 700 ms; silence past
                        // idleTimeoutMs means the producer stopped.
                        break
                    }
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (throwable: Throwable) {
                Timber.w(throwable, "Virtual display stream generation %d ended early", generation.id)
            } finally {
                generation.closing.set(true)
                withContext(NonCancellable) {
                    // Close fd and kill the process first: unblocks pump's native read().
                    runCatching { reader?.destroy?.invoke() }
                    runCatching { reader?.input?.close() }
                    pump?.let { job ->
                        job.cancel()
                        kotlinx.coroutines.withTimeoutOrNull(1_000L) { job.join() }
                    }
                    runCatching { markerMutex.withLock { removeMarker() } }
                }
                synchronized(lock) {
                    if (current === generation) current = null
                    generation.subscribers.forEach { it.frames.close() }
                    generation.subscribers.clear()
                }
                generation.done.complete(Unit)
            }
        }
    }

    private fun fanOut(generation: Generation, frame: ByteArray) {
        synchronized(lock) {
            generation.subscribers.forEach { it.frames.trySend(frame) }
        }
    }

    private fun monotonicMs(): Long = System.nanoTime() / 1_000_000L

    companion object {
        const val DEFAULT_MAX_FRAME_BYTES = 4 * 1024 * 1024
        const val DEFAULT_FIRST_FRAME_TIMEOUT_MS = 2_500L
        const val DEFAULT_IDLE_TIMEOUT_MS = 5_000L
        private const val TICK_MS = 200L

        const val MIN_STREAM_WIDTH = 120
        const val MAX_STREAM_WIDTH = 1_080

        /** A requested width of <= 0 uses the default; out-of-range values are clamped. */
        fun normalizeStreamWidth(width: Int, defaultWidth: Int = 720): Int =
            if (width <= 0) defaultWidth else width.coerceIn(MIN_STREAM_WIDTH, MAX_STREAM_WIDTH)

        /** Shared width for one FIFO reader: the widest active subscriber wins. */
        fun effectiveStreamWidth(widths: Collection<Int>, defaultWidth: Int = 720): Int {
            val active = widths.filter { it > 0 }
            return if (active.isEmpty()) defaultWidth else active.max().coerceIn(MIN_STREAM_WIDTH, MAX_STREAM_WIDTH)
        }
    }
}

/**
 * Reads one `[4-byte big-endian length][JPEG]` frame, or null on clean EOF / truncated body /
 * invalid length. Pure JVM code so the framing contract is unit-testable without Android.
 */
internal fun readLengthPrefixedFrame(input: InputStream, maxFrameBytes: Int): ByteArray? {
    val header = ByteArray(4)
    if (!readFullyBlocking(input, header)) return null

    val length = ((header[0].toInt() and 0xFF) shl 24) or
        ((header[1].toInt() and 0xFF) shl 16) or
        ((header[2].toInt() and 0xFF) shl 8) or
        (header[3].toInt() and 0xFF)

    if (length <= 0 || length > maxFrameBytes) return null

    val frame = ByteArray(length)
    return if (readFullyBlocking(input, frame)) frame else null
}

private fun readFullyBlocking(input: InputStream, buffer: ByteArray): Boolean {
    var offset = 0
    var zeroReads = 0
    while (offset < buffer.size) {
        val count = try {
            input.read(buffer, offset, buffer.size - offset)
        } catch (closed: IOException) {
            return false
        }
        if (count < 0) return false
        if (count == 0) {
            if (Thread.currentThread().isInterrupted || ++zeroReads > 64) return false
            continue
        }
        zeroReads = 0
        offset += count
    }
    return true
}
