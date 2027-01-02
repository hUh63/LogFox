package com.f0x1d.logfox.mcp.impl.tools

import com.f0x1d.logfox.mcp.api.McpTool
import com.f0x1d.logfox.mcp.api.ToolResult
import com.f0x1d.logfox.mcp.impl.booleanOrNull
import com.f0x1d.logfox.mcp.impl.intOrNull
import com.f0x1d.logfox.mcp.impl.stringOrNull
import com.f0x1d.logfox.net.dns.DnsCategory
import com.f0x1d.logfox.net.dns.DnsEventStore
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.CancellationException
import timber.log.Timber
import java.util.Locale

/**
 * `dns_stats`: the captured DNS queries aggregated per name.
 *
 * `dns_events` lists rows; this answers "what is this device talking to" in one call - one entry
 * per queried name with how often it was asked, when it was last seen, what the local suffix
 * database makes of it and whether the name is on the user's watch list. The aggregation is
 * maintained incrementally by [DnsEventStore], so this is a sort, not a walk over the ring.
 *
 * The counters describe what is still in the ring (the last 5000 events): a name that was evicted
 * is gone from the answer, exactly like it is gone from the capture screen. An empty result with
 * `buffered: 0` means the capture is not running, not that the device is quiet.
 */
class DnsStatsTool(
    private val eventStore: DnsEventStore,
) : McpTool {

    override val name: String = "dns_stats"

    override val description: String =
        "Aggregate the captured DNS queries per domain name: query count, last seen timestamp, " +
            "vendor category (ad, tracker, video, normal - a local suffix database), the vendor " +
            "when known, and whether the name is on the user's watch list. Optional filters: " +
            "limit (default $DEFAULT_LIMIT, max $MAX_LIMIT), contains (substring of the name), " +
            "category (ad, tracker, video, normal), watched_only (only names matching the watch " +
            "list). Busiest first, ties resolved by most recently seen. The capture has to be " +
            "running: an empty answer with 'buffered': 0 means nothing was captured."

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
                            "Maximum number of names to return (default $DEFAULT_LIMIT, max $MAX_LIMIT)",
                        )
                    },
                )
                add(
                    "contains",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty("description", "Only names that contain this substring")
                    },
                )
                add(
                    "category",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty("description", "Only names of this category: ad, tracker, video or normal")
                    },
                )
                add(
                    "watched_only",
                    JsonObject().apply {
                        addProperty("type", "boolean")
                        addProperty("description", "Only names that match the user's watched-domain list")
                    },
                )
            },
        )
    }

    override suspend fun call(params: JsonObject): ToolResult = try {
        val limit = (params.intOrNull("limit") ?: DEFAULT_LIMIT).coerceIn(1, MAX_LIMIT)
        val contains = params.stringOrNull("contains")?.trim()?.takeIf { it.isNotEmpty() }
        val watchedOnly = params.booleanOrNull("watched_only", false)

        val categoryText = params.stringOrNull("category")?.trim()?.takeIf { it.isNotEmpty() }

        var category: DnsCategory? = null

        if (categoryText != null) {
            category = DnsCategory.values().firstOrNull { value ->
                value.name.equals(categoryText, ignoreCase = true)
            } ?: return ToolResult.Error(
                "Unknown category '$categoryText'. Use ad, tracker, video or normal.",
                badRequest = true,
            )
        }

        // The whole aggregate is read (at most MAX_DOMAIN_STATS names) so the category and watch
        // filters are applied here, not inside the store
        val all = eventStore.domainStats(limit = DnsEventStore.MAX_DOMAIN_STATS, contains = contains)

        val matched = all.filter { stat ->
            (category == null || stat.category == category) && (!watchedOnly || stat.watched)
        }

        val returned = matched.take(limit)

        val names = JsonArray().apply {
            returned.forEach { stat -> add(stat.toJson()) }
        }

        val stats = eventStore.stats()

        val json = JsonObject().apply {
            addProperty("total", matched.size)
            addProperty("returned", returned.size)
            addProperty("domains", stats.domains)
            addProperty("buffered", stats.total)
            addProperty("watched_hits", stats.watched)
            add("names", names)
        }

        ToolResult.text(summarize(matched.size, returned, stats.total), json)
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (e: IllegalArgumentException) {
        // Parameter validation errors are client faults (HTTP 400 on REST, not 500).
        ToolResult.Error(e.message ?: "Invalid arguments", badRequest = true)
    } catch (e: Exception) {
        Timber.e(e, "MCP dns_stats failed")

        ToolResult.Error("Failed to aggregate the captured DNS queries: ${e.message}")
    }

    private fun summarize(total: Int, returned: List<DnsEventStore.DomainStat>, buffered: Int): String =
        buildString {
            append(returned.size).append(" of ").append(total).append(" queried names")

            if (buffered == 0) {
                append(" (nothing captured - the DNS capture may not be running)")

                return@buildString
            }

            append(" out of ").append(buffered).append(" buffered queries, busiest first:")

            returned.forEach { stat ->
                append("\n").append(stat.count).append("× ").append(stat.domain)

                if (stat.category != DnsCategory.NORMAL) {
                    append(" [").append(stat.category.name.lowercase(Locale.ROOT))

                    stat.vendor?.let { vendor -> append(" / ").append(vendor) }

                    append("]")
                }

                if (stat.watched) append(" *watched")
            }
        }

    private fun DnsEventStore.DomainStat.toJson(): JsonObject = JsonObject().apply {
        addProperty("domain", domain)
        addProperty("count", count)
        addProperty("last_seen", lastSeen)
        addProperty("category", category.name.lowercase(Locale.ROOT))
        addProperty("vendor", vendor)
        addProperty("watched", watched)
    }

    private companion object {
        const val DEFAULT_LIMIT = 50
        const val MAX_LIMIT = 500
    }
}
