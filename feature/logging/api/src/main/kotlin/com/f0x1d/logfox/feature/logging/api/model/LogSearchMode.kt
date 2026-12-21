package com.f0x1d.logfox.feature.logging.api.model

/**
 * How the quick search query matches (Logcat Reader Pro's three search modes).
 *
 * Lives in the api module because the mode is shared state: it is persisted in
 * `SearchDataSource` and read by both the log list and the search bottom sheet, so the mode the
 * user picks in one screen is the mode the other one shows.
 */
enum class LogSearchMode {
    /** Plain substring match (the default). */
    NORMAL,

    /** Show only lines that do NOT match the query. */
    INVERT,

    /** Treat the query as a regular expression. */
    REGEX,
}
