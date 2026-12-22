package com.f0x1d.logfox.feature.crashes.api.model

/**
 * A filtered, paged read of the stored crashes: what the MCP `crashes` list action asks for.
 *
 * Every filter is a bound the database applies itself, so neither the filter nor the page size
 * decides how much memory a listing costs.
 */
data class AppCrashesQuery(
    /** Substring of the package name, matched case-insensitively. */
    val packageQuery: String? = null,
    val crashType: CrashType? = null,
    /** Only crashes at or after this epoch-millisecond time. */
    val sinceMs: Long? = null,
    /** Only crashes at or before this epoch-millisecond time. */
    val untilMs: Long? = null,
    /** Oldest first instead of the default newest first. */
    val oldestFirst: Boolean = false,
    val limit: Int = 50,
    val offset: Int = 0,
)
