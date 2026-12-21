package com.f0x1d.logfox.pcap

import com.f0x1d.logfox.net.dns.DnsCodec

/**
 * DNS records out of a capture.
 *
 * The wire format itself is not re-implemented here: [DnsCodec] already reads the questions
 * (qname + qtype) and the answers (rcode, addresses, CNAME, ttl) for the DNS tunnel, and using it
 * means a capture and the live capture agree on what a name is. The only thing it does not expose
 * is the question of a *response* - [DnsCodec.parseResponse] answers the records, not the name
 * they belong to - so the name of a response is read by [readQuestion] below, a bounded copy of
 * the same label walk (a compression pointer is a loop waiting to happen on hostile input).
 *
 * Nothing here throws: a message that cannot be read is simply not a record.
 */
internal object PcapDns {

    private const val PORT_DNS = 53

    /** Multicast DNS is the same wire format on another port, and it shows up in phone captures. */
    private const val PORT_MDNS = 5353

    private const val MAX_POINTER_JUMPS = 16

    private const val MAX_NAME_LENGTH = 255

    private const val MAX_LABEL_LENGTH = 63

    private const val FLAG_RESPONSE = 0x8000

    class Question(
        val name: String,
        val qtype: Int,
    )

    fun isDnsPort(port: Int): Boolean = port == PORT_DNS || port == PORT_MDNS

    /**
     * @param message the exact DNS message (the UDP payload), starting at its header
     * @param client the side that sent the datagram, already resolved by the caller
     */
    fun parse(
        message: ByteArray,
        timestampMs: Long,
        clientAddress: String,
        clientPort: Int,
        serverAddress: String,
        serverPort: Int,
    ): PcapDnsRecord? {
        if (message.size < DnsCodec.HEADER_SIZE) return null

        val flags = readU16(message, 2)
        val isResponse = (flags and FLAG_RESPONSE) != 0

        return if (isResponse) parseResponse(
            message = message,
            timestampMs = timestampMs,
            clientAddress = clientAddress,
            clientPort = clientPort,
            serverAddress = serverAddress,
            serverPort = serverPort,
        ) else parseQuery(
            message = message,
            timestampMs = timestampMs,
            clientAddress = clientAddress,
            clientPort = clientPort,
            serverAddress = serverAddress,
            serverPort = serverPort,
        )
    }

    private fun parseQuery(
        message: ByteArray,
        timestampMs: Long,
        clientAddress: String,
        clientPort: Int,
        serverAddress: String,
        serverPort: Int,
    ): PcapDnsRecord? {
        val query = DnsCodec.parseQuery(message, message.size) ?: return null

        return PcapDnsRecord(
            timestampMs = timestampMs,
            clientAddress = clientAddress,
            clientPort = clientPort,
            serverAddress = serverAddress,
            serverPort = serverPort,
            transactionId = query.id,
            isResponse = false,
            name = query.question.qname,
            typeName = DnsCodec.typeName(query.question.qtype),
            rcode = -1,
            addresses = emptyList(),
            cname = null,
            ttl = 0,
        )
    }

    private fun parseResponse(
        message: ByteArray,
        timestampMs: Long,
        clientAddress: String,
        clientPort: Int,
        serverAddress: String,
        serverPort: Int,
    ): PcapDnsRecord? {
        val response = DnsCodec.parseResponse(message, message.size) ?: return null
        val question = readQuestion(message)

        return PcapDnsRecord(
            timestampMs = timestampMs,
            clientAddress = clientAddress,
            clientPort = clientPort,
            serverAddress = serverAddress,
            serverPort = serverPort,
            transactionId = response.id,
            isResponse = true,
            name = question?.name.orEmpty(),
            typeName = question?.let { DnsCodec.typeName(it.qtype) }.orEmpty(),
            rcode = response.rcode,
            addresses = response.addresses,
            cname = response.cname,
            ttl = response.ttl,
        )
    }

    /** The first question of a message, if it has one (an answer to a broken query has none). */
    private fun readQuestion(message: ByteArray): Question? {
        val length = message.size

        if (length < DnsCodec.HEADER_SIZE) return null

        val questions = readU16(message, 4)
        if (questions <= 0) return null

        val name = readName(message, DnsCodec.HEADER_SIZE, length) ?: return null

        if (name.endOffset + 4 > length) return null

        return Question(name = name.value, qtype = readU16(message, name.endOffset))
    }

    private class Name(val value: String, val endOffset: Int)

    private fun readName(message: ByteArray, start: Int, length: Int): Name? {
        val builder = StringBuilder(32)

        var position = start
        var endOffset = -1
        var jumps = 0
        var total = 0

        while (true) {
            if (position < 0 || position >= length) return null

            val lengthByte = message[position].toInt() and 0xFF

            if (lengthByte == 0) {
                if (endOffset < 0) endOffset = position + 1

                break
            }

            // A pointer ends the label sequence: the bytes that follow it in the message are
            // already a name we have read (or are about to)
            if (lengthByte and 0xC0 == 0xC0) {
                if (position + 1 >= length) return null

                if (endOffset < 0) endOffset = position + 2

                jumps++
                if (jumps > MAX_POINTER_JUMPS) return null

                position = ((lengthByte and 0x3F) shl 8) or (message[position + 1].toInt() and 0xFF)

                continue
            }

            if (lengthByte > MAX_LABEL_LENGTH) return null
            if (position + 1 + lengthByte > length) return null

            total += lengthByte + 1
            if (total > MAX_NAME_LENGTH) return null

            if (builder.isNotEmpty()) builder.append('.')

            for (index in 0 until lengthByte) {
                val char = message[position + 1 + index].toInt() and 0xFF

                builder.append(if (char in 0x21..0x7E) char.toChar() else '?')
            }

            position += 1 + lengthByte
        }

        val name = builder.toString()

        return Name(if (name.isEmpty()) "." else name, endOffset)
    }

    private fun readU16(data: ByteArray, offset: Int): Int {
        if (offset < 0 || offset + 2 > data.size) return 0

        return ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)
    }
}
