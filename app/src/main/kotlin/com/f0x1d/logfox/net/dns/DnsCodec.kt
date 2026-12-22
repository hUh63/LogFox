package com.f0x1d.logfox.net.dns

/**
 * Minimal DNS wire format reader/writer.
 *
 * Only what a DNS-only tunnel needs: read the question of a query, read the answer section of a
 * response (A / AAAA / CNAME, following compression pointers), and build a SERVFAIL so an app
 * never has to wait for its own timeout when we cannot answer.
 *
 * Every read is bounds checked and the pointer chase is capped, because the bytes come straight
 * from the network: a malformed packet must produce `null` (and a SERVFAIL), never an exception
 * on the tun reader thread.
 */
object DnsCodec {

    const val TYPE_A = 1
    const val TYPE_NS = 2
    const val TYPE_CNAME = 5
    const val TYPE_SOA = 6
    const val TYPE_PTR = 12
    const val TYPE_MX = 15
    const val TYPE_TXT = 16
    const val TYPE_AAAA = 28
    const val TYPE_SRV = 33
    const val TYPE_NAPTR = 35
    const val TYPE_HTTPS = 65

    const val RCODE_NOERROR = 0
    const val RCODE_SERVFAIL = 2

    const val HEADER_SIZE = 12

    /** Only `IN` answers carry addresses we can use; the constant keeps the check readable. */
    private const val CLASS_IN = 1

    private const val FLAG_RESPONSE = 0x8000
    private const val FLAG_RECURSION_DESIRED = 0x0100
    private const val FLAG_RECURSION_AVAILABLE = 0x0080

    private const val MAX_POINTER_JUMPS = 16
    private const val MAX_LABELS = 64
    private const val MAX_NAME_LENGTH = 255

    /**
     * Addresses kept from one response. A resolver answer is small; a hostile one can declare
     * thousands of A records and the UI / MCP output would grow with it.
     */
    private const val MAX_ADDRESSES = 8

    data class Question(
        val qname: String,
        val qtype: Int,
        val qclass: Int,
        /** Offset of the first byte after the question. */
        val endOffset: Int,
    )

    data class Query(
        val id: Int,
        val flags: Int,
        val question: Question,
        /**
         * The packet as received, so a failure can be answered without re-encoding anything.
         *
         * When the whole datagram was parsed this is the caller's own array (no copy), see
         * [parseQuery]: treat it as read only, never write into it.
         */
        val bytes: ByteArray,
    )

    data class Response(
        val id: Int,
        val rcode: Int,
        /** A then AAAA addresses, in the order the resolver returned them. */
        val addresses: List<String>,
        val cname: String?,
        /** Smallest TTL of the answers, 0 when there is none. */
        val ttl: Int,
    )

    /** Human readable record type, for the UI and the MCP output. */
    fun typeName(qtype: Int): String = when (qtype) {
        TYPE_A -> "A"
        TYPE_AAAA -> "AAAA"
        TYPE_CNAME -> "CNAME"
        TYPE_NAPTR -> "NAPTR"
        TYPE_MX -> "MX"
        TYPE_TXT -> "TXT"
        TYPE_NS -> "NS"
        TYPE_SOA -> "SOA"
        TYPE_PTR -> "PTR"
        TYPE_SRV -> "SRV"
        TYPE_HTTPS -> "HTTPS"
        else -> "TYPE$qtype"
    }

    fun readTxid(packet: ByteArray, length: Int = packet.size): Int? = readU16(packet, 0, length)

    fun parseQuery(packet: ByteArray, length: Int = packet.size): Query? {
        if (length < HEADER_SIZE || length > packet.size) return null

        val id = readU16(packet, 0, length) ?: return null
        val flags = readU16(packet, 2, length) ?: return null

        // A response on the query path means we are looking at a loop; do not touch it
        if (flags and FLAG_RESPONSE != 0) return null

        val questions = readU16(packet, 4, length) ?: return null
        if (questions != 1) return null

        val name = readName(packet, HEADER_SIZE, length) ?: return null
        val qtype = readU16(packet, name.endOffset, length) ?: return null
        val qclass = readU16(packet, name.endOffset + 2, length) ?: return null

        return Query(
            id = id,
            flags = flags,
            question = Question(
                qname = name.value,
                qtype = qtype,
                qclass = qclass,
                endOffset = name.endOffset + 4,
            ),
            // `Ipv4.parseUdp` hands out a private array holding exactly this datagram, so when
            // the whole thing was read there is nothing to copy: the payload already is that
            // array. A shorter length still needs its own copy
            bytes = if (length == packet.size) packet else packet.copyOfRange(0, length),
        )
    }

