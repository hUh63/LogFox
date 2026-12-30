package com.f0x1d.logfox.pcap

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.InputStream
import javax.inject.Inject
import kotlin.coroutines.coroutineContext
import kotlin.math.pow

/**
 * Reads a capture file (classic pcap and pcapng) into the summary, the DNS records, the HTTP
 * transactions and the TCP streams of [PcapResult].
 *
 * The file is streamed: nothing is ever held in memory except the tables the result is made of,
 * so a 64 MB capture costs the same heap as a 64 KB one. Every table is bounded by [PcapLimits]
 * and every bound that is reached is written into the summary notes instead of failing the
 * import: a capture that produced something is never reported as an error.
 *
 * Only a file that cannot be read at all throws [PcapImportException].
 */
class PcapAnalyzer @Inject constructor() {

    suspend fun analyze(
        input: InputStream,
        sourceName: String? = null,
        fileSize: Long? = null,
        limits: PcapLimits = PcapLimits(),
        onProgress: ((PcapProgress) -> Unit)? = null,
    ): PcapResult {
        if (fileSize != null && fileSize > limits.maxFileBytes) {
            throw PcapImportException(
                "the file is ${formatBytes(fileSize)}, more than the " +
                    "${formatBytes(limits.maxFileBytes)} limit",
            )
        }

        return withContext(Dispatchers.IO) {
            analyzeStream(
                input = input,
                sourceName = sourceName,
                fileSize = fileSize,
                limits = limits,
                onProgress = onProgress,
            )
        }
    }

    private suspend fun analyzeStream(
        input: InputStream,
        sourceName: String?,
        fileSize: Long?,
        limits: PcapLimits,
        onProgress: ((PcapProgress) -> Unit)?,
    ): PcapResult {
        val stream = CountingInputStream(BufferedInputStream(input, BUFFER_BYTES))

        val magic = ByteArray(4)
        val magicRead = readFully(stream, magic, 0, 4)

        if (magicRead < 4) {
            throw PcapImportException(
                "not a capture file: the header is $magicRead byte(s) long",
            )
        }

        // The magic is compared as it reads big-endian: a little-endian file has its bytes
        // reversed, which is exactly what tells the two byte orders apart
        return when (val value = u32(magic, 0, little = false)) {
            PCAP_MAGIC_MICROSECOND_LITTLE ->
                analyzeClassic(stream, sourceName, fileSize, limits, onProgress, true, false)

            PCAP_MAGIC_MICROSECOND_BIG ->
                analyzeClassic(stream, sourceName, fileSize, limits, onProgress, false, false)

            PCAP_MAGIC_NANOSECOND_LITTLE ->
                analyzeClassic(stream, sourceName, fileSize, limits, onProgress, true, true)

            PCAP_MAGIC_NANOSECOND_BIG ->
                analyzeClassic(stream, sourceName, fileSize, limits, onProgress, false, true)

            PCAPNG_SECTION_HEADER ->
                analyzePcapNg(stream, sourceName, fileSize, limits, onProgress)
            else -> throw PcapImportException(
                "not a capture file: unknown magic 0x${value.toString(16)} (expected a pcap or a pcapng header)",
            )
        }
    }

