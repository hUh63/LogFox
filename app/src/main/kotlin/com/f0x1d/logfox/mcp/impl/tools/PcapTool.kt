package com.f0x1d.logfox.mcp.impl.tools

import com.f0x1d.logfox.mcp.api.McpTool
import com.f0x1d.logfox.mcp.api.ToolResult
import com.f0x1d.logfox.mcp.impl.intOrNull
import com.f0x1d.logfox.mcp.impl.stringOrNull
import com.f0x1d.logfox.pcap.PcapDnsRecord
import com.f0x1d.logfox.pcap.PcapFormat
import com.f0x1d.logfox.pcap.PcapHttpTransaction
import com.f0x1d.logfox.pcap.PcapImportException
import com.f0x1d.logfox.pcap.PcapResult
import com.f0x1d.logfox.pcap.PcapStore
import com.f0x1d.logfox.pcap.PcapSummary
import com.f0x1d.logfox.pcap.PcapTcpStream
import com.google.gson.JsonArray
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.FileNotFoundException
import java.util.Locale

/**
 * `pcap`: offline analysis of a capture file (classic pcap or pcapng).
 *
 * `action=import` reads a file the app process can open and keeps the result in memory; every
 * other action reads that one result, so `summary` / `dns` / `http` / `streams` never touch the
 * file again. `reset` drops it.
 *
 * Importing by path is limited by Android itself: since Android 11 the app can only read its own
 * files and the ones the user picked in a system picker, so a `/sdcard/...` path usually fails
 * with EACCES. Nothing is added to the manifest for this (no storage permission); the failure is
 * reported with what to do instead - import the capture from the PCAP screen, then query it here.
 */