    fun parseResponse(packet: ByteArray, length: Int = packet.size): Response? {
        if (length < HEADER_SIZE || length > packet.size) return null

        val id = readU16(packet, 0, length) ?: return null
        val flags = readU16(packet, 2, length) ?: return null
        if (flags and FLAG_RESPONSE == 0) return null

        val rcode = flags and 0x000F
        val questions = readU16(packet, 4, length) ?: return null
        val answers = readU16(packet, 6, length) ?: return null

        var offset = HEADER_SIZE
        repeat(questions) {
            val question = readName(packet, offset, length) ?: return null
            offset = question.endOffset + 4
            if (offset > length) return null
        }

        val addresses = ArrayList<String>(4)
        var cname: String? = null
        var smallestTtl = Long.MAX_VALUE

        repeat(answers) {
            val owner = readName(packet, offset, length) ?: return null
            offset = owner.endOffset

            val type = readU16(packet, offset, length) ?: return null
            val klass = readU16(packet, offset + 2, length) ?: return null
            val ttl = readU32(packet, offset + 4, length) ?: return null
            val dataLength = readU16(packet, offset + 8, length) ?: return null

            val dataStart = offset + 10
            val dataEnd = dataStart + dataLength
            if (dataEnd > length) return null

            when {
                type == TYPE_A && klass == CLASS_IN && dataLength == 4 ->
                    if (addresses.size < MAX_ADDRESSES) addresses.add(Ipv4.format(packet, dataStart, length))

                type == TYPE_AAAA && klass == CLASS_IN && dataLength == 16 ->
                    if (addresses.size < MAX_ADDRESSES) addresses.add(formatIpv6(packet, dataStart, length))

                type == TYPE_CNAME && dataLength > 0 -> {
                    val target = readName(packet, dataStart, length)
                    if (target != null && cname == null) cname = target.value
                }
            }

            if (ttl < smallestTtl) smallestTtl = ttl

            offset = dataEnd
        }

        return Response(
            id = id,
            rcode = rcode,
            addresses = addresses,
            cname = cname,
            ttl = if (smallestTtl == Long.MAX_VALUE) 0 else smallestTtl.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
        )
    }

    /**
     * A SERVFAIL carrying the original question, so the client sees a real DNS answer instead of
     * a silent drop. Returns null only when the packet is too short to hold a DNS header at all.
     */
    fun buildServFailResponse(query: ByteArray, length: Int = query.size): ByteArray? {
        if (length < HEADER_SIZE || length > query.size) return null

        val id = readU16(query, 0, length) ?: 0
        val queryFlags = readU16(query, 2, length) ?: 0

        // QR = 1, RD copied from the query, RA = 1 (a resolver did look at it), RCODE = SERVFAIL
        val flags = FLAG_RESPONSE or
            (queryFlags and FLAG_RECURSION_DESIRED) or
            FLAG_RECURSION_AVAILABLE or
            RCODE_SERVFAIL

        var questionEnd = HEADER_SIZE
        val questions = readU16(query, 4, length) ?: 0
        if (questions > 0) {
            val name = readName(query, HEADER_SIZE, length)
            if (name != null && name.endOffset + 4 <= length) questionEnd = name.endOffset + 4
        }

        val body = if (questionEnd > HEADER_SIZE) {
            query.copyOfRange(HEADER_SIZE, questionEnd)
        } else {
            ByteArray(0)
        }

        val header = buildHeader(
            id = id,
            flags = flags,
            questions = if (body.isEmpty()) 0 else 1,
            answers = 0,
            authorities = 0,
            additionals = 0,
        )

        return header + body
    }

    fun buildHeader(
        id: Int,
        flags: Int,
        questions: Int,
        answers: Int,
        authorities: Int,
        additionals: Int,
    ): ByteArray {
        val header = ByteArray(HEADER_SIZE)
        writeU16(header, 0, id)
        writeU16(header, 2, flags)
        writeU16(header, 4, questions)
        writeU16(header, 6, answers)
        writeU16(header, 8, authorities)
        writeU16(header, 10, additionals)
        return header
    }