    private suspend fun analyzeClassic(
        stream: CountingInputStream,
        sourceName: String?,
        fileSize: Long?,
        limits: PcapLimits,
        onProgress: ((PcapProgress) -> Unit)?,
        little: Boolean,
        nanosecond: Boolean,
    ): PcapResult {
        val context = coroutineContext

        val globalHeader = ByteArray(20)
        if (readFully(stream, globalHeader, 0, globalHeader.size) < globalHeader.size) {
            throw PcapImportException("not a capture file: the global header is cut")
        }

        // Only the low 16 bits are the link type; the upper ones carry the FCS length
        val linkType = u32(globalHeader, 16, little).toInt() and 0xFFFF
        val parser = PcapPacketParser(linkType)

        if (!parser.isSupported()) {
            throw PcapImportException(
                "unsupported link type $linkType: expected Ethernet, Linux cooked capture, " +
                    "raw IP or loopback",
            )
        }

        val collector = Collector(
            parser = parser,
            limits = limits,
            format = FORMAT_PCAP,
            byteOrder = if (little) BYTE_ORDER_LITTLE else BYTE_ORDER_BIG,
            nanosecond = nanosecond,
        )

        val recordHeader = ByteArray(16)

        while (true) {
            // Checked on every record, not only every [PROGRESS_EVERY] packets: the records that
            // end the import (a truncated one, a corrupt length) used to leave through a `break`
            // without ever reaching the check below
            context.ensureActive()

            if (collector.packets >= limits.maxPackets) {
                collector.notes.add("stopped after ${limits.maxPackets} packets")
                collector.stoppedEarly = true

                break
            }

            if (stream.count > limits.maxFileBytes) {
                collector.notes.add("stopped after ${formatBytes(limits.maxFileBytes)} of input")
                collector.stoppedEarly = true

                break
            }

            val headerRead = readFully(stream, recordHeader, 0, recordHeader.size)

            if (headerRead == 0) break

            if (headerRead < recordHeader.size) {
                collector.notes.add("the file ends inside a packet header")

                break
            }

            val seconds = u32(recordHeader, 0, little)
            val fraction = u32(recordHeader, 4, little)
            val includedLength = u32(recordHeader, 8, little)

            if (includedLength <= 0 || includedLength > MAX_RECORD_BYTES) {
                collector.notes.add("a packet claims $includedLength bytes and ends the import")

                break
            }

            val packet = ByteArray(includedLength.toInt())

            if (readFully(stream, packet, 0, packet.size) < packet.size) {
                collector.notes.add("the file ends inside a packet")

                break
            }

            collector.onPacket(toTimestampMs(seconds, fraction, nanosecond), packet)

            if (collector.packets % PROGRESS_EVERY == 0) {
                context.ensureActive()

                onProgress?.invoke(PcapProgress(stream.count, collector.packets, fileSize))
            }
        }

        context.ensureActive()

        return collector.result(sourceName, fileSize, stream.count)
    }

