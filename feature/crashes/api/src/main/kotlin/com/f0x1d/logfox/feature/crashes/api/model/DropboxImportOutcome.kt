package com.f0x1d.logfox.feature.crashes.api.model

/**
 * What happened to one crash that was handed to the crash pipeline by an outside source
 * (today: the system dropbox, see `dumpsys dropbox`).
 *
 * The values are deliberately outcome-shaped and not error-shaped: the caller counts them and
 * shows "N stored / N duplicates / N skipped" to the user, so each entry has to end up in
 * exactly one bucket.
 */
enum class DropboxImportOutcome {
    /** A new row was written; the notification path ran as for a live crash. */
    STORED,

    /** The same crash (same timestamp + package) was already in the database. */
    DUPLICATE,

    /** Deliberately not stored: no package, blacklisted app, collection disabled for the type. */
    SKIPPED,

    /** The row could not be written, or could not be confirmed afterwards. */
    FAILED,
}
