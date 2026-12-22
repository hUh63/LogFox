package com.f0x1d.logfox.feature.database.api.entity

/**
 * Which crashes a list query should return, as far as SQLite is concerned.
 *
 * Every bound is optional: `null` means "do not filter on it", so the same entity describes the
 * narrow query of the crash list and the unfiltered one used for the stored total.
 */
data class AppCrashFilterEntity(
    /** Substring of the package name, matched case-insensitively in SQLite. */
    val packageQuery: String? = null,
    val crashType: CrashType? = null,
    /** Only crashes at or after this epoch-millisecond time. */
    val since: Long? = null,
    /** Only crashes at or before this epoch-millisecond time. */
    val until: Long? = null,
)