    /**
     * pcapng: only the blocks a capture of a phone interface carries are read - the section
     * header (byte order), the interface description (link type, timestamp resolution) and the
     * enhanced / simple packet blocks. Everything else is skipped by its length, which is what
     * makes the format forward compatible.
     */
    private suspend fun analyzePcapNg(
        stream: CountingInputStream,
        sourceName: String?,
        fileSize: Long?,
        limits: PcapLimits,
        onProgress: ((PcapProgress) -> Unit)?,
    ): PcapResult {
        val context = coroutineContext

        var little = false
        var collector: Collector? = null
        val interfaces = ArrayList<InterfaceDesc>()

        val danglingNotes = NoteBuffer()
        var stoppedEarly = false

        /** Sections (a pcapng concatenation of captures) seen so far. */
        var sections = 0

        val blockHeader = ByteArray(8)

        // Detecting the format already consumed the block type of the first section header, so
        // the first pass through the loop only has its length left to read
        var firstBlock = true

        // Packet count of the last progress report. Reported from the top of the loop instead of
        // the bottom: a skipped block (a `continue` for a section header, a short interface
        // description or a malformed packet block) used to jump over both the cancellation check
        // and the progress callback, so a capture made of blocks that are skipped stayed
        // uncancellable until the whole file was read
        var reportedPackets = -1

        while (true) {
            context.ensureActive()

            val packets = collector?.packets ?: 0

            if (packets >= limits.maxPackets) {
                danglingNotes.add("stopped after ${limits.maxPackets} packets")
                stoppedEarly = true

                break
            }

            if (stream.count > limits.maxFileBytes) {
                danglingNotes.add("stopped after ${formatBytes(limits.maxFileBytes)} of input")
                stoppedEarly = true

                break
            }

            if (collector != null && packets != reportedPackets && packets % PROGRESS_EVERY == 0) {
                reportedPackets = packets

                onProgress?.invoke(PcapProgress(stream.count, packets, fileSize))
            }

            val headerRead: Int

            if (firstBlock) {
                firstBlock = false

                blockHeader[0] = SECTION_HEADER_TYPE_BYTES[0]
                blockHeader[1] = SECTION_HEADER_TYPE_BYTES[1]
                blockHeader[2] = SECTION_HEADER_TYPE_BYTES[2]
                blockHeader[3] = SECTION_HEADER_TYPE_BYTES[3]

                headerRead = readFully(stream, blockHeader, 4, 4) + 4
            } else {
                headerRead = readFully(stream, blockHeader, 0, blockHeader.size)
            }

            if (headerRead == 0) break

            if (headerRead < blockHeader.size) {
                danglingNotes.add("the file ends inside a block header")

                break
            }

            // Read with the byte order of the section: the type of a section header is a
            // palindrome (0x0A0D0D0A), so the very first block is recognised either way
            val blockType = u32(blockHeader, 0, little)

            if (blockType == PCAPNG_SECTION_HEADER) {
                // The byte order is only known once the byte-order magic of the section was read
                val magicBytes = ByteArray(4)

                if (readFully(stream, magicBytes, 0, magicBytes.size) < magicBytes.size) {
                    danglingNotes.add("the file ends inside a section header")

                    break
                }

                little = when (val magic = u32(magicBytes, 0, little = false)) {
                    PCAPNG_BYTE_ORDER_MAGIC_LITTLE -> true
                    PCAPNG_BYTE_ORDER_MAGIC_BIG -> false
                    else -> throw PcapImportException(
                        "not a pcapng file: unknown byte-order magic 0x${magic.toString(16)}",
                    )
                }
            }

            val totalLength = u32(blockHeader, 4, little)

            if (totalLength < PCAPNG_MIN_BLOCK || totalLength > MAX_BLOCK_BYTES) {
                danglingNotes.add("a block claims $totalLength bytes and ends the import")

                break
            }

            if (blockType == PCAPNG_SECTION_HEADER) {
                // Four bytes of the body (the magic) are already read
                if (!skipFully(stream, (totalLength - 12).toInt())) {
                    danglingNotes.add("the file ends inside a section header")

                    break
                }

                // A section has its own interface table and its own link type: the tables of the
                // previous section must not be used to read the blocks of this one - an interface
                // id is only an index into the *current* section's descriptions, so a stale entry
                // reads a packet with another interface's link type, timestamp resolution and
                // snaplen. The collector itself is kept: it is what the whole file counts into.
                interfaces.clear()

                sections++

                continue
            }

            val bodyLength = (totalLength - 12).toInt()
            val body = ByteArray(bodyLength)

            if (readFully(stream, body, 0, bodyLength) < bodyLength) {
                danglingNotes.add("the file ends inside a block")

                break
            }

            if (!skipFully(stream, 4)) {
                danglingNotes.add("the file ends inside a block")

                break
            }

            when (blockType) {
                PCAPNG_INTERFACE_DESCRIPTION -> {
                    if (body.size < 8) continue

                    // The body and trailing length have already been read, so ignoring this block
                    // cannot desynchronise the stream. Out-of-range interface ids in packets fall
                    // back to the first interface / default scale via getOrNull below.
                    if (interfaces.size >= MAX_INTERFACES_PER_SECTION) {
                        (collector?.notes ?: danglingNotes).add(
                            "pcapng section interface limit of $MAX_INTERFACES_PER_SECTION reached, extra interfaces ignored",
                        )

                        continue
                    }

                    val linkType = u16(body, 0, little)
                    val parser = PcapPacketParser(linkType)
                    val scale = readInterfaceScale(body, little)
                    val snaplen = u32(body, 4, little).toInt()

                    if (collector == null) {
                        // The link type of the first interface is what the summary reports, and an
                        // unsupported one is what the whole import is refused for. A *later*
                        // interface of a capture that is being read fine is not a reason to fail:
                        // its parser answers `null` for every packet, so they are counted as
                        // unreadable instead of being decoded as something they are not.
                        if (!parser.isSupported()) {
                            throw PcapImportException(
                                "unsupported link type $linkType in the interface description",
                            )
                        }

                        val created = Collector(
                            parser = parser,
                            limits = limits,
                            format = FORMAT_PCAPNG,
                            byteOrder = if (little) BYTE_ORDER_LITTLE else BYTE_ORDER_BIG,
                            nanosecond = false,
                        )

                        created.notes.addAll(danglingNotes)
                        created.stoppedEarly = stoppedEarly

                        danglingNotes.clear()

                        collector = created
                    }

                    // Position matters: an interface id is an index into this list
                    interfaces.add(
                        InterfaceDesc(
                            scale = scale,
                            snaplen = snaplen,
                            parser = parser,
                            offsetMs = readInterfaceOffset(body, little),
                        ),
                    )
                }

                PCAPNG_ENHANCED_PACKET, PCAPNG_OBSOLETE_PACKET -> {
                    val active = collector
                        ?: throw PcapImportException(
                            "not a pcapng capture: a packet arrives before any interface is described",
                        )

                    if (body.size < 20) {
                        active.notes.add("an enhanced packet block is too short")

                        continue
                    }

                    // The obsolete Packet Block (type 2) has the same 20 byte header as the
                    // Enhanced one except that the interface id is 16 bits and followed by a
                    // 16 bit drop count - the timestamp and length fields keep their offsets
                    val interfaceId = if (blockType == PCAPNG_OBSOLETE_PACKET) {
                        u16(body, 0, little)
                    } else {
                        u32(body, 0, little).toInt()
                    }
                    val high = u32(body, 4, little)
                    val low = u32(body, 8, little)
                    val capturedLength = u32(body, 12, little).toInt()

                    // `20 + capturedLength` overflowed to a negative number for a length field
                    // above Int.MAX_VALUE, which passed the size check and then blew up (or read
                    // garbage) in copyOfRange: the sum is only ever compared, so it is done as a
                    // subtraction of what actually holds the packet
                    if (capturedLength < 0 || capturedLength > body.size - PCAPNG_EPB_HEADER_BYTES) {
                        active.notes.add("a packet claims $capturedLength bytes it does not hold")

                        continue
                    }

                    val desc = interfaces.getOrNull(interfaceId)
                    val scale = desc?.scale ?: DEFAULT_SCALE_MS
                    val timestampMs = (((high shl 32) or low).toDouble() * scale).toLong() +
                        (desc?.offsetMs ?: 0L)

                    // The interface the packet belongs to names the link type it was captured
                    // with; an id with no description of its own falls back to the first one
                    val parser = desc?.parser ?: active.parser

                    active.onPacket(
                        timestampMs = timestampMs,
                        packet = body.copyOfRange(
                            PCAPNG_EPB_HEADER_BYTES,
                            PCAPNG_EPB_HEADER_BYTES + capturedLength,
                        ),
                        parser = parser,
                    )
                }

                PCAPNG_SIMPLE_PACKET -> {
                    val active = collector ?: continue

                    if (body.size < 4) continue

                    // A simple packet block carries no timestamp: the packet is counted, it just
                    // cannot take part in the time range of the summary
                    val available = body.size - 4
                    val desc = interfaces.firstOrNull()
                    val snaplen = desc?.snaplen ?: Int.MAX_VALUE
                    val capturedLength = if (snaplen in 1 until available) snaplen else available

                    active.onPacket(
                        timestampMs = UNKNOWN_TIMESTAMP,
                        packet = body.copyOfRange(4, 4 + capturedLength),
                        parser = desc?.parser ?: active.parser,
                    )
                }

                else -> {
                    // Statistics, name resolution, custom blocks: nothing to read, already skipped
                }
            }
        }

        context.ensureActive()

        val active = collector ?: throw PcapImportException(
            "not a pcapng capture: no interface description was found",
        )

        if (sections > 1) active.notes.add("the capture has $sections sections")

        active.notes.addAll(danglingNotes)
        if (stoppedEarly) active.stoppedEarly = true

        return active.result(sourceName, fileSize, stream.count)
    }

