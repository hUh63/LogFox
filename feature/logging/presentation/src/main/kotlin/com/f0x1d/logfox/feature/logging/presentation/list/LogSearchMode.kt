package com.f0x1d.logfox.feature.logging.presentation.list

/** How the quick search query matches (Logcat Reader Pro's three search modes). */
internal enum class LogSearchMode {
    /** Plain substring match (the default). */
    NORMAL,

    /** Show only lines that do NOT match the query. */
    INVERT,

    /** Treat the query as a regular expression. */
    REGEX,
}
