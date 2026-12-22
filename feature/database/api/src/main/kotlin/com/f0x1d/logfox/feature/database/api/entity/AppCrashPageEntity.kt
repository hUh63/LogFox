package com.f0x1d.logfox.feature.database.api.entity

/**
 * One page of crash metadata rows read with `LIMIT`/`OFFSET` in SQLite, plus whether the table
 * still had rows past it.
 *
 * [hasMore] is resolved by reading one row more than asked for, so callers never have to count
 * the table (or read it) to know whether a next page exists.
 */
data class AppCrashPageEntity(
    val crashes: List<AppCrashEntity>,
    val hasMore: Boolean,
)