    private class Name(val value: String, val endOffset: Int)

    /**
     * Reads a (possibly compressed) name starting at [start].
     *
     * [Name.endOffset] is where the *caller* has to continue reading: right after the first
     * pointer when the name was compressed, right after the terminating zero otherwise.
     */
    private fun readName(packet: ByteArray, start: Int, length: Int): Name? {
        val builder = StringBuilder()
        var position = start
        var endOffset = -1
        var jumps = 0
        var labels = 0

        while (true) {
            if (position < 0 || position >= length) return null

            val size = packet[position].toInt() and 0xFF

            if (size == 0) {
                if (endOffset < 0) endOffset = position + 1
                break
            }

            if (size and 0xC0 == 0xC0) {
                if (position + 1 >= length) return null

                val pointer = ((size and 0x3F) shl 8) or (packet[position + 1].toInt() and 0xFF)
                if (endOffset < 0) endOffset = position + 2

                // A pointer to a pointer to a pointer ... is the classic way to hang a resolver
                if (pointer >= length || ++jumps > MAX_POINTER_JUMPS) return null

                position = pointer
                continue
            }

            // 0x40/0x80 label types are reserved and must be treated as a format error
            if (size and 0xC0 != 0) return null

            val next = position + 1 + size
            if (next > length) return null
            if (++labels > MAX_LABELS) return null

            if (builder.isNotEmpty()) builder.append('.')
            builder.append(sanitizeLabel(packet, position + 1, size))

            if (builder.length > MAX_NAME_LENGTH) return null

            position = next
        }

        return Name(builder.toString(), endOffset)
    }

    /**
     * A label as text, with every control character (and DEL) replaced by `?`.
     *
     * The bytes come from the network: a name full of 0x01 / 0x1B ended up as the qname of a row
     * in the list, in the MCP output and in the log - a terminal escape sequence in there is a
     * real problem for whoever reads the log.
     */
    private fun sanitizeLabel(packet: ByteArray, offset: Int, size: Int): String {
        val label = String(packet, offset, size, Charsets.ISO_8859_1)

        if (label.none { char -> isControl(char) }) return label

        return buildString(label.length) {
            label.forEach { char -> append(if (isControl(char)) '?' else char) }
        }
    }

    private fun isControl(char: Char): Boolean = char.code < 0x20 || char.code == 0x7F

    private fun formatIpv6(packet: ByteArray, offset: Int, length: Int): String {
        if (offset < 0 || offset + 16 > length) return ""

        val groups = IntArray(8) {
            ((packet[offset + it * 2].toInt() and 0xFF) shl 8) or (packet[offset + it * 2 + 1].toInt() and 0xFF)
        }

        // RFC 5952: compress the longest run of at least two zero groups
        var bestStart = -1
        var bestLength = 0
        var index = 0
        while (index < groups.size) {
            if (groups[index] == 0) {
                var end = index
                while (end < groups.size && groups[end] == 0) end++
                if (end - index > bestLength) {
                    bestLength = end - index
                    bestStart = index
                }
                index = end
            } else {
                index++
            }
        }
        if (bestLength < 2) {
            bestStart = -1
            bestLength = 0
        }

        val builder = StringBuilder()
        index = 0
        while (index < groups.size) {
            if (index == bestStart) {
                builder.append("::")
                index += bestLength
                continue
            }
            if (builder.isNotEmpty() && builder.last() != ':') builder.append(':')
            builder.append(Integer.toHexString(groups[index]))
            index++
        }

        return if (builder.isEmpty()) "::" else builder.toString()
    }

    private fun readU16(packet: ByteArray, offset: Int, length: Int): Int? {
        if (offset < 0 || offset + 2 > length) return null

        return ((packet[offset].toInt() and 0xFF) shl 8) or (packet[offset + 1].toInt() and 0xFF)
    }

    private fun readU32(packet: ByteArray, offset: Int, length: Int): Long? {
        if (offset < 0 || offset + 4 > length) return null

        var value = 0L
        for (index in 0 until 4) {
            value = (value shl 8) or (packet[offset + index].toInt() and 0xFF).toLong()
        }

        return value
    }

    private fun writeU16(packet: ByteArray, offset: Int, value: Int) {
        packet[offset] = ((value shr 8) and 0xFF).toByte()
        packet[offset + 1] = (value and 0xFF).toByte()
    }
}