    /**
     * `if_tsresol` (option 9): the number of decimal or binary digits of a timestamp unit. The
     * default of pcapng is microseconds.
     */
    private fun readInterfaceScale(body: ByteArray, little: Boolean): Double {
        var offset = 8

        while (offset + 4 <= body.size) {
            val code = u16(body, offset, little)
            val length = u16(body, offset + 2, little)

            offset += 4

            if (code == PCAPNG_OPTION_END) break
            if (length <= 0 || offset + length > body.size) break

            if (code == PCAPNG_OPTION_IF_TSRESOL) {
                val value = body[offset].toInt() and 0xFF

                return if ((value and 0x80) != 0) {
                    // 2^-n seconds
                    1000.0 * 2.0.pow(-(value and 0x7F).toDouble())
                } else {
                    // 10^-n seconds
                    1000.0 * 10.0.pow(-value.toDouble())
                }
            }

            offset += (length + 3) and 3.inv()
        }

        return DEFAULT_SCALE_MS
    }

    /**
     * `if_tsoffset` (option 14): a signed 64-bit count of *seconds* added to the timestamps of
     * this interface (the system clock was set after the capture started).
     */
    private fun readInterfaceOffset(body: ByteArray, little: Boolean): Long {
        var offset = 8

        while (offset + 4 <= body.size) {
            val code = u16(body, offset, little)
            val length = u16(body, offset + 2, little)

            offset += 4

            if (code == PCAPNG_OPTION_END) break
            if (length <= 0 || offset + length > body.size) break

            if (code == PCAPNG_OPTION_IF_TSOFFSET && length >= 8) {
                val low = u32(body, offset, little)
                val high = u32(body, offset + 4, little)
                val seconds = if (little) (high shl 32) or low else (low shl 32) or high

                return seconds * 1000L
            }

            offset += (length + 3) and 3.inv()
        }

        return 0L
    }

