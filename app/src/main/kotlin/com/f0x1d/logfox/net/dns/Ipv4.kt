package com.f0x1d.logfox.net.dns

import java.util.concurrent.atomic.AtomicInteger

/**
 * Just enough IPv4/UDP to move DNS packets in and out of a tun device.
 *
 * Reading side: only unfragmented UDP is understood, everything else is dropped - the tunnel is
 * only routed for the virtual DNS address, so a fragmented packet here is a bug or an attack, not
 * traffic we have to reassemble.
 *
 * Writing side: the answer goes back as a full IPv4 packet with a real UDP checksum, because a
 * wrong checksum is silently discarded by the kernel and would look like "the tunnel drops
 * everything".
 */
object Ipv4 {

    const val PROTOCOL_UDP = 17

    private const val VERSION = 4
    private const val MIN_HEADER_SIZE = 20
    private const val UDP_HEADER_SIZE = 8
    private const val DEFAULT_TTL = 64
    private const val FLAG_DONT_FRAGMENT = 0x4000

    private val nextPacketId = AtomicInteger(1)

    class UdpDatagram(
        val sourceAddress: ByteArray,
        val destinationAddress: ByteArray,
        val sourcePort: Int,
        val destinationPort: Int,
        val payload: ByteArray,
    )

    fun parseUdp(packet: ByteArray, length: Int = packet.size): UdpDatagram? {
        if (length < MIN_HEADER_SIZE || length > packet.size) return null

        val versionAndHeaderLength = packet[0].toInt() and 0xFF
        if (versionAndHeaderLength shr 4 != VERSION) return null

        val headerSize = (versionAndHeaderLength and 0x0F) * 4
        if (headerSize < MIN_HEADER_SIZE || headerSize + UDP_HEADER_SIZE > length) return null

        val totalLength = readU16(packet, 2)
        if (totalLength < headerSize + UDP_HEADER_SIZE) return null
        // Trust the shorter of the two: the device may pad, the sender may lie about the length
        val end = minOf(totalLength, length)

        // More-fragments bit or a non-zero offset: a fragment can not be resolved without
        // reassembly, so it is dropped instead of being answered with garbage
        val flagsAndOffset = readU16(packet, 6)
        if (flagsAndOffset and 0x3FFF != 0) return null

        if (packet[9].toInt() and 0xFF != PROTOCOL_UDP) return null

        val udpStart = headerSize
        val sourcePort = readU16(packet, udpStart)
        val destinationPort = readU16(packet, udpStart + 2)
        val udpLength = readU16(packet, udpStart + 4)
        if (udpLength < UDP_HEADER_SIZE) return null

        val payloadStart = udpStart + UDP_HEADER_SIZE
        val payloadEnd = minOf(udpStart + udpLength, end)
        if (payloadEnd <= payloadStart) return null

        return UdpDatagram(
            sourceAddress = packet.copyOfRange(12, 16),
            destinationAddress = packet.copyOfRange(16, 20),
            sourcePort = sourcePort,
            destinationPort = destinationPort,
            payload = packet.copyOfRange(payloadStart, payloadEnd),
        )
    }

