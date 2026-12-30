package com.f0x1d.logfox.pcap

/**
 * Link layer, IP and L4 decoding of one captured packet.
 *
 * Every read is bounds checked against the length the capture claims for the packet: a capture
 * file is untrusted input, and a malformed record must produce `null` (counted as "not an IP
 * packet") instead of an exception on the import thread.
 *
 * Link types: Ethernet (1), Linux cooked capture v1 (113) and v2 (276), raw IP (12, 14, 101),
 * BSD loopback (0) and the explicit IPv4 / IPv6 types (228, 229). Anything else is refused - an
 * unknown link type has no safe guess, and guessing produces plausible garbage instead of an
 * error.
 */
internal class PcapPacketParser(val linkType: Int) {

    class IpPacket(
        val version: Int,
        val protocol: Int,
        val sourceAddress: String,
        val destinationAddress: String,
        val l4Offset: Int,
        val l4Length: Int,
        val truncated: Boolean,
        /** Any fragment of a fragmented datagram, the first one included. */
        val fragmented: Boolean,
        /**
         * A fragment that does *not* start with the L4 header: there is nothing to parse in it.
         *
         * The first fragment of a fragmented datagram still carries the transport header and is
         * read normally; no reassembly is attempted, so the payload of that first fragment is a
         * prefix of the datagram and the following fragments are only counted.
         */
        val nonFirstFragment: Boolean,
    )

    class TcpHeader(
        val sourcePort: Int,
        val destinationPort: Int,
        val sequence: Long,
        val flags: Int,
        val payloadOffset: Int,
        val payloadLength: Int,
    )

    class UdpHeader(
        val sourcePort: Int,
        val destinationPort: Int,
        val payloadOffset: Int,
        val payloadLength: Int,
    )

    fun isSupported(): Boolean = linkType in SUPPORTED_LINK_TYPES

    fun linkTypeName(): String = when (linkType) {
        LINK_ETHERNET -> "Ethernet"
        LINK_LINUX_SLL -> "Linux cooked (SLL)"
        LINK_LINUX_SLL2 -> "Linux cooked (SLL2)"
        LINK_RAW_BSD, LINK_RAW_OPENBSD, LINK_RAW -> "raw IP"
        LINK_NULL -> "BSD loopback"
        LINK_LOOP -> "OpenBSD loopback (DLT_LOOP)"
        LINK_IPV4 -> "raw IPv4"
        LINK_IPV6 -> "raw IPv6"
        else -> "link type $linkType"
    }

    fun parse(packet: ByteArray, length: Int): IpPacket? {
        if (length <= 0 || length > packet.size) return null

        val ipOffset = when (linkType) {
            LINK_ETHERNET -> ethernetOffset(packet, length)
            LINK_LINUX_SLL -> if (length < 16) -1 else 16
            LINK_LINUX_SLL2 -> if (length < 20) -1 else 20
            LINK_NULL, LINK_LOOP -> if (length < 4) -1 else 4
            LINK_RAW_BSD, LINK_RAW_OPENBSD, LINK_RAW, LINK_IPV4, LINK_IPV6 -> 0
            else -> -1
        }

        if (ipOffset < 0 || ipOffset >= length) return null

        return parseIp(packet, ipOffset, length)
    }

    fun readTcp(packet: ByteArray, offset: Int, length: Int): TcpHeader? {
        val end = offset + length

        if (offset < 0 || length < 20 || end > packet.size) return null

        val headerLength = ((packet[offset + 12].toInt() and 0xF0) ushr 4) * 4

        if (headerLength < 20 || offset + headerLength > end) return null

        val payloadOffset = offset + headerLength

        return TcpHeader(
            sourcePort = readU16(packet, offset),
            destinationPort = readU16(packet, offset + 2),
            sequence = readU32(packet, offset + 4),
            flags = ((packet[offset + 12].toInt() and 0x0F) shl 8) or
                (packet[offset + 13].toInt() and 0xFF),
            payloadOffset = payloadOffset,
            payloadLength = (end - payloadOffset).coerceAtLeast(0),
        )
    }

