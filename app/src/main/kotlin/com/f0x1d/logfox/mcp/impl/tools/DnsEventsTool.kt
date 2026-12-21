package com.f0x1d.logfox.mcp.impl.tools

import com.f0x1d.logfox.mcp.api.McpTool
import com.f0x1d.logfox.mcp.api.ToolResult
import com.f0x1d.logfox.mcp.impl.intOrNull
import com.f0x1d.logfox.mcp.impl.stringOrNull
import com.f0x1d.logfox.net.dns.DnsCategory
import com.f0x1d.logfox.net.dns.DnsCodec
import com.f0x1d.logfox.net.dns.DnsEvent
import com.f0x1d.logfox.net.dns.DnsEventStore
import com.google.gson.JsonArray
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * `dns_events`: what the device is looking up right now.
 *
 * Reads the buffer filled by the DNS-only tunnel (see `DnsVpnService`). The store keeps the raw
 * facts - name, type, answer, which app asked - and this tool only filters and formats them, so an
 * agent sees exactly what the capture saw. When the capture is not running the buffer is simply
 * empty; nothing here starts it.
 */
class DnsEventsTool(
    private val eventStore: DnsEventStore,
) : McpTool {

    override val name: String = "dns_events"

    override val description: String =
        "Return the DNS queries captured by the DNS-only VPN tunnel: name, record type, response " +
            "code, resolved addresses, CNAME, how long the answer took, and which app asked " +
            "(uid + package, resolved by the kernel - absent when it could not be resolved). " +
            "Optional filters: limit (default $DEFAULT_LIMIT, max $MAX_LIMIT), category " +
            "(ad, tracker, video, normal - a local suffix database), package (substring of the " +
            "package name), contains (substring of the queried name), since_ms (only queries " +
            "newer than this epoch millisecond). The capture has to be running: an empty result " +
            "with 'buffered': 0 means nothing was captured, not that nothing happened."

    override val inputSchema: JsonObject = JsonObject().apply {
        addProperty("type", "object")

        add(
            "properties",
            JsonObject().apply {
                add(
                    "limit",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty(
                            "description",
                            "Maximum number of events to return (default $DEFAULT_LIMIT, max $MAX_LIMIT)",
                        )
                    },
                )
                add(
                    "category",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty(
                            "description",
                            "Only events of this category: ad, tracker, video or normal",
                        )
                    },
                )
                add(
                    "package",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty(
                            "description",
                            "Only events whose package name contains this substring",
                        )
                    },
                )
                add(
                    "contains",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty(
                            "description",
                            "Only events whose queried name contains this substring",
                        )
                    },
                )
                add(
                    "since_ms",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty(
                            "description",
                            "Only events captured at or after this epoch-millisecond timestamp",
                        )
                    },
                )
            },
        )
    }

    override val outputSchema: JsonObject = objectSchema(
        "total" to prop("integer"),
        "buffered" to prop("integer"),
        "events" to arraySchema(),
    )

    override suspend fun call(params: JsonObject): ToolResult = try {
        val limit = (params.intOrNull("limit") ?: DEFAULT_LIMIT).coerceIn(1, MAX_LIMIT)

        val categoryText = params.stringOrNull("category")
            ?.trim()
            ?.lowercase(Locale.ROOT)
            ?.takeIf { it.isNotEmpty() }

        val category = when (categoryText) {
            null -> null
            "ad" -> DnsCategory.AD
            "tracker" -> DnsCategory.TRACKER
            "video" -> DnsCategory.VIDEO
            "normal" -> DnsCategory.NORMAL
            else -> return ToolResult.Error(
                "Unknown category '$categoryText'. Use ad, tracker, video or normal.",
                badRequest = true,
            )
        }

        val packageFilter = params.stringOrNull("package")
            ?.trim()
            ?.lowercase(Locale.ROOT)
            ?.takeIf { it.isNotEmpty() }

        val contains = params.stringOrNull("contains")
            ?.trim()
            ?.lowercase(Locale.ROOT)
            ?.takeIf { it.isNotEmpty() }

        val sinceMs = params.get("since_ms")
            ?.let { element -> runCatching { element.asLong }.getOrNull() }
            ?.takeIf { it > 0 }

        val buffered = withContext(Dispatchers.Default) { eventStore.eventsSnapshot() }

        val matched = buffered.filter { event ->
            (category == null || event.category == category) &&
                (
                    packageFilter == null ||
                        event.packageName?.lowercase(Locale.ROOT)?.contains(packageFilter) == true
                    ) &&
                (contains == null || event.qname.lowercase(Locale.ROOT).contains(contains)) &&
                (sinceMs == null || event.timestamp >= sinceMs)
        }

        // The buffer is in arrival order, so the newest events are its tail
        val selected = matched.takeLast(limit)

        val events = JsonArray().apply {
            selected.forEach { event -> add(event.toJson()) }
        }

        val json = JsonObject().apply {
            addProperty("total", matched.size)
            addProperty("buffered", buffered.size)
            add("events", events)
        }

        ToolResult.text(describe(matched.size, buffered.size, selected), json)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Timber.e(e, "MCP dns_events failed")

        ToolResult.Error("Failed to read the DNS capture: ${e.message}")
    }

    private fun describe(matched: Int, buffered: Int, selected: List<DnsEvent>): String {
        val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault())

        return buildString {
            append("DNS events: ").append(matched).append(" matched, ")
            append(selected.size).append(" shown, ")
            append(buffered).append(" in the buffer\n")

            if (selected.isEmpty()) {
                append("Nothing to show: the tunnel captures DNS only and stores nothing when it " +
                    "is not running.")
            }

            selected.forEach { event ->
                append(timeFormat.format(Date(event.timestamp))).append(' ')
                append(event.qname).append(' ')
                append(DnsCodec.typeName(event.qtype))

                val answer = event.ips.joinToString(", ").ifEmpty {
                    if (event.rcode == DnsCodec.RCODE_NOERROR) "-" else "rcode ${event.rcode}"
                }
                append(" -> ").append(answer)

                event.cname?.let { append(" cname ").append(it) }

                append(' ').append(event.elapsedMs).append("ms")
                append(' ').append(event.category.name.lowercase(Locale.ROOT))

                event.vendor?.let { append('/').append(it) }

                append(' ').append(event.packageName ?: "uid ${event.uid}")
                append('\n')
            }
        }.trimEnd()
    }

    private fun DnsEvent.toJson(): JsonObject = JsonObject().apply {
        addProperty("ts", timestamp)
        addProperty("qname", qname)
        addProperty("qtype", qtype)
        addProperty("rcode", rcode)
        add("ips", JsonArray().apply { ips.forEach { add(it) } })
        addNullable("cname", cname)
        addProperty("ms", elapsedMs)
        addProperty("uid", uid)
        addNullable("package", packageName)
        addNullable("vendor", vendor)
        addProperty("category", category.name.lowercase(Locale.ROOT))
    }

    /**
     * Gson's `addProperty(key, null)` behaviour depends on its nullability annotations, which is
     * not something to bet a build on: an explicit [JsonNull] is always written.
     */
    private fun JsonObject.addNullable(key: String, value: String?) {
        add(key, if (value == null) JsonNull.INSTANCE else JsonPrimitive(value))
    }

    private companion object {
        const val DEFAULT_LIMIT = 100
        const val MAX_LIMIT = 1000
    }
}
