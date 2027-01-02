package com.f0x1d.logfox.mcp.impl.tools

import com.f0x1d.logfox.mcp.api.McpTool
import com.f0x1d.logfox.mcp.api.ToolResult
import com.f0x1d.logfox.mcp.impl.booleanOrNull
import com.f0x1d.logfox.mcp.impl.intOrNull
import com.f0x1d.logfox.mcp.impl.strictLongOrNull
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
            "package name), contains/domain (substring of the queried name), type (A, AAAA, " +
            "CNAME, MX, HTTPS, ... or the numeric record type), rcode (NOERROR, NXDOMAIN, " +
            "SERVFAIL, REFUSED, ... or the number), min_duration_ms (only slower answers), " +
            "since_ms (only queries newer than this epoch millisecond), order (newest - the " +
            "default - or oldest). summary=true aggregates the matches per domain (query count, " +
            "failures, slowest answer, record types, apps) instead of listing every event - the " +
            "cheap way to answer 'what is this device talking to'. The capture has to be running: " +
            "an empty result with 'buffered': 0 means nothing was captured, not that nothing " +
            "happened."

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
                    "domain",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty(
                            "description",
                            "Same filter as contains, named for what it selects: a substring of the queried domain",
                        )
                    },
                )
                add(
                    "type",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty(
                            "description",
                            "Only this record type: A, AAAA, CNAME, MX, TXT, NS, PTR, SOA, SRV, " +
                                "NAPTR, HTTPS - or the numeric type code",
                        )
                    },
                )
                add(
                    "rcode",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty(
                            "description",
                            "Only this response code: NOERROR, FORMERR, SERVFAIL, NXDOMAIN, " +
                                "NOTIMP, REFUSED - or the number. Use 3 (NXDOMAIN) to see failed lookups",
                        )
                    },
                )
                add(
                    "min_duration_ms",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty(
                            "description",
                            "Only answers that took at least this many milliseconds",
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
                add(
                    "order",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty(
                            "description",
                            "newest (default: the last N matches) or oldest (the first N matches)",
                        )
                        add(
                            "enum",
                            JsonArray().apply {
                                add(ORDER_NEWEST)
                                add(ORDER_OLDEST)
                            },
                        )
                    },
                )
                add(
                    "summary",
                    JsonObject().apply {
                        addProperty("type", "boolean")
                        addProperty(
                            "description",
                            "Aggregate the matches per domain instead of listing every event " +
                                "(default false)",
                        )
                        addProperty("default", false)
                    },
                )
            },
        )
    }

    override val outputSchema: JsonObject = objectSchema(
        "total" to prop("integer"),
        "buffered" to prop("integer"),
        "events" to arraySchema(),
        "domains" to arraySchema("object"),
        "summary" to prop("boolean"),
        // summary:true answers these two instead of `events` (they were missing from the schema)
        "domains_total" to prop("integer"),
        "returned" to prop("integer"),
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

        // `domain` and `contains` select the same thing; both keys are accepted because a model
        // asking for "the queries for this host" reaches for either name
        val contains = (params.stringOrNull("domain") ?: params.stringOrNull("contains"))
            ?.trim()
            ?.lowercase(Locale.ROOT)
            ?.takeIf { it.isNotEmpty() }

        val typeText = params.stringOrNull("type")?.trim()?.takeIf { it.isNotEmpty() }
        val qtype = when (typeText) {
            null -> null
            else -> {
                val code = typeText.toIntOrNull() ?: QTYPE_BY_NAME[typeText.uppercase(Locale.ROOT)]

                code ?: return ToolResult.Error(
                    "Unknown record type '$typeText'. Use ${QTYPE_BY_NAME.keys.joinToString(", ")} " +
                        "or the numeric type code.",
                    badRequest = true,
                )
            }
        }

        val rcodeText = params.stringOrNull("rcode")?.trim()?.takeIf { it.isNotEmpty() }
        val rcode = when (rcodeText) {
            null -> null
            else -> {
                val code = rcodeText.toIntOrNull() ?: RCODE_BY_NAME[rcodeText.uppercase(Locale.ROOT)]

                code ?: return ToolResult.Error(
                    "Unknown response code '$rcodeText'. Use ${RCODE_BY_NAME.keys.joinToString(", ")} " +
                        "or the number.",
                    badRequest = true,
                )
            }
        }

        // A negative duration can never match anything: saying so is more useful than
        // returning an empty list that looks like "no traffic"
        val minDurationMs = params.intOrNull("min_duration_ms")

        if (minDurationMs != null && minDurationMs < 0) {
            return ToolResult.Error("min_duration_ms must be 0 or more.", badRequest = true)
        }

        val orderText = params.stringOrNull("order")?.trim()?.lowercase(Locale.ROOT)
        val oldestFirst = when (orderText) {
            null, "", ORDER_NEWEST -> false
            ORDER_OLDEST -> true
            else -> return ToolResult.Error(
                "Unknown order '$orderText'. Use $ORDER_NEWEST or $ORDER_OLDEST.",
                badRequest = true,
            )
        }

        val summary = params.booleanOrNull("summary", false)

        val sinceMs = params.strictLongOrNull("since_ms")?.takeIf { it > 0 }

        val buffered = withContext(Dispatchers.Default) { eventStore.eventsSnapshot() }

        val matched = buffered.filter { event ->
            (category == null || event.category == category) &&
                // contains(ignoreCase = true) compares in place: lowercasing every qname and
                // package name allocated two strings per event for a filter most calls do not use
                (
                    packageFilter == null ||
                        event.packageName?.contains(packageFilter, ignoreCase = true) == true
                    ) &&
                (contains == null || event.qname.contains(contains, ignoreCase = true)) &&
                (qtype == null || event.qtype == qtype) &&
                (rcode == null || event.rcode == rcode) &&
                (minDurationMs == null || event.elapsedMs >= minDurationMs) &&
                (sinceMs == null || event.timestamp >= sinceMs)
        }

        if (summary) {
            return summarizeDomains(matched, buffered.size, limit)
        }

        // The buffer is in arrival order: the newest events are its tail, the oldest its head
        // `order=newest` (the default) promised the newest events first but returned
        // `takeLast(limit)` in buffer order, i.e. the oldest of the newest N
        val selected = if (oldestFirst) matched.take(limit) else matched.takeLast(limit).asReversed()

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
    } catch (e: IllegalArgumentException) {
        ToolResult.Error(e.message ?: "Invalid arguments", badRequest = true)
    } catch (e: Exception) {
        Timber.e(e, "MCP dns_events failed")

        ToolResult.Error("Failed to read the DNS capture: ${e.message}")
    }

    /**
     * Per-domain aggregation of the matched events.
     *
     * "Which host does this device keep contacting, and does it fail" is the question the raw
     * event list is worst at: 200 queries for one domain are 200 near-identical rows in the
     * answer, and the model has to count them itself - in tokens it pays for twice.
     */
    private fun summarizeDomains(
        matched: List<DnsEvent>,
        buffered: Int,
        limit: Int,
    ): ToolResult {
        val counts = HashMap<String, DomainCount>()

        for (event in matched) {
            val entry = counts.getOrPut(event.qname) { DomainCount(event.qname) }

            entry.queries++
            entry.totalMs += event.elapsedMs

            if (event.elapsedMs > entry.maxMs) entry.maxMs = event.elapsedMs
            if (event.rcode != DnsCodec.RCODE_NOERROR) entry.failures++
            if (event.timestamp > entry.lastSeen) entry.lastSeen = event.timestamp

            // "blocked" means the local suffix database classified it - the only signal this
            // tool has about intent, so it is carried through
            if (event.category != DnsCategory.NORMAL) entry.categories += event.category.name.lowercase(Locale.ROOT)

            entry.types += DnsCodec.typeName(event.qtype)
            event.packageName?.let { if (entry.apps.size < MAX_APPS_PER_DOMAIN) entry.apps.add(it) }
        }

        val ordered = counts.values.sortedWith(
            compareByDescending<DomainCount> { it.queries }.thenBy { it.domain },
        )
        val shown = ordered.take(limit)

        val domains = JsonArray().apply {
            shown.forEach { entry -> add(entry.toJson()) }
        }

        val json = JsonObject().apply {
            addProperty("summary", true)
            addProperty("total", matched.size)
            addProperty("domains_total", counts.size)
            addProperty("returned", shown.size)
            addProperty("buffered", buffered)
            add("domains", domains)
        }

        return ToolResult.text(describeSummary(matched.size, counts.size, shown), json)
    }

    private fun describe(matched: Int, buffered: Int, selected: List<DnsEvent>): String {
        val timeFormat = TIME_FORMAT.get()!!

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

    private fun describeSummary(matched: Int, domainsTotal: Int, shown: List<DomainCount>): String = buildString {
        append("DNS summary: ").append(matched).append(" matched queries on ")
        append(domainsTotal).append(" domains, ").append(shown.size).append(" shown (most queries first)\n")

        if (shown.isEmpty()) {
            append("Nothing to show: the tunnel captures DNS only and stores nothing when it is " +
                "not running.")
        }

        shown.forEach { entry ->
            append(entry.queries).append(" queries ").append(entry.domain)
            append(" [").append(entry.types.joinToString(",")).append(']')

            if (entry.failures > 0) append(" failed=").append(entry.failures)

            append(" max=").append(entry.maxMs).append("ms")
            append(" avg=").append(entry.totalMs / entry.queries.coerceAtLeast(1)).append("ms")

            if (entry.categories.isNotEmpty()) append(" category=").append(entry.categories.joinToString(","))
            if (entry.apps.isNotEmpty()) append(" apps=").append(entry.apps.joinToString(","))

            append('\n')
        }
    }.trimEnd()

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

    /** Mutable per-domain accumulator: one object per distinct name, not one per event. */
    private class DomainCount(val domain: String) {
        var queries = 0
        var failures = 0
        var maxMs = 0L
        var totalMs = 0L
        var lastSeen = 0L
        val types = LinkedHashSet<String>(4)
        val categories = LinkedHashSet<String>(2)
        val apps = LinkedHashSet<String>(2)

        fun toJson(): JsonObject = JsonObject().apply {
            addProperty("domain", domain)
            addProperty("queries", queries)
            addProperty("failures", failures)
            addProperty("last_ts", lastSeen)
            addProperty("max_ms", maxMs)
            addProperty("avg_ms", totalMs / queries.coerceAtLeast(1))
            add("types", JsonArray().apply { types.forEach { add(it) } })
            add("categories", JsonArray().apply { categories.forEach { add(it) } })
            add("apps", JsonArray().apply { apps.forEach { add(it) } })
        }
    }

    private companion object {
        /** Thread-local: SimpleDateFormat is expensive to build and not thread-safe. */
        val TIME_FORMAT: ThreadLocal<SimpleDateFormat> = ThreadLocal.withInitial {
            SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault())
        }

        const val DEFAULT_LIMIT = 100
        const val MAX_LIMIT = 1000
        const val MAX_APPS_PER_DOMAIN = 3

        const val ORDER_NEWEST = "newest"
        const val ORDER_OLDEST = "oldest"

        /** Record type names the capture can produce (see [DnsCodec.typeName]). */
        val QTYPE_BY_NAME: Map<String, Int> = mapOf(
            "A" to DnsCodec.TYPE_A,
            "NS" to DnsCodec.TYPE_NS,
            "CNAME" to DnsCodec.TYPE_CNAME,
            "SOA" to DnsCodec.TYPE_SOA,
            "PTR" to DnsCodec.TYPE_PTR,
            "MX" to DnsCodec.TYPE_MX,
            "TXT" to DnsCodec.TYPE_TXT,
            "AAAA" to DnsCodec.TYPE_AAAA,
            "SRV" to DnsCodec.TYPE_SRV,
            "NAPTR" to DnsCodec.TYPE_NAPTR,
            "HTTPS" to DnsCodec.TYPE_HTTPS,
        )

        /** Response codes an agent asks about by name. */
        val RCODE_BY_NAME: Map<String, Int> = mapOf(
            "NOERROR" to 0,
            "FORMERR" to 1,
            "SERVFAIL" to 2,
            "NXDOMAIN" to 3,
            "NOTIMP" to 4,
            "REFUSED" to 5,
        )
    }
}
