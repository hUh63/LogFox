package com.f0x1d.logfox.pcap

import java.io.ByteArrayOutputStream

/**
 * TCP reassembly of one capture, and the HTTP transactions found in what was reassembled.
 *
 * A connection is keyed by the unordered pair of its endpoints, so a stream keeps working no
 * matter which direction of it the capture happened to record first, and both directions are
 * reassembled independently: out-of-order segments are held (bounded) until the gap in front of
 * them is filled, duplicates and overlaps are trimmed against what was already delivered, and a
 * segment that arrives long after its gap was given up on simply starts a new run.
 *
 * Memory is bounded on four axes because a capture is external input: the number of streams
 * ([maxStreams]), the payload reassembled per stream ([maxStreamBytesPerStream]), the bytes held
 * out of order ([maxPendingBytesTotal] for the whole capture) and the bytes kept for the HTTP
 * preview ([maxPreviewBytesTotal]). Nothing here can grow with the size of the file.
 */
internal class PcapTcpTracker(
    private val maxStreams: Int,
    private val maxStreamBytesPerStream: Int,
    private val maxPreviewPerDirection: Int = MAX_PREVIEW_PER_DIRECTION,
    private val maxPreviewBytesTotal: Int = MAX_PREVIEW_BYTES_TOTAL,
    private val maxPendingBytesTotal: Int = MAX_PENDING_BYTES_TOTAL,
) {

    class TrackerResult(
        val streams: List<PcapTcpStream>,
        val http: List<PcapHttpTransaction>,
    )

    /** Connections that could not be tracked because the stream limit was already reached. */
    var droppedStreams: Int = 0
        private set

    private val streams = LinkedHashMap<StreamKey, Stream>()

    private var totalPreviewBytes = 0

    private var totalPendingBytes = 0

    fun onSegment(
        timestampMs: Long,
        source: PcapTcpEndpoint,
        destination: PcapTcpEndpoint,
        sequence: Long,
        flags: Int,
        payload: ByteArray,
        payloadOffset: Int,
        payloadLength: Int,
    ) {
        val key = StreamKey.of(source, destination)
        var stream = streams[key]

        if (stream == null) {
            if (streams.size >= maxStreams) {
                droppedStreams++

                return
            }

            stream = Stream()

            streams[key] = stream
        }

        val direction = if (source == key.a) stream.aToB else stream.bToA

        val syn = flags and FLAG_SYN != 0
        val synAck = syn && (flags and FLAG_ACK) != 0

        // A SYN without ACK opens a connection. Reaching one on a four tuple that already carried
        // a connection (the port was reused, the previous one ended with FIN/RST, or a fresh SYN
        // arrives on state that was already initialised) means everything tracked for it belongs
        // to the connection that is over: its next sequence number, its out-of-order segments and
        // its preview would read the new bytes from the wrong offset and glue the two connections
        // into one stream - and into one HTTP message.
        //
        // A SYN-ACK is not this case: it belongs to the connection the SYN just opened, and
        // resetting on it would throw away what the SYN already set up.
        // A retransmitted SYN carries the same sequence number as the one that opened the
        // connection: resetting there threw away everything already reassembled (a capture that
        // lost the SYN-ACK shows the SYN twice, and the whole preview was dropped). Only a SYN
        // with a different sequence number means a new connection on a reused four tuple.
        val sameSequence = direction.initialized && direction.nextSeq == ((sequence + 1) and SEQUENCE_MASK)

        if (syn && !synAck && !sameSequence && (direction.initialized || stream.fin || stream.rst)) {
            reset(stream)
        }

        stream.packets++
        if (stream.packets == 1) stream.firstTimestampMs = timestampMs
        stream.lastTimestampMs = timestampMs

        if (syn) {
            stream.syn = true

            // Only a SYN without ACK names the side that opens the connection
            if (flags and FLAG_ACK == 0 && stream.synSender == null) stream.synSender = source
        }

        if (flags and FLAG_FIN != 0) stream.fin = true

        if (flags and FLAG_RST != 0) {
            stream.rst = true

            dropPending(direction)
        }

        // The SYN itself carries no data but occupies one sequence number, so the payload of the
        // connection starts one past it - without this every segment of a normal connection
        // would look like it starts one byte too early
        if (syn && !direction.initialized) {
            direction.initialized = true
            direction.nextSeq = (sequence + 1) and SEQUENCE_MASK
        }

        if (payloadLength <= 0) return
        if (payloadOffset < 0 || payloadOffset + payloadLength > payload.size) return

        var startSequence = (sequence + if (syn) 1 else 0) and SEQUENCE_MASK

        if (!direction.initialized) {
            direction.initialized = true
            direction.nextSeq = startSequence
        }

        val endSequence = (startSequence + payloadLength) and SEQUENCE_MASK

        // Everything this segment carries was already delivered
        if (sequenceDifference(endSequence, direction.nextSeq) <= 0) return

        var offset = payloadOffset
        var length = payloadLength

        // Cut the part that is already in front of it
        if (sequenceDifference(startSequence, direction.nextSeq) < 0) {
            val trim = sequenceDifference(direction.nextSeq, startSequence)

            offset += trim
            length -= trim
            startSequence = direction.nextSeq
        }

        if (length <= 0) return

        if (length == 0) return

        val data = payload.copyOfRange(offset, offset + length)

        if (startSequence == direction.nextSeq) {
            append(direction, data)

            direction.nextSeq = (startSequence + length) and SEQUENCE_MASK

            drainPending(direction)
        } else {
            insertPending(direction, Segment(startSequence, data))
        }
    }

    /** Turns everything that was tracked into the rows the screen and the tools show. */
    fun finish(): TrackerResult {
        val streamList = ArrayList<PcapTcpStream>(streams.size)
        val transactionList = ArrayList<PcapHttpTransaction>()

        var nextId = 1

        for ((key, stream) in streams) {
            val fromA = PcapHttpParser.parse(stream.aToB.preview.toByteArray())
            val fromB = PcapHttpParser.parse(stream.bToA.preview.toByteArray())

            val clientIsA = when {
                fromA?.method != null -> true
                fromB?.method != null -> false
                stream.synSender != null -> stream.synSender == key.a
                // Mid-stream capture: the ephemeral port is the client's
                else -> key.a.port > key.b.port
            }

            val client = if (clientIsA) key.a else key.b
            val server = if (clientIsA) key.b else key.a

            val clientToServer = if (clientIsA) stream.aToB else stream.bToA
            val serverToClient = if (clientIsA) stream.bToA else stream.aToB

            val request = (if (clientIsA) fromA else fromB)?.takeIf { message -> message.method != null }
            val response = (if (clientIsA) fromB else fromA)?.takeIf { message -> message.statusCode != null }

            val isHttp = request != null || response != null
            val id = nextId++

            streamList.add(
                PcapTcpStream(
                    id = id,
                    client = client,
                    server = server,
                    packets = stream.packets,
                    bytes = clientToServer.assembledBytes + serverToClient.assembledBytes,
                    firstTimestampMs = stream.firstTimestampMs,
                    lastTimestampMs = stream.lastTimestampMs,
                    syn = stream.syn,
                    fin = stream.fin,
                    rst = stream.rst,
                    http = isHttp,
                    gaps = stream.aToB.gaps + stream.bToA.gaps,
                ),
            )

            if (!isHttp) continue

            transactionList.add(
                PcapHttpTransaction(
                    streamId = id,
                    timestampMs = stream.firstTimestampMs,
                    clientAddress = client.address,
                    clientPort = client.port,
                    serverAddress = server.address,
                    serverPort = server.port,
                    method = request?.method,
                    target = request?.target,
                    host = request?.headers?.get("host"),
                    statusCode = response?.statusCode,
                    requestHeaders = request?.headers.orEmpty(),
                    responseHeaders = response?.headers.orEmpty(),
                    contentType = response?.headers?.get("content-type"),
                    requestBytes = clientToServer.assembledBytes,
                    responseBytes = serverToClient.assembledBytes,
                ),
            )
        }

        return TrackerResult(streamList, transactionList)
    }

    private fun append(direction: DirectionState, data: ByteArray) {
        val room = maxStreamBytesPerStream.toLong() - direction.assembledBytes

        if (room <= 0) {
            direction.droppedBytes += data.size

            return
        }

        val take = minOf(data.size.toLong(), room).toInt()

        direction.assembledBytes += take

        if (take < data.size) direction.droppedBytes += data.size - take

        val previewRoom = maxPreviewPerDirection - direction.preview.size()
        if (previewRoom <= 0) return

        val budgetRoom = maxPreviewBytesTotal - totalPreviewBytes
        if (budgetRoom <= 0) return

        val write = minOf(take, previewRoom, budgetRoom)

        direction.preview.write(data, 0, write)
        totalPreviewBytes += write
    }

    /**
     * Delivers the segments that became contiguous once the gap in front of them was filled.
     *
     * The pending list is kept unsorted and the earliest usable segment is looked up on every
     * round: it holds at most [MAX_PENDING_SEGMENTS] entries, and ordering sequence numbers is only
     * meaningful relative to the current position (they wrap).
     */
    private fun drainPending(direction: DirectionState) {
        while (direction.pending.isNotEmpty()) {
            var index = -1
            var earliest = 0L

            for (position in direction.pending.indices) {
                val segment = direction.pending[position]

                if (sequenceDifference(segment.sequence, direction.nextSeq) <= 0 &&
                    (index < 0 || sequenceDifference(segment.sequence, earliest) < 0)
                ) {
                    index = position
                    earliest = segment.sequence
                }
            }

            if (index < 0) return

            val segment = direction.pending.removeAt(index)

            direction.pendingBytes -= segment.data.size
            totalPendingBytes -= segment.data.size

            val end = (segment.sequence + segment.data.size) and SEQUENCE_MASK

            if (sequenceDifference(end, direction.nextSeq) <= 0) continue

            var offset = 0
            val trim = sequenceDifference(direction.nextSeq, segment.sequence)

            if (trim > 0) offset = trim

            val data = if (offset == 0) {
                segment.data
            } else {
                segment.data.copyOfRange(offset, segment.data.size)
            }

            append(direction, data)

            direction.nextSeq = (segment.sequence + offset + data.size) and SEQUENCE_MASK
        }
    }

    /** Drops everything tracked for one four tuple: the next SYN on it starts a new connection. */
    private fun reset(stream: Stream) {
        resetDirection(stream.aToB)
        resetDirection(stream.bToA)

        stream.packets = 0
        stream.firstTimestampMs = 0L
        stream.lastTimestampMs = 0L
        stream.syn = false
        stream.fin = false
        stream.rst = false
        stream.synSender = null
    }

    private fun resetDirection(direction: DirectionState) {
        // Both budgets are global to the capture: whatever this direction held has to be handed
        // back or the limits would be reached by connections that are already gone
        totalPendingBytes = (totalPendingBytes - direction.pendingBytes).coerceAtLeast(0)
        totalPreviewBytes = (totalPreviewBytes - direction.preview.size()).coerceAtLeast(0)

        direction.reset()
    }

    private fun insertPending(direction: DirectionState, segment: Segment) {
        val tooMany = direction.pending.size >= MAX_PENDING_SEGMENTS
        val tooLarge = direction.pendingBytes + segment.data.size > MAX_PENDING_BYTES_PER_DIRECTION
        val noBudget = totalPendingBytes + segment.data.size > maxPendingBytesTotal

        if (tooMany || tooLarge || noBudget) {
            // The gap is not going to be filled inside the budget: give it up and continue after
            // this segment, so the rest of the stream is still reassembled instead of dropped
            direction.gaps++

            dropPending(direction)

            append(direction, segment.data)

            direction.nextSeq = (segment.sequence + segment.data.size) and SEQUENCE_MASK

            return
        }

        direction.pending.add(segment)
        direction.pendingBytes += segment.data.size
        totalPendingBytes += segment.data.size
    }

    private fun dropPending(direction: DirectionState) {
        totalPendingBytes -= direction.pendingBytes

        direction.pendingBytes = 0
        direction.pending.clear()
    }

    private class Segment(val sequence: Long, val data: ByteArray)

    private class DirectionState {
        var initialized = false
        var nextSeq = 0L
        val pending = ArrayList<Segment>()
        var pendingBytes = 0
        var assembledBytes = 0L
        var droppedBytes = 0L
        var gaps = 0
        val preview = ByteArrayOutputStream()

        /** Back to the state of a direction nothing was seen on yet. */
        fun reset() {
            initialized = false
            nextSeq = 0L
            pending.clear()
            pendingBytes = 0
            assembledBytes = 0L
            droppedBytes = 0L
            gaps = 0
            preview.reset()
        }
    }

    private class Stream {
        val aToB = DirectionState()
        val bToA = DirectionState()
        var packets = 0
        var firstTimestampMs = 0L
        var lastTimestampMs = 0L
        var syn = false
        var fin = false
        var rst = false
        var synSender: PcapTcpEndpoint? = null
    }

    private data class StreamKey(val a: PcapTcpEndpoint, val b: PcapTcpEndpoint) {
        companion object {
            fun of(source: PcapTcpEndpoint, destination: PcapTcpEndpoint): StreamKey =
                if (compare(source, destination) <= 0) {
                    StreamKey(source, destination)
                } else {
                    StreamKey(destination, source)
                }

            private fun compare(left: PcapTcpEndpoint, right: PcapTcpEndpoint): Int {
                val byAddress = left.address.compareTo(right.address)

                if (byAddress != 0) return byAddress

                return left.port.compareTo(right.port)
            }
        }
    }

    private companion object {
        const val FLAG_FIN = 0x001
        const val FLAG_SYN = 0x002
        const val FLAG_RST = 0x004
        const val FLAG_ACK = 0x010

        const val SEQUENCE_MASK = 0xFFFFFFFFL

        const val MAX_PREVIEW_PER_DIRECTION = 4096

        const val MAX_PREVIEW_BYTES_TOTAL = 8 * 1024 * 1024

        const val MAX_PENDING_SEGMENTS = 16

        const val MAX_PENDING_BYTES_PER_DIRECTION = 16 * 1024

        const val MAX_PENDING_BYTES_TOTAL = 8 * 1024 * 1024

        /**
         * Signed difference of two 32-bit sequence numbers: negative when [a] comes before [b],
         * positive when it comes after - correct across the wrap-around, which is why every
         * comparison in here goes through it instead of comparing the numbers.
         */
        fun sequenceDifference(a: Long, b: Long): Int = (a - b).toInt()
    }
}