    private fun toTimestampMs(seconds: Long, fraction: Long, nanosecond: Boolean): Long =
        seconds * 1000 + if (nanosecond) fraction / 1_000_000 else fraction / 1_000

    private data class InterfaceDesc(
        val scale: Double,
        /** `if_tsoffset` (option 14) in milliseconds: seconds added to every timestamp. */
        val offsetMs: Long = 0L,
        val snaplen: Int,
        val parser: PcapPacketParser,
    )

    /**
     * Everything one import counted. Holds no file reference: the reader above feeds it packet by
     * packet and then asks for the result.
     */
    private class Collector(
        val parser: PcapPacketParser,
        val limits: PcapLimits,
        val format: String,
        val byteOrder: String,
        val nanosecond: Boolean,
    ) {

        private val tracker = PcapTcpTracker(
            maxStreams = limits.maxStreams,
            maxStreamBytesPerStream = limits.maxStreamBytes,
        )

        private val dns = ArrayList<PcapDnsRecord>()

        private val addresses = HashSet<String>()

        val notes = NoteBuffer()

        var packets = 0

        var stoppedEarly = false

        private var ipPackets = 0
        private var ipv4Packets = 0
        private var ipv6Packets = 0
        private var tcpPackets = 0
        private var udpPackets = 0
        private var otherPackets = 0
        private var fragments = 0
        private var truncatedPackets = 0
        private var dnsPackets = 0
        private var firstTimestampMs = 0L
        private var lastTimestampMs = 0L

        fun onPacket(
            timestampMs: Long,
            packet: ByteArray,
            parser: PcapPacketParser = this.parser,
        ) {
            packets++

            if (timestampMs > 0) {
                if (firstTimestampMs == 0L || timestampMs < firstTimestampMs) firstTimestampMs = timestampMs
                if (timestampMs > lastTimestampMs) lastTimestampMs = timestampMs
            }

            val ip = parser.parse(packet, packet.size)

            if (ip == null) {
                otherPackets++

                return
            }

            ipPackets++

            if (ip.version == 4) ipv4Packets++ else ipv6Packets++

            addresses.add(ip.sourceAddress)
            addresses.add(ip.destinationAddress)

            if (ip.truncated) truncatedPackets++

            // A fragmented datagram is counted per fragment. Only its first fragment carries the
            // transport header: the ones behind it are dropped, and no reassembly is attempted,
            // so the first fragment is read as the (prefix of the) L4 segment it is
            if (ip.fragmented) {
                fragments++

                if (ip.nonFirstFragment) return
            }

            when (ip.protocol) {
                PROTOCOL_TCP -> onTcp(timestampMs, packet, ip, parser)
                PROTOCOL_UDP -> onUdp(timestampMs, packet, ip, parser)
                else -> otherPackets++
            }
        }

        fun result(sourceName: String?, fileSize: Long?, bytesRead: Long): PcapResult {
            val trackerResult = tracker.finish()

            if (tracker.droppedStreams > 0) {
                notes.add("${tracker.droppedStreams} connections were not tracked: more than " +
                    "${limits.maxStreams} streams")
            }

            if (trackerResult.http.size > limits.maxHttpTransactions) {
                notes.add("only the first ${limits.maxHttpTransactions} HTTP transactions are kept")
            }

            val summary = PcapSummary(
                sourceName = sourceName,
                format = format,
                byteOrder = byteOrder,
                nanosecond = nanosecond,
                linkType = parser.linkType,
                linkTypeName = parser.linkTypeName(),
                packets = packets,
                ipPackets = ipPackets,
                ipv4Packets = ipv4Packets,
                ipv6Packets = ipv6Packets,
                tcpPackets = tcpPackets,
                udpPackets = udpPackets,
                otherPackets = otherPackets,
                fragments = fragments,
                truncatedPackets = truncatedPackets,
                dnsPackets = dnsPackets,
                dnsRecords = dns.size,
                tcpStreams = trackerResult.streams.size,
                httpTransactions = trackerResult.http.size,
                addresses = addresses.size,
                firstTimestampMs = firstTimestampMs.takeIf { value -> value > 0 },
                lastTimestampMs = lastTimestampMs.takeIf { value -> value > 0 },
                bytesRead = bytesRead,
                fileSize = fileSize,
                stoppedEarly = stoppedEarly,
                notes = notes.toList(),
            )

            return PcapResult(
                summary = summary,
                dns = dns.toList(),
                http = trackerResult.http.take(limits.maxHttpTransactions),
                streams = trackerResult.streams,
            )
        }

        private fun onTcp(
            timestampMs: Long,
            packet: ByteArray,
            ip: PcapPacketParser.IpPacket,
            parser: PcapPacketParser,
        ) {
            val header = parser.readTcp(packet, ip.l4Offset, ip.l4Length)

            if (header == null) {
                otherPackets++

                return
            }

            tcpPackets++

            tracker.onSegment(
                timestampMs = timestampMs,
                source = PcapTcpEndpoint(ip.sourceAddress, header.sourcePort),
                destination = PcapTcpEndpoint(ip.destinationAddress, header.destinationPort),
                sequence = header.sequence,
                flags = header.flags,
                payload = packet,
                payloadOffset = header.payloadOffset,
                payloadLength = header.payloadLength,
            )
        }

        private fun onUdp(
            timestampMs: Long,
            packet: ByteArray,
            ip: PcapPacketParser.IpPacket,
            parser: PcapPacketParser,
        ) {
            val header = parser.readUdp(packet, ip.l4Offset, ip.l4Length)

            if (header == null) {
                otherPackets++

                return
            }

            udpPackets++

            val serverIsDestination = PcapDns.isDnsPort(header.destinationPort)
            val serverIsSource = PcapDns.isDnsPort(header.sourcePort)

            if (!serverIsDestination && !serverIsSource) return
            if (header.payloadLength <= 0) return

            dnsPackets++

            if (dns.size >= limits.maxDnsRecords) return

            val message = packet.copyOfRange(
                header.payloadOffset,
                header.payloadOffset + header.payloadLength,
            )

            val record = PcapDns.parse(
                message = message,
                timestampMs = timestampMs,
                clientAddress = if (serverIsDestination) ip.sourceAddress else ip.destinationAddress,
                clientPort = if (serverIsDestination) header.sourcePort else header.destinationPort,
                serverAddress = if (serverIsDestination) ip.destinationAddress else ip.sourceAddress,
                serverPort = if (serverIsDestination) header.destinationPort else header.sourcePort,
            ) ?: return

            dns.add(record)
        }
    }

