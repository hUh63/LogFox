package com.f0x1d.logfox.pcap

/**
 * Raised when a file cannot be read as a capture at all: not a pcap / pcapng, a header that
 * cannot be interpreted, a file over the limits. Everything that is merely *cut* (a packet limit,
 * a truncated last record, a stream over its byte budget) is reported in the summary instead -
 * an import that produced something should never be reported as a failure.
 */
class PcapImportException(message: String) : Exception(message)

/** Bounds of one import. Every one of them exists to keep a hostile or huge file harmless. */
data class PcapLimits(
    val maxFileBytes: Long = MAX_FILE_BYTES,
    val maxPackets: Int = MAX_PACKETS,
    val maxStreams: Int = MAX_TCP_STREAMS,
    val maxStreamBytes: Int = MAX_STREAM_BYTES,
    val maxDnsRecords: Int = MAX_DNS_RECORDS,
    val maxHttpTransactions: Int = MAX_HTTP_TRANSACTIONS,
) {
    companion object {
        /** Anything bigger is refused before a byte is read. */
        const val MAX_FILE_BYTES = 64L * 1024 * 1024

        const val MAX_PACKETS = 200_000

        const val MAX_TCP_STREAMS = 2000

        /** Payload bytes reassembled per stream (both directions). */
        const val MAX_STREAM_BYTES = 256 * 1024

        const val MAX_DNS_RECORDS = 2000

        const val MAX_HTTP_TRANSACTIONS = 500
    }
}

/** How far an import got, for the progress line of the screen. */
data class PcapProgress(
    val bytesRead: Long,
    val packets: Int,
    val fileSize: Long? = null,
)

/** One endpoint of a TCP connection. */
data class PcapTcpEndpoint(
    val address: String,
    val port: Int,
)

/** A DNS query or answer seen in the capture. */
data class PcapDnsRecord(
    val timestampMs: Long,
    val clientAddress: String,
    val clientPort: Int,
    val serverAddress: String,
    val serverPort: Int,
    val transactionId: Int,
    val isResponse: Boolean,
    val name: String,
    val typeName: String,
    /** DNS rcode of an answer, -1 for a query. */
    val rcode: Int,
    val addresses: List<String>,
    val cname: String?,
    val ttl: Int,
)

/** One HTTP transaction: the first request of a stream and its first answer. */
data class PcapHttpTransaction(
    val streamId: Int,
    val timestampMs: Long,
    val clientAddress: String,
    val clientPort: Int,
    val serverAddress: String,
    val serverPort: Int,
    val method: String?,
    val target: String?,
    val host: String?,
    val statusCode: Int?,
    val requestHeaders: Map<String, String>,
    val responseHeaders: Map<String, String>,
    val contentType: String?,
    val requestBytes: Long,
    val responseBytes: Long,
)

/** One reassembled TCP connection. */
data class PcapTcpStream(
    val id: Int,
    val client: PcapTcpEndpoint,
    val server: PcapTcpEndpoint,
    val packets: Int,
    val bytes: Long,
    val firstTimestampMs: Long,
    val lastTimestampMs: Long,
    val syn: Boolean,
    val fin: Boolean,
    val rst: Boolean,
    val http: Boolean,
    /** Segments that could not be placed in order (a gap or a duplicate that broke the stream). */
    val gaps: Int,
)

/** What an import found. The lists are already capped by [PcapLimits]. */
data class PcapResult(
    val summary: PcapSummary,
    val dns: List<PcapDnsRecord>,
    val http: List<PcapHttpTransaction>,
    val streams: List<PcapTcpStream>,
)

/** The numbers of an import: what the screen shows at the top and the MCP tool returns. */
data class PcapSummary(
    val sourceName: String? = null,
    val format: String = "",
    val byteOrder: String = "",
    val nanosecond: Boolean = false,
    val linkType: Int = 0,
    val linkTypeName: String = "",
    val packets: Int = 0,
    val ipPackets: Int = 0,
    val ipv4Packets: Int = 0,
    val ipv6Packets: Int = 0,
    val tcpPackets: Int = 0,
    val udpPackets: Int = 0,
    val otherPackets: Int = 0,
    val fragments: Int = 0,
    val truncatedPackets: Int = 0,
    val dnsPackets: Int = 0,
    val dnsRecords: Int = 0,
    val tcpStreams: Int = 0,
    val httpTransactions: Int = 0,
    val addresses: Int = 0,
    val firstTimestampMs: Long? = null,
    val lastTimestampMs: Long? = null,
    val bytesRead: Long = 0,
    val fileSize: Long? = null,
    val stoppedEarly: Boolean = false,
    val notes: List<String> = emptyList(),
)