    fun buildUdpResponse(
        sourceAddress: ByteArray,
        sourcePort: Int,
        destinationAddress: ByteArray,
        destinationPort: Int,
        payload: ByteArray,
    ): ByteArray {
        val udpLength = UDP_HEADER_SIZE + payload.size

        val udp = ByteArray(udpLength)
        writeU16(udp, 0, sourcePort and 0xFFFF)
        writeU16(udp, 2, destinationPort and 0xFFFF)
        writeU16(udp, 4, udpLength)
        // The checksum field stays zero while it is being computed over the segment
        System.arraycopy(payload, 0, udp, UDP_HEADER_SIZE, payload.size)
        writeU16(udp, 6, udpChecksum(sourceAddress, destinationAddress, udp))

        val totalLength = MIN_HEADER_SIZE + udpLength
        val packet = ByteArray(totalLength)
        packet[0] = (0x40 or 5).toByte() // version 4, 5 words of header
        writeU16(packet, 2, totalLength)
        writeU16(packet, 4, nextPacketId.incrementAndGet() and 0xFFFF)
        writeU16(packet, 6, FLAG_DONT_FRAGMENT)
        packet[8] = DEFAULT_TTL.toByte()
        packet[9] = PROTOCOL_UDP.toByte()
        System.arraycopy(sourceAddress, 0, packet, 12, 4)
        System.arraycopy(destinationAddress, 0, packet, 16, 4)
        writeU16(packet, 10, onesComplementSum(packet, 0, MIN_HEADER_SIZE).inv() and 0xFFFF)

        System.arraycopy(udp, 0, packet, MIN_HEADER_SIZE, udpLength)

        return packet
    }

    /**
     * Dotted quad of the 4 bytes starting at [offset].
     *
     * Bounded by [length] (the length of the message that was read), not by `packet.size`: a
     * recycled buffer is longer than the datagram in it, so reading past [length] returned four
     * bytes of whatever was left over from an earlier packet.
     */
    fun format(packet: ByteArray, offset: Int = 0, length: Int = packet.size): String {
        if (offset < 0 || offset + 4 > length) return ""

        return "${packet[offset].toInt() and 0xFF}." +
            "${packet[offset + 1].toInt() and 0xFF}." +
            "${packet[offset + 2].toInt() and 0xFF}." +
            "${packet[offset + 3].toInt() and 0xFF}"
    }

    /** Parses a dotted quad without touching the network; null for anything else. */
    fun parseAddress(text: String): ByteArray? {
        val parts = text.trim().split('.')
        if (parts.size != 4) return null

        val address = ByteArray(4)
        parts.forEachIndexed { index, part ->
            val value = part.toIntOrNull() ?: return null
            if (value !in 0..255) return null

            address[index] = value.toByte()
        }

        return address
    }

    private fun udpChecksum(sourceAddress: ByteArray, destinationAddress: ByteArray, udp: ByteArray): Int {
        val pseudoHeader = ByteArray(12)
        System.arraycopy(sourceAddress, 0, pseudoHeader, 0, 4)
        System.arraycopy(destinationAddress, 0, pseudoHeader, 4, 4)
        pseudoHeader[9] = PROTOCOL_UDP.toByte()
        writeU16(pseudoHeader, 10, udp.size)

        var sum = onesComplementSum(pseudoHeader, 0, pseudoHeader.size)
        sum = onesComplementSum(udp, 0, udp.size, sum)

        val checksum = sum.inv() and 0xFFFF
        // RFC 768: a computed checksum of zero is transmitted as all ones instead
        return if (checksum == 0) 0xFFFF else checksum
    }

    private fun onesComplementSum(data: ByteArray, offset: Int, length: Int, initial: Int = 0): Int {
        var sum = initial
        var index = offset
        val end = offset + length

        while (index + 1 < end) {
            sum += ((data[index].toInt() and 0xFF) shl 8) or (data[index + 1].toInt() and 0xFF)
            index += 2
        }
        if (index < end) sum += (data[index].toInt() and 0xFF) shl 8

        while (sum shr 16 != 0) sum = (sum and 0xFFFF) + (sum shr 16)

        return sum
    }

    private fun readU16(packet: ByteArray, offset: Int): Int {
        if (offset < 0 || offset + 2 > packet.size) return 0

        return ((packet[offset].toInt() and 0xFF) shl 8) or (packet[offset + 1].toInt() and 0xFF)
    }

    private fun writeU16(packet: ByteArray, offset: Int, value: Int) {
        packet[offset] = ((value shr 8) and 0xFF).toByte()
        packet[offset + 1] = (value and 0xFF).toByte()
    }
}