class PcapTool(
    private val store: PcapStore,
) : McpTool {

    override val name: String = "pcap"

    override val description: String =
        "Offline analysis of a capture file (classic .pcap with either byte order, or .pcapng). " +
            "Actions: import (needs path - reads the file, keeps the result in memory), summary " +
            "(the counters of the last import: packets, IPv4/IPv6/TCP/UDP, fragments, unique " +
            "addresses, DNS/HTTP/TCP counts, time range, notes about limits that were hit), dns " +
            "(the DNS queries and answers), http (the HTTP transactions reassembled from TCP), " +
            "streams (the TCP connections: endpoints, packets, bytes, flags, HTTP flag, gaps) and " +
            "reset (drops the stored result). Filters: limit (default $DEFAULT_LIMIT, max " +
            "$MAX_LIMIT), contains (substring of a name / url / address), status (HTTP status " +
            "code). Importing by path only works for files this app can read: on Android 11+ a " +
            "/sdcard path usually is not one of them - import from the PCAP screen instead, the " +
            "result of that import is what summary/dns/http/streams return."

    override val inputSchema: JsonObject = JsonObject().apply {
        addProperty("type", "object")

        add(
            "properties",
            JsonObject().apply {
                add(
                    "action",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty(
                            "description",
                            "import, summary, dns, http, streams or reset (default summary)",
                        )
                    },
                )
                add(
                    "path",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty(
                            "description",
                            "Path of the capture to import (action=import only)",
                        )
                    },
                )
                add(
                    "limit",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty(
                            "description",
                            "Maximum number of rows (default $DEFAULT_LIMIT, max $MAX_LIMIT)",
                        )
                    },
                )
                add(
                    "contains",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty(
                            "description",
                            "Only rows whose name / url / address contains this substring",
                        )
                    },
                )
                add(
                    "status",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty("description", "Only HTTP transactions with this status code")
                    },
                )
            },
        )
    }

    override val outputSchema: JsonObject = objectSchema(
        "imported" to prop("boolean"),
        "summary" to prop("object"),
        "dns" to arraySchema(),
        "http" to arraySchema(),
        "streams" to arraySchema(),
        "total" to prop("integer"),
        "returned" to prop("integer"),
        "note" to prop("string"),
    )

    override suspend fun call(params: JsonObject): ToolResult = try {
        val action = params.stringOrNull("action")
            ?.trim()
            ?.lowercase(Locale.ROOT)
            ?.takeIf { it.isNotEmpty() }
            ?: ACTION_SUMMARY

        when (action) {
            ACTION_IMPORT -> importAction(params)
            ACTION_RESET -> reset()
            ACTION_SUMMARY -> summary()
            ACTION_DNS -> dns(params)
            ACTION_HTTP -> http(params)
            ACTION_STREAMS -> streams(params)
            else -> ToolResult.Error(
                "Unknown action '$action'. Use import, summary, dns, http, streams or reset.",
                badRequest = true,
            )
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: IllegalArgumentException) {
        // Parameter validation errors are client faults (HTTP 400 on REST, not 500).
        ToolResult.Error(e.message ?: "Invalid arguments", badRequest = true)
    } catch (e: Exception) {
        Timber.e(e, "MCP pcap failed")

        ToolResult.Error("The capture analysis failed: ${e.message}")
    }

    private suspend fun importAction(params: JsonObject): ToolResult {
        val path = params.stringOrNull("path")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: return ToolResult.Error(
                "action=import needs path=<absolute path of a .pcap / .pcapng file>",
                badRequest = true,
            )

        return try {
            val result = withContext(Dispatchers.IO) { store.importPath(path) }

            summaryResult(result, "Imported $path")
        } catch (e: PcapImportException) {
            ToolResult.Error("could not import $path: ${e.message}", badRequest = true)
        } catch (e: FileNotFoundException) {
            ToolResult.Error(
                "could not read $path: ${e.message}. On Android 11+ this app cannot read files " +
                    "under /sdcard that it did not create - open the PCAP screen, import the " +
                    "capture with the system picker, and then use action=summary / dns / http / " +
                    "streams here.",
                badRequest = true,
            )
        } catch (e: SecurityException) {
            ToolResult.Error(
                "no permission to read $path: ${e.message}. Import the capture from the PCAP " +
                    "screen (system picker) instead, then query it with action=summary.",
                badRequest = true,
            )
        }
    }

    private fun reset(): ToolResult {
        store.clear()

        return ToolResult.text(
            "The stored capture was dropped. Run action=import (or import from the PCAP screen) " +
                "before asking for a summary again.",
            JsonObject().apply { addProperty("imported", false) },
        )
    }

    private fun summary(): ToolResult {
        val result = store.current() ?: return nothingImported()

        return summaryResult(result, null)
    }

    private fun dns(params: JsonObject): ToolResult {
        val result = store.current() ?: return nothingImported()

        val limit = limit(params)
        val contains = contains(params)

        val matched = result.dns.filter { record ->
            contains == null || record.name.lowercase(Locale.ROOT).contains(contains)
        }

        val selected = matched.take(limit)

        val rows = JsonArray().apply { selected.forEach { record -> add(record.toJson()) } }

        val json = JsonObject().apply {
            addProperty("imported", true)
            addProperty("total", matched.size)
            addProperty("returned", selected.size)
            add("summary", result.summary.toJson())
            add("dns", rows)
        }

        val text = buildString {
            append("DNS records: ").append(matched.size).append(" matched, ")
            append(selected.size).append(" shown\n")

            if (selected.isEmpty()) append("Nothing matched.\n")

            selected.forEach { record -> append(describe(record)).append('\n') }
        }.trimEnd()

        return ToolResult.text(text, json)
    }

    private fun http(params: JsonObject): ToolResult {
        val result = store.current() ?: return nothingImported()

        val limit = limit(params)
        val contains = contains(params)
        val status = params.intOrNull("status")

        val matched = result.http.filter { transaction ->
            val statusMatches = status == null || transaction.statusCode == status

            val haystack = buildString {
                append(transaction.method.orEmpty()).append(' ')
                append(transaction.target.orEmpty()).append(' ')
                append(transaction.host.orEmpty())
            }.lowercase(Locale.ROOT)

            statusMatches && (contains == null || haystack.contains(contains))
        }

        val selected = matched.take(limit)

        val rows = JsonArray().apply { selected.forEach { transaction -> add(transaction.toJson()) } }

        val json = JsonObject().apply {
            addProperty("imported", true)
            addProperty("total", matched.size)
            addProperty("returned", selected.size)
            add("summary", result.summary.toJson())
            add("http", rows)
        }

        val text = buildString {
            append("HTTP transactions: ").append(matched.size).append(" matched, ")
            append(selected.size).append(" shown\n")

            if (selected.isEmpty()) append("Nothing matched.\n")

            selected.forEach { transaction -> append(describe(transaction)).append('\n') }
        }.trimEnd()

        return ToolResult.text(text, json)
    }

    private fun streams(params: JsonObject): ToolResult {
        val result = store.current() ?: return nothingImported()

        val limit = limit(params)
        val contains = contains(params)

        val matched = result.streams.filter { stream ->
            contains == null || stream.client.address.lowercase(Locale.ROOT).contains(contains) ||
                stream.server.address.lowercase(Locale.ROOT).contains(contains)
        }

        val selected = matched.take(limit)

        val rows = JsonArray().apply { selected.forEach { stream -> add(stream.toJson()) } }

        val json = JsonObject().apply {
            addProperty("imported", true)
            addProperty("total", matched.size)
            addProperty("returned", selected.size)
            add("summary", result.summary.toJson())
            add("streams", rows)
        }

        val text = buildString {
            append("TCP streams: ").append(matched.size).append(" matched, ")
            append(selected.size).append(" shown\n")

            if (selected.isEmpty()) append("Nothing matched.\n")

            selected.forEach { stream -> append(describe(stream)).append('\n') }
        }.trimEnd()

        return ToolResult.text(text, json)
    }

    private fun nothingImported(): ToolResult = ToolResult.Error(
        "no capture is loaded: run pcap(action=import, path=/path/to/file.pcap) first, or " +
            "import it from the PCAP screen (the system picker) - the result of that import is " +
            "what this tool answers from.",
        badRequest = true,
    )

    private fun summaryResult(result: PcapResult, prefix: String?): ToolResult {
        val json = JsonObject().apply {
            addProperty("imported", true)
            add("summary", result.summary.toJson())
        }

        val text = buildString {
            prefix?.let { value -> append(value).append('\n') }

            append(describe(result.summary))
        }

        return ToolResult.text(text, json)
    }

    private fun limit(params: JsonObject): Int =
        (params.intOrNull("limit") ?: DEFAULT_LIMIT).coerceIn(1, MAX_LIMIT)

    private fun contains(params: JsonObject): String? = params.stringOrNull("contains")
        ?.trim()
        ?.lowercase(Locale.ROOT)
        ?.takeIf { it.isNotEmpty() }

    private fun describe(summary: PcapSummary): String = buildString {
        append("capture: ").append(summary.sourceName ?: "(unnamed)")
        append(" · ").append(summary.format)
        append(" · ").append(summary.byteOrder).append("-endian")
        if (summary.nanosecond) append(" · nanosecond timestamps")
        append(" · link ").append(summary.linkTypeName)
        append('\n')

        append("packets: ").append(summary.packets)
        append(" (ip ").append(summary.ipPackets)
        append(", v4 ").append(summary.ipv4Packets)
        append(", v6 ").append(summary.ipv6Packets)
        append(", tcp ").append(summary.tcpPackets)
        append(", udp ").append(summary.udpPackets)
        append(", other ").append(summary.otherPackets)
        append(", fragments ").append(summary.fragments)
        append(", truncated ").append(summary.truncatedPackets)
        append(")\n")

        append("addresses: ").append(summary.addresses)
        append(" · dns ").append(summary.dnsRecords)
        append(" · http ").append(summary.httpTransactions)
        append(" · tcp streams ").append(summary.tcpStreams)
        append('\n')

        val first = summary.firstTimestampMs
        val last = summary.lastTimestampMs

        if (first != null && last != null) {
            append("time: ").append(PcapFormat.clock(first)).append(" – ")
                .append(PcapFormat.clock(last)).append('\n')
        }

        append("read: ").append(PcapFormat.bytes(summary.bytesRead))

        summary.fileSize?.let { size -> append(" of ").append(PcapFormat.bytes(size)) }

        if (summary.stoppedEarly) append(" (stopped at a limit)")

        append('\n')

        summary.notes.forEach { note -> append("note: ").append(note).append('\n') }
    }.trimEnd()

    private fun describe(record: PcapDnsRecord): String = buildString {
        append(PcapFormat.time(record.timestampMs)).append(' ')
        append(record.clientAddress).append(':').append(record.clientPort)
        append(" -> ").append(record.serverAddress).append(':').append(record.serverPort).append(' ')
        append(if (record.isResponse) "answer" else "query").append(' ')
        append(record.name.ifEmpty { "?" })

        if (record.typeName.isNotEmpty()) append(' ').append(record.typeName)

        if (record.isResponse) {
            append(" -> ")

            append(
                when {
                    record.addresses.isNotEmpty() -> record.addresses.joinToString(", ")
                    record.rcode == 0 -> "(no answer)"
                    else -> "rcode ${record.rcode}"
                },
            )

            record.cname?.let { cname -> append(" cname ").append(cname) }
        }
    }

    private fun describe(transaction: PcapHttpTransaction): String = buildString {
        append(PcapFormat.time(transaction.timestampMs)).append(' ')
        append(transaction.clientAddress).append(':').append(transaction.clientPort)
        append(" -> ").append(transaction.serverAddress).append(':')
            .append(transaction.serverPort).append(' ')

        append(transaction.method ?: "?").append(' ').append(transaction.target ?: "?")

        transaction.host?.let { host -> append(" (").append(host).append(')') }

        transaction.statusCode?.let { status -> append(" -> ").append(status) }

        transaction.contentType?.let { type -> append(" [").append(type).append(']') }

        append(" ↑").append(PcapFormat.bytes(transaction.requestBytes))
        append(" ↓").append(PcapFormat.bytes(transaction.responseBytes))
    }

    private fun describe(stream: PcapTcpStream): String = buildString {
        append('#').append(stream.id).append(' ')
        append(stream.client.address).append(':').append(stream.client.port)
        append(" -> ").append(stream.server.address).append(':')
            .append(stream.server.port).append(' ')
        append(stream.packets).append(" packets ")
        append(PcapFormat.bytes(stream.bytes))
        append(" [").append(PcapFormat.time(stream.firstTimestampMs)).append("]")

        val flags = buildList {
            if (stream.syn) add("SYN")
            if (stream.fin) add("FIN")
            if (stream.rst) add("RST")
            if (stream.http) add("HTTP")
        }

        if (flags.isNotEmpty()) append(' ').append(flags.joinToString(","))
        if (stream.gaps > 0) append(" gaps=").append(stream.gaps)
    }

    private fun PcapSummary.toJson(): JsonObject = JsonObject().apply {
        addNullable("source", sourceName)
        addProperty("format", format)
        addProperty("byte_order", byteOrder)
        addProperty("nanosecond", nanosecond)
        addProperty("link_type", linkType)
        addProperty("link_type_name", linkTypeName)
        addProperty("packets", packets)
        addProperty("ip_packets", ipPackets)
        addProperty("ipv4_packets", ipv4Packets)
        addProperty("ipv6_packets", ipv6Packets)
        addProperty("tcp_packets", tcpPackets)
        addProperty("udp_packets", udpPackets)
        addProperty("other_packets", otherPackets)
        addProperty("fragments", fragments)
        addProperty("truncated_packets", truncatedPackets)
        addProperty("dns_packets", dnsPackets)
        addProperty("dns_records", dnsRecords)
        addProperty("tcp_streams", tcpStreams)
        addProperty("http_transactions", httpTransactions)
        addProperty("addresses", addresses)
        add("first_ms", if (firstTimestampMs == null) JsonNull.INSTANCE else JsonPrimitive(firstTimestampMs))
        add("last_ms", if (lastTimestampMs == null) JsonNull.INSTANCE else JsonPrimitive(lastTimestampMs))
        addProperty("bytes_read", bytesRead)
        add("file_size", if (fileSize == null) JsonNull.INSTANCE else JsonPrimitive(fileSize))
        addProperty("stopped_early", stoppedEarly)
        add("notes", JsonArray().apply { notes.forEach { note -> add(note) } })
    }

    private fun PcapDnsRecord.toJson(): JsonObject = JsonObject().apply {
        addProperty("ts", timestampMs)
        addProperty("time", PcapFormat.time(timestampMs))
        addProperty("client", "$clientAddress:$clientPort")
        addProperty("server", "$serverAddress:$serverPort")
        addProperty("id", transactionId)
        addProperty("response", isResponse)
        addProperty("name", name)
        addProperty("type", typeName)
        addProperty("rcode", rcode)
        add("ips", JsonArray().apply { addresses.forEach { address -> add(address) } })
        addNullable("cname", cname)
        addProperty("ttl", ttl)
    }

    private fun PcapHttpTransaction.toJson(): JsonObject = JsonObject().apply {
        addProperty("stream", streamId)
        addProperty("ts", timestampMs)
        addProperty("time", PcapFormat.time(timestampMs))
        addProperty("client", "$clientAddress:$clientPort")
        addProperty("server", "$serverAddress:$serverPort")
        addNullable("method", method)
        addNullable("target", target)
        addNullable("host", host)
        add("status", if (statusCode == null) JsonNull.INSTANCE else JsonPrimitive(statusCode))
        addNullable("content_type", contentType)
        addProperty("request_bytes", requestBytes)
        addProperty("response_bytes", responseBytes)
        add("request_headers", headersToJson(requestHeaders))
        add("response_headers", headersToJson(responseHeaders))
    }

    private fun PcapTcpStream.toJson(): JsonObject = JsonObject().apply {
        addProperty("id", id)
        addProperty("client", "${client.address}:${client.port}")
        addProperty("server", "${server.address}:${server.port}")
        addProperty("packets", packets)
        addProperty("bytes", bytes)
        addProperty("first_ts", firstTimestampMs)
        addProperty("last_ts", lastTimestampMs)
        addProperty("time", PcapFormat.time(firstTimestampMs))
        addProperty("syn", syn)
        addProperty("fin", fin)
        addProperty("rst", rst)
        addProperty("http", http)
        addProperty("gaps", gaps)
    }

    private fun headersToJson(headers: Map<String, String>): JsonObject = JsonObject().apply {
        headers.forEach { (name, value) -> addProperty(name, value) }
    }

    /**
     * Gson's `addProperty(key, null)` behaviour depends on its nullability annotations, which is
     * not something to bet a build on: an explicit [JsonNull] is always written.
     */
    private fun JsonObject.addNullable(key: String, value: String?) {
        add(key, if (value == null) JsonNull.INSTANCE else JsonPrimitive(value))
    }

    private companion object {
        const val ACTION_IMPORT = "import"
        const val ACTION_SUMMARY = "summary"
        const val ACTION_DNS = "dns"
        const val ACTION_HTTP = "http"
        const val ACTION_STREAMS = "streams"
        const val ACTION_RESET = "reset"

        const val DEFAULT_LIMIT = 100
        const val MAX_LIMIT = 1000
    }
}
