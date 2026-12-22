package com.f0x1d.logfox.feature.crashes.api.model

/**
 * Per-bucket counters of one dropbox import run.
 *
 * [found] is the number of entries the reader returned, so the relation
 * `found == stored + duplicates + skipped + failed` always holds and the UI never has to
 * guess where the rest went.
 */
data class DropboxSyncSummary(
    val found: Int = 0,
    val stored: Int = 0,
    val duplicates: Int = 0,
    val skipped: Int = 0,
    val failed: Int = 0,
    /** Per-tag read errors (`data_app_anr: timed out`); the other tags were still imported. */
    val failures: List<String> = emptyList(),
    /** At least one tag printed more than the reader's cap. */
    val truncated: Boolean = false,
)

/** Why the whole run failed - the UI shows a different hint per value. */
enum class DropboxSyncFailureReason {
    /**
     * The selected terminal is the unprivileged one: `dumpsys dropbox` answered with a
     * permission error. The user has to pick Root / Shizuku / ADB.
     */
    NO_PERMISSION,

    /** The terminal never answered (a dead ADB link). */
    TIMEOUT,

    UNKNOWN,
}

/** Result of one "pull the system dropbox into the crash list" run. */
sealed interface DropboxSyncResult {
    data class Success(val summary: DropboxSyncSummary) : DropboxSyncResult

    data class Failure(
        val message: String,
        val reason: DropboxSyncFailureReason = DropboxSyncFailureReason.UNKNOWN,
    ) : DropboxSyncResult
}