    fun readUdp(packet: ByteArray, offset: Int, length: Int): UdpHeader? {
        val end = offset + length

        if (offset < 0 || length < 8 || end > packet.size) return null

        val declaredLength = readU16(packet, offset + 4)
        val payloadOffset = offset + 8
        val available = end - payloadOffset

        if (available < 0) return null

        // A datagram whose declared length is shorter than what was captured is cut at the
        // declared length; a longer one (or 0, which some offload paths write) is cut at what
        // the capture holds
        val declared = if (declaredLength >= 8) declaredLength - 8 else available

        return UdpHeader(
            sourcePort = readU16(packet, offset),
            destinationPort = readU16(packet, offset + 2),
            payloadOffset = payloadOffset,
            payloadLength = minOf(available, declared),
        )
    }

    private fun ethernetOffset(packet: ByteArray, length: Int): Int {
        if (length < 14) return -1

        var offset = 12
        var etherType = readU16(packet, offset)

        // VLAN tags (802.1Q and 802.1ad) stack up to three deep on provider traffic
        var guard = 0
        while (guard < 3 && (etherType == ETHERTYPE_VLAN || etherType == ETHERTYPE_VLAN_QINQ)) {
            guard++

            // The next type field sits at offset + 4, i.e. two bytes past the TCI: the whole
            // 6 bytes (the current tag's type and the 4 bytes that follow it) have to be inside
            // the captured packet, or readU16 below would read past the end of it
            if (offset + 6 > length) return -1

            etherType = readU16(packet, offset + 4)
            offset += 4
        }

        offset += 2

        return when (etherType) {
            ETHERTYPE_IPV4, ETHERTYPE_IPV6 -> offset
            else -> -1
        }
    }

    // A capture is dominated by a handful of hosts talking to each other: formatting the same
    // IPv4 text on every single packet was one of the biggest allocation sources of the parse loop
    private val ipv4TextCache = HashMap<Int, String>()

    private fun ipv4Address(packet: ByteArray, offset: Int): String {
        val key = ((packet[offset].toInt() and 0xFF) shl 24) or
            ((packet[offset + 1].toInt() and 0xFF) shl 16) or
            ((packet[offset + 2].toInt() and 0xFF) shl 8) or
            (packet[offset + 3].toInt() and 0xFF)

        ipv4TextCache[key]?.let { return it }

        val text = PcapAddresses.ipv4(packet, offset)

        if (ipv4TextCache.size >= ADDRESS_CACHE_LIMIT) ipv4TextCache.clear()
        ipv4TextCache[key] = text

        return text
    }

    private fun parseIp(packet: ByteArray, offset: Int, length: Int): IpPacket? {
        if (offset >= length) return null

        return when ((packet[offset].toInt() and 0xF0) ushr 4) {
            4 -> parseIpv4(packet, offset, length)
            6 -> parseIpv6(packet, offset, length)
            else -> null
        }
    }

    private fun parseIpv4(packet: ByteArray, offset: Int, length: Int): IpPacket? {
        if (offset + 20 > length) return null

        val headerLength = (packet[offset].toInt() and 0x0F) * 4

        if (headerLength < 20 || offset + headerLength > length) return null

        val totalLength = readU16(packet, offset + 2)
        val protocol = packet[offset + 9].toInt() and 0xFF
        val flagsAndOffset = readU16(packet, offset + 6)

        val available = length - offset - headerLength
        val declared = if (totalLength >= headerLength) totalLength - headerLength else available

        val fragmentOffset = flagsAndOffset and 0x1FFF
        val moreFragments = flagsAndOffset and 0x2000

        return IpPacket(
            version = 4,
            protocol = protocol,
            sourceAddress = ipv4Address(packet, offset + 12),
            destinationAddress = ipv4Address(packet, offset + 16),
            l4Offset = offset + headerLength,
            l4Length = minOf(available, declared),
            truncated = declared > available,
            fragmented = fragmentOffset != 0 || moreFragments != 0,
            // Only a fragment at a non-zero offset lacks the transport header; the first one of a
            // fragmented datagram carries it and is read like any other packet
            nonFirstFragment = fragmentOffset != 0,
        )
    }

