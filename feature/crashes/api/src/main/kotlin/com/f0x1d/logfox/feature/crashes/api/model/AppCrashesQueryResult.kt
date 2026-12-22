package com.f0x1d.logfox.feature.crashes.api.model

/**
 * Result of [AppCrashesQuery]: the page that was read plus the two counts a caller reports
 * ("3 of 12 matching, 40 stored").
 *
 * Both counts are `COUNT(*)` in SQLite, so building the summary never materialises the rows.
 */
data class AppCrashesQueryResult(
    val crashes: List<AppCrash>,
    /** Crashes the filters matched, across all pages. */
    val matched: Int,
    /** Non-deleted crashes stored in total. */
    val stored: Int,
)
