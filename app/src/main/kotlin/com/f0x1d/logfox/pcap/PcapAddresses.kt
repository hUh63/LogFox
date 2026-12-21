package com.f0x1d.logfox.pcap

/**
 * Address formatting for the packets read out of a capture.
 *
 * The DNS side of the app already has an IPv4 formatter, but it lives next to the tun reader and
 * only handles IPv4; a capture carries both families and IPv6 has to be compressed the way
 * RFC 5952 asks for (a capture of a CDN is unreadable otherwise). Every read here is bound by the
 * length the caller already validated.
 */
internal object PcapAddresses {

    const val IPV4_LENGTH = 4

    const val IPV6_LENGTH = 16

    fun ipv4(bytes: ByteArray, offset: Int): String = buildString(15) {
        for (index in 0 until IPV4_LENGTH) {
            if (index > 0) append('.')

            append(bytes[offset + index].toInt() and 0xFF)
        }
    }

    /**
     * IPv6 as 8 groups of lowercase hex, with the longest run of two or more zero groups
     * replaced by `::` (the first run wins a tie, as the RFC asks).
     */
    fun ipv6(bytes: ByteArray, offset: Int): String {
        val groups = IntArray(8) { index ->
            ((bytes[offset + index * 2].toInt() and 0xFF) shl 8) or
                (bytes[offset + index * 2 + 1].toInt() and 0xFF)
        }

        var bestStart = -1
        var bestLength = 0

        var index = 0
        while (index < 8) {
            if (groups[index] != 0) {
                index++

                continue
            }

            var end = index
            while (end < 8 && groups[end] == 0) end++

            val runLength = end - index

            if (runLength > bestLength && runLength >= 2) {
                bestLength = runLength
                bestStart = index
            }

            index = end
        }

        val builder = StringBuilder(39)

        index = 0
        while (index < 8) {
            if (index == bestStart) {
                builder.append("::")
                index += bestLength

                continue
            }

            if (builder.isNotEmpty() && builder[builder.length - 1] != ':') builder.append(':')

            builder.append(groups[index].toString(16))

            index++
        }

        return builder.toString()
    }
}
