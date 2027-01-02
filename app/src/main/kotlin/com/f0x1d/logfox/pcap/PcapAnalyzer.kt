package com.f0x1d.logfox.pcap

import com.f0x1d.logfox.nativebridge.LogFoxNative
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.InputStream
import javax.inject.Inject
import kotlin.coroutines.coroutineContext

/**
 * Reads a capture file (classic pcap, pcapng and snoop) into the summary, the DNS records, the
 * HTTP transactions and the TCP streams of [PcapResult].
 *
 * The whole analysis runs in Rust (`liblogfox_native.so`, module `pcap`): container parsing,
 * packet decoding, TCP reassembly, HTTP probing and DNS wire reading. This Kotlin class only
 * streams the input into the native session in 64 KB chunks and maps the JSON result to the
 * model; the chunk loop is cancellable and the native buffer never holds more than one record,
 * so a 64 MB capture costs the same heap as a 64 KB one.
 *
 * Only a file that cannot be read at all throws [PcapImportException]. Everything that is
 * merely *cut* (a packet limit, a truncated last record, a stream over its byte budget) is
 * reported in the summary notes instead.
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
            val session = LogFoxNative.openPcapSession(
                maxFileBytes = limits.maxFileBytes,
                maxPackets = limits.maxPackets,
                maxStreams = limits.maxStreams,
                maxStreamBytes = limits.maxStreamBytes,
                maxDnsRecords = limits.maxDnsRecords,
                maxHttpTransactions = limits.maxHttpTransactions,
            ) ?: throw PcapImportException(
                "the native capture analyzer is not available on this device",
            )

            try {
                val buffer = ByteArray(BUFFER_BYTES)
                var bytesRead = 0L
                var reportedPackets = -1
                var outcome = 0

                while (true) {
                    coroutineContext.ensureActive()

                    val read = input.read(buffer)

                    if (read < 0) {
                        outcome = feed(session, buffer, 0, eof = true)

                        break
                    }

                    if (read == 0) continue

                    bytesRead += read

                    outcome = feed(session, buffer, read, eof = false)

                    if (outcome == FEED_DONE) break

                    if (outcome == FEED_ERROR) {
                        throw PcapImportException(session.error() ?: "the capture could not be read")
                    }

                    if (onProgress != null) {
                        val packets = session.packets()

                        if (packets != reportedPackets &&
                            (reportedPackets < 0 || packets - reportedPackets >= PROGRESS_EVERY)
                        ) {
                            reportedPackets = packets
                            onProgress(PcapProgress(bytesRead, packets, fileSize))
                        }
                    }
                }

                if (outcome == FEED_ERROR) {
                    throw PcapImportException(session.error() ?: "the capture could not be read")
                }

                val json = session.finish(sourceName, fileSize)
                    ?: throw PcapImportException("the capture analysis returned no result")

                parseResult(json)
            } finally {
                session.close()
            }
        }
    }

    private fun feed(
        session: LogFoxNative.PcapSession,
        buffer: ByteArray,
        length: Int,
        eof: Boolean,
    ): Int {
        val code = session.feed(buffer, 0, length, eof)

        if (code == FEED_UNKNOWN_HANDLE) {
            throw PcapImportException(session.error() ?: "the native capture session was lost")
        }

        return code
    }

    private fun parseResult(json: String): PcapResult {
        val root = try {
            JsonParser.parseString(json).asJsonObject
        } catch (error: RuntimeException) {
            throw PcapImportException("the capture analysis returned an unreadable result")
        }

        if (root.get("ok")?.takeIf { !it.isJsonNull }?.asBoolean != true) {
            val error = root.get("error")?.takeIf { it.isJsonPrimitive }?.asString

            throw PcapImportException(error ?: "the capture could not be read")
        }

        val summaryJson = root.getAsJsonObject("summary")
        val summary = PcapSummary(
            sourceName = summaryJson.stringOrNull("sourceName"),
            format = summaryJson.stringOrEmpty("format"),
            byteOrder = summaryJson.stringOrEmpty("byteOrder"),
            nanosecond = summaryJson.boolOrFalse("nanosecond"),
            linkType = summaryJson.intOrZero("linkType"),
            linkTypeName = summaryJson.stringOrEmpty("linkTypeName"),
            packets = summaryJson.intOrZero("packets"),
            ipPackets = summaryJson.intOrZero("ipPackets"),
            ipv4Packets = summaryJson.intOrZero("ipv4Packets"),
            ipv6Packets = summaryJson.intOrZero("ipv6Packets"),
            tcpPackets = summaryJson.intOrZero("tcpPackets"),
            udpPackets = summaryJson.intOrZero("udpPackets"),
            otherPackets = summaryJson.intOrZero("otherPackets"),
            fragments = summaryJson.intOrZero("fragments"),
            truncatedPackets = summaryJson.intOrZero("truncatedPackets"),
            dnsPackets = summaryJson.intOrZero("dnsPackets"),
            dnsRecords = summaryJson.intOrZero("dnsRecords"),
            tcpStreams = summaryJson.intOrZero("tcpStreams"),
            httpTransactions = summaryJson.intOrZero("httpTransactions"),
            addresses = summaryJson.intOrZero("addresses"),
            firstTimestampMs = summaryJson.longOrNull("firstTimestampMs"),
            lastTimestampMs = summaryJson.longOrNull("lastTimestampMs"),
            bytesRead = summaryJson.longOrZero("bytesRead"),
            fileSize = summaryJson.longOrNull("fileSize"),
            stoppedEarly = summaryJson.boolOrFalse("stoppedEarly"),
            notes = summaryJson.getAsJsonArray("notes").map { it.asString },
        )

        val dns = root.getAsJsonArray("dns").map { element ->
            val record = element.asJsonObject

            PcapDnsRecord(
                timestampMs = record.longOrZero("timestampMs"),
                clientAddress = record.stringOrEmpty("clientAddress"),
                clientPort = record.intOrZero("clientPort"),
                serverAddress = record.stringOrEmpty("serverAddress"),
                serverPort = record.intOrZero("serverPort"),
                transactionId = record.intOrZero("transactionId"),
                isResponse = record.boolOrFalse("isResponse"),
                name = record.stringOrEmpty("name"),
                typeName = record.stringOrEmpty("typeName"),
                rcode = record.intOrZero("rcode"),
                addresses = record.getAsJsonArray("addresses").map { it.asString },
                cname = record.stringOrNull("cname"),
                ttl = record.intOrZero("ttl"),
            )
        }

        val http = root.getAsJsonArray("http").map { element ->
            val transaction = element.asJsonObject

            PcapHttpTransaction(
                streamId = transaction.intOrZero("streamId"),
                timestampMs = transaction.longOrZero("timestampMs"),
                clientAddress = transaction.stringOrEmpty("clientAddress"),
                clientPort = transaction.intOrZero("clientPort"),
                serverAddress = transaction.stringOrEmpty("serverAddress"),
                serverPort = transaction.intOrZero("serverPort"),
                method = transaction.stringOrNull("method"),
                target = transaction.stringOrNull("target"),
                host = transaction.stringOrNull("host"),
                statusCode = transaction.intOrNull("statusCode"),
                requestHeaders = transaction.headers("requestHeaders"),
                responseHeaders = transaction.headers("responseHeaders"),
                contentType = transaction.stringOrNull("contentType"),
                requestBytes = transaction.longOrZero("requestBytes"),
                responseBytes = transaction.longOrZero("responseBytes"),
            )
        }

        val streams = root.getAsJsonArray("streams").map { element ->
            val stream = element.asJsonObject

            PcapTcpStream(
                id = stream.intOrZero("id"),
                client = PcapTcpEndpoint(
                    address = stream.stringOrEmpty("clientAddress"),
                    port = stream.intOrZero("clientPort"),
                ),
                server = PcapTcpEndpoint(
                    address = stream.stringOrEmpty("serverAddress"),
                    port = stream.intOrZero("serverPort"),
                ),
                packets = stream.intOrZero("packets"),
                bytes = stream.longOrZero("bytes"),
                firstTimestampMs = stream.longOrZero("firstTimestampMs"),
                lastTimestampMs = stream.longOrZero("lastTimestampMs"),
                syn = stream.boolOrFalse("syn"),
                fin = stream.boolOrFalse("fin"),
                rst = stream.boolOrFalse("rst"),
                http = stream.boolOrFalse("http"),
                gaps = stream.intOrZero("gaps"),
            )
        }

        return PcapResult(
            summary = summary,
            dns = dns,
            http = http,
            streams = streams,
        )
    }

    private fun JsonObject.stringOrNull(name: String): String? {
        val value = get(name) ?: return null

        return if (value.isJsonNull) null else value.asString
    }

    private fun JsonObject.stringOrEmpty(name: String): String = stringOrNull(name).orEmpty()

    private fun JsonObject.intOrZero(name: String): Int = intOrNull(name) ?: 0

    private fun JsonObject.intOrNull(name: String): Int? {
        val value = get(name) ?: return null

        return if (value.isJsonNull) null else value.asInt
    }

    private fun JsonObject.longOrZero(name: String): Long = longOrNull(name) ?: 0L

    private fun JsonObject.longOrNull(name: String): Long? {
        val value = get(name) ?: return null

        return if (value.isJsonNull) null else value.asLong
    }

    private fun JsonObject.boolOrFalse(name: String): Boolean {
        val value = get(name) ?: return false

        return !value.isJsonNull && value.asBoolean
    }

    private fun JsonObject.headers(name: String): Map<String, String> {
        val value = get(name) ?: return emptyMap()

        if (value.isJsonNull || !value.isJsonObject) return emptyMap()

        val headers = LinkedHashMap<String, String>()

        value.asJsonObject.entrySet().forEach { (key, headerValue) ->
            headers[key] = if (headerValue.isJsonNull) "" else headerValue.asString
        }

        return headers
    }

    private fun formatBytes(bytes: Long): String = when {
        bytes >= 1024L * 1024L -> "${bytes / (1024L * 1024L)} MB"
        bytes >= 1024L -> "${bytes / 1024L} KB"
        else -> "$bytes bytes"
    }

    private companion object {
        const val BUFFER_BYTES = 64 * 1024

        const val PROGRESS_EVERY = 256

        const val FEED_DONE = 2

        const val FEED_ERROR = 1

        const val FEED_UNKNOWN_HANDLE = -1
    }
}
