package com.f0x1d.logfox.feature.logging.impl.vdisplay

import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.sync.Mutex
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicInteger

class VirtualDisplayStreamHubTest {

    @Test
    fun `length prefixed frame reader handles short reads and rejects bad lengths and truncated bodies`() {
        val f1 = byteArrayOf(1, 2, 3, 4)
        val f2 = byteArrayOf(9, 8)
        val blob = frameBytes(f1) + frameBytes(f2)

        val trickle = object : InputStream() {
            var pos = 0
            override fun read(): Int = if (pos < blob.size) blob[pos++].toInt() and 0xFF else -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (pos >= blob.size) return -1
                // At most 2 bytes per call to exercise partial-read loops.
                val n = minOf(2, len, blob.size - pos)
                System.arraycopy(blob, pos, b, off, n)
                pos += n
                return n
            }
        }

        assertArrayEquals(f1, readLengthPrefixedFrame(trickle, 1024))
        assertArrayEquals(f2, readLengthPrefixedFrame(trickle, 1024))
        assertNull(readLengthPrefixedFrame(trickle, 1024))

        // Zero and negative lengths rejected without allocating.
        assertNull(readLengthPrefixedFrame(byteArrayInputOf(0, 0, 0, 0), 1024))
        assertNull(readLengthPrefixedFrame(byteArrayInputOf(0xFF, 0xFF, 0xFF, 0xFF), 1024))
        assertNull(readLengthPrefixedFrame(byteArrayInputOf(0, 0, 0x10, 0), 1024)) // exceeds cap 1024

        // Truncated body -> null.
        val truncated = byteArrayOf(0, 0, 0, 10, 1, 2, 3)
        assertNull(readLengthPrefixedFrame(java.io.ByteArrayInputStream(truncated), 1024))
    }

    private fun byteArrayInputOf(vararg bytes: Int) = java.io.ByteArrayInputStream(
        ByteArray(bytes.size) { bytes[it].toByte() },
    )

    private fun frameBytes(payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        val n = payload.size
        out.write(byteArrayOf((n ushr 24).toByte(), (n ushr 16).toByte(), (n ushr 8).toByte(), n.toByte()))
        out.write(payload)
        return out.toByteArray()
    }

    @Test
    fun `two concurrent subscribers share one FIFO reader and flow completes when generation ends`() = runBlocking {
        withTimeout(8_000L) {
            val pipes = mutableListOf<FakePipe>()
            val markerWrites = java.util.Collections.synchronizedList(mutableListOf<Int>())
            val markerRemovals = AtomicInteger(0)

            val hub = VirtualDisplayStreamHub(
                ioDispatcher = kotlinx.coroutines.Dispatchers.IO,
                markerMutex = Mutex(),
                firstFrameTimeoutMs = 1_000,
                idleTimeoutMs = 5_000,
                writeMarker = { width -> markerWrites.add(width) },
                openReader = {
                    val pipe = FakePipe()
                    synchronized(pipes) { pipes.add(pipe) }
                    VirtualDisplayStreamHub.Reader(pipe, pipe::close)
                },
                removeMarker = { markerRemovals.incrementAndGet() },
            )

            val p1 = byteArrayOf(10, 20, 30)
            val p2 = byteArrayOf(40, 50)

            val first = async { hub.stream(480).take(2).toList() }
            delay(80)
            val second = async { hub.stream(720).take(2).toList() }

            // Wait until both are attached, then push 2 frames into the single pipe.
            var waited = 0
            while ((hub.activeSubscriberCount() < 2 || !synchronized(pipes) { pipes.isNotEmpty() }) && waited < 100) {
                delay(10)
                waited++
            }
            assertEquals(2, hub.activeSubscriberCount())
            assertEquals(1, synchronized(pipes) { pipes.size })

            val pipe = synchronized(pipes) { pipes[0] }
            pipe.feed(frameBytes(p1))
            delay(80)
            pipe.feed(frameBytes(p2))

            val firstFrames = first.await()
            val secondFrames = second.await()
            assertEquals(2, firstFrames.size)
            assertEquals(2, secondFrames.size)
            assertArrayEquals(p1, firstFrames[0])
            assertArrayEquals(p2, firstFrames[1])
            assertArrayEquals(p1, secondFrames[0])
            assertArrayEquals(p2, secondFrames[1])

            // Last unsubscribe tears the single reader down and removes the marker promptly.
            var cleanWait = 0
            while (hub.activeSubscriberCount() > 0 && cleanWait < 100) {
                delay(10)
                cleanWait++
            }
            // Give the generation's NonCancellable teardown a moment to remove the marker
            // after both collectors finished `take(2)` (flow completion triggers detach).
            var markerWait = 0
            while (markerRemovals.get() == 0 && markerWait < 200) {
                delay(10)
                markerWait++
            }
            assertEquals(0, hub.activeSubscriberCount())
            assertEquals(1, markerRemovals.get())
            assertEquals(listOf(480), markerWrites.toList())
        }
    }

    @Test
    fun `upstream EOF completes subscriber flow instead of hanging open`() = runBlocking {
        withTimeout(5_000L) {
            val hub = VirtualDisplayStreamHub(
                ioDispatcher = kotlinx.coroutines.Dispatchers.IO,
                markerMutex = Mutex(),
                firstFrameTimeoutMs = 500,
                idleTimeoutMs = 1_000,
                writeMarker = {},
                openReader = {
                    val pipe = FakePipe()
                    pipe.close() // immediate EOF
                    VirtualDisplayStreamHub.Reader(pipe) {}
                },
                removeMarker = {},
            )

            val result = async { hub.stream(480).toList() }
            // The Flow itself completes on generation end; cancel after completion arrives.
            // With an immediate EOF it never delivers a frame and simply ends empty.
            assertTrue(result.await().isEmpty())
        }
    }

    private class FakePipe : InputStream() {
        private val queue = LinkedBlockingQueue<ByteArray>()
        @Volatile private var closed = false
        private var current: ByteArray = ByteArray(0)
        private var offset = 0

        fun feed(bytes: ByteArray) {
            if (!closed) queue.offer(bytes)
        }

        override fun close() {
            if (!closed) {
                closed = true
                queue.offer(EOF)
            }
        }

        private fun fill(): Boolean {
            while (offset >= current.size) {
                val next = queue.poll(3, java.util.concurrent.TimeUnit.SECONDS) ?: return false
                if (next === EOF) return false
                current = next
                offset = 0
            }
            return true
        }

        override fun read(): Int {
            val b = ByteArray(1)
            val n = read(b, 0, 1)
            return if (n < 0) -1 else b[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (!fill()) return -1
            val n = minOf(len, current.size - offset)
            System.arraycopy(current, offset, b, off, n)
            offset += n
            return n
        }

        companion object {
            val EOF = ByteArray(1) { -1 }
        }
    }
}