    /**
     * The notes a summary carries, bounded.
     *
     * A capture is external input and every bound that is hit is reported as a note: a file made
     * of millions of blocks that are each too short appended a note *per block*, i.e. an
     * unbounded list of identical strings for a file that produced nothing (the notes then
     * travelled into the result, into the summary row and into the MCP answer). Identical notes
     * are therefore counted instead of repeated, and the number of distinct notes is capped.
     */
    private class NoteBuffer {

        private val counts = LinkedHashMap<String, Int>()

        private var dropped = 0

        fun add(message: String) {
            val existing = counts[message]

            if (existing != null) {
                counts[message] = existing + 1

                return
            }

            if (counts.size >= MAX_NOTES) {
                dropped++

                return
            }

            counts[message] = 1
        }

        fun addAll(other: NoteBuffer) {
            other.counts.forEach { (message, count) -> repeat(count) { add(message) } }

            dropped += other.dropped
        }

        fun clear() {
            counts.clear()
            dropped = 0
        }

        fun toList(): List<String> {
            val result = ArrayList<String>(counts.size + 1)

            counts.forEach { (message, count) ->
                result.add(if (count > 1) "$message (x$count)" else message)
            }

            if (dropped > 0) result.add("$dropped further notes were dropped")

            return result
        }

        private companion object {
            /** Distinct notes one summary keeps; the rest is counted in one trailing note. */
            const val MAX_NOTES = 8
        }
    }

    private class CountingInputStream(private val delegate: InputStream) : InputStream() {

        var count: Long = 0
            private set

        override fun read(): Int {
            val value = delegate.read()

            if (value >= 0) count++

            return value
        }

        override fun read(buffer: ByteArray): Int = read(buffer, 0, buffer.size)

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val read = delegate.read(buffer, offset, length)

            if (read > 0) count += read