    private fun parseIpv6(packet: ByteArray, offset: Int, length: Int): IpPacket? {
        if (offset + 40 > length) return null

        val payloadLength = readU16(packet, offset + 4)
        var nextHeader = packet[offset + 6].toInt() and 0xFF

        val sourceAddress = PcapAddresses.ipv6(packet, offset + 8)
        val destinationAddress = PcapAddresses.ipv6(packet, offset + 24)

        var position = offset + 40

        // What the packet claims to carry, cut at the recorded bytes
        val declaredEnd = minOf(offset + 40 + payloadLength, length)

        var fragmented = false

        var nonFirstFragment = false

        // Extension headers: hop-by-hop (0), routing (43), destination options (60),
        // fragment (44), authentication (51) - each one names the header that follows it
        var guard = 0
        headerLoop@ while (guard < 8) {
            guard++

            when (nextHeader) {
                IPV6_HOP_BY_HOP, IPV6_ROUTING, IPV6_DESTINATION_OPTIONS -> {
                    if (position + 2 > declaredEnd) return null

                    val headerLength = (packet[position + 1].toInt() and 0xFF) * 8 + 8

                    nextHeader = packet[position].toInt() and 0xFF
                    position += headerLength
                }

                IPV6_FRAGMENT -> {
                    if (position + 8 > declaredEnd) return null

                    val fragmentField = readU16(packet, position + 2)
                    val fragmentOffset = fragmentField and 0xFFF8
                    val moreFragments = fragmentField and 0x0001

                    if (fragmentOffset != 0 || moreFragments != 0) fragmented = true

                    // Only the fragment at offset 0 carries the transport header
                    if (fragmentOffset != 0) nonFirstFragment = true

                    nextHeader = packet[position].toInt() and 0xFF
                    position += 8
                }

                IPV6_AUTHENTICATION -> {
                    if (position + 2 > declaredEnd) return null

                    val headerLength = (packet[position + 1].toInt() and 0xFF) * 4 + 8

                    nextHeader = packet[position].toInt() and 0xFF
                    position += headerLength
                }

                else -> {
                    break@headerLoop
                }
            }
        }

        if (position > length) return null

        val available = length - position
        val declared = (offset + 40 + payloadLength - position).coerceAtLeast(0)

        return IpPacket(
            version = 6,
            protocol = nextHeader,
            sourceAddress = sourceAddress,
            destinationAddress = destinationAddress,
            l4Offset = position,
            l4Length = minOf(available, declared),
            truncated = declared > available,
            fragmented = fragmented,
            nonFirstFragment = nonFirstFragment,
        )
    }

    private fun readU16(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)

    private fun readU32(data: ByteArray, offset: Int): Long {
        var value = 0L

        for (index in 0 until 4) {
            value = (value shl 8) or (data[offset + index].toInt() and 0xFF).toLong()
        }

        return value
    }

    private companion object {
        const val LINK_NULL = 0
        const val LINK_LOOP = 108
        const val LINK_ETHERNET = 1
        const val LINK_RAW_OPENBSD = 14
        const val LINK_RAW_BSD = 12
        const val LINK_RAW = 101
        const val LINK_LINUX_SLL = 113
        const val LINK_IPV4 = 228
        const val LINK_IPV6 = 229
        const val LINK_LINUX_SLL2 = 276

        val SUPPORTED_LINK_TYPES = setOf(
            LINK_NULL,
            LINK_ETHERNET,
            LINK_RAW_BSD,
            LINK_RAW_OPENBSD,
            LINK_RAW,
            LINK_LINUX_SLL,
            LINK_IPV4,
            LINK_IPV6,
            LINK_LINUX_SLL2,
            LINK_LOOP,
        )

        const val ETHERTYPE_IPV4 = 0x0800
        const val ETHERTYPE_IPV6 = 0x86DD
        const val ETHERTYPE_VLAN = 0x8100
        const val ETHERTYPE_VLAN_QINQ = 0x88A8

        const val IPV6_HOP_BY_HOP = 0
        const val IPV6_ROUTING = 43
        const val IPV6_FRAGMENT = 44
        const val IPV6_AUTHENTICATION = 51
        const val IPV6_DESTINATION_OPTIONS = 60

        private const val ADDRESS_CACHE_LIMIT = 4096
    }
}