            return read
        }

        override fun close() {
            delegate.close()
        }
    }

    private fun readFully(input: InputStream, buffer: ByteArray, offset: Int, length: Int): Int {
        var read = 0

        while (read < length) {
            val step = input.read(buffer, offset + read, length - read)

            if (step <= 0) break

            read += step
        }

        return read
    }

    private fun skipFully(input: InputStream, length: Int): Boolean {
        if (length <= 0) return true

        val scratch = ByteArray(minOf(length, SKIP_BUFFER_BYTES))

        var remaining = length

        while (remaining > 0) {
            val step = input.read(scratch, 0, minOf(remaining, scratch.size))

            if (step <= 0) return false

            remaining -= step
        }

        return true
    }

    private fun u16(data: ByteArray, offset: Int, little: Boolean): Int {
        if (offset < 0 || offset + 2 > data.size) return 0

        val first = data[offset].toInt() and 0xFF
        val second = data[offset + 1].toInt() and 0xFF

        return if (little) (second shl 8) or first else (first shl 8) or second
    }

    private fun u32(data: ByteArray, offset: Int, little: Boolean): Long {
        if (offset < 0 || offset + 4 > data.size) return 0

        var value = 0L

        if (little) {
            for (index in 3 downTo 0) {
                value = (value shl 8) or (data[offset + index].toInt() and 0xFF).toLong()
            }
        } else {
            for (index in 0 until 4) {
                value = (value shl 8) or (data[offset + index].toInt() and 0xFF).toLong()
            }
        }

        return value
    }

    private fun formatBytes(bytes: Long): String = when {
        bytes >= 1024L * 1024L -> "${bytes / (1024L * 1024L)} MB"
        bytes >= 1024L -> "${bytes / 1024L} KB"
        else -> "$bytes bytes"
    }

    private companion object {
        const val BUFFER_BYTES = 64 * 1024

        const val SKIP_BUFFER_BYTES = 8 * 1024

        const val PROGRESS_EVERY = 256

        /** A capture record is never bigger than this: a longer one is a corrupt length field. */
        const val MAX_RECORD_BYTES = 16L * 1024 * 1024

        const val MAX_BLOCK_BYTES = 16L * 1024 * 1024

        /** Upper bound of pcapng interface descriptions kept per section. */
        const val MAX_INTERFACES_PER_SECTION = 256

        const val PCAPNG_MIN_BLOCK = 12L

        const val PCAP_MAGIC_MICROSECOND_LITTLE = 0xD4C3B2A1L
        const val PCAP_MAGIC_MICROSECOND_BIG = 0xA1B2C3D4L
        const val PCAP_MAGIC_NANOSECOND_LITTLE = 0x4D3CB2A1L
        const val PCAP_MAGIC_NANOSECOND_BIG = 0xA1B23C4DL

        const val PCAPNG_SECTION_HEADER = 0x0A0D0D0AL

        /** The same block type as bytes: a section header always comes first in the file. */
        val SECTION_HEADER_TYPE_BYTES = byteArrayOf(0x0A, 0x0D, 0x0D, 0x0A)
        const val PCAPNG_BYTE_ORDER_MAGIC_LITTLE = 0x4D3C2B1AL
        const val PCAPNG_BYTE_ORDER_MAGIC_BIG = 0x1A2B3C4DL

        const val PCAPNG_INTERFACE_DESCRIPTION = 1L
        const val PCAPNG_OBSOLETE_PACKET = 2L
        const val PCAPNG_SIMPLE_PACKET = 3L
        const val PCAPNG_ENHANCED_PACKET = 6L

        const val PCAPNG_OPTION_END = 0
        const val PCAPNG_OPTION_IF_TSRESOL = 9
        const val PCAPNG_OPTION_IF_TSOFFSET = 14

        /** Interface id, timestamp and captured length in front of the packet of an EPB. */
        const val PCAPNG_EPB_HEADER_BYTES = 20

        /** Microseconds: the pcapng default. */
        const val DEFAULT_SCALE_MS = 1e-3

        const val FORMAT_PCAP = "pcap"
        const val FORMAT_PCAPNG = "pcapng"

        const val BYTE_ORDER_LITTLE = "little"
        const val BYTE_ORDER_BIG = "big"

        const val PROTOCOL_TCP = 6
        const val PROTOCOL_UDP = 17

        const val UNKNOWN_TIMESTAMP = -1L
    }
}
