package com.f0x1d.logfox.feature.logging.api.domain

/**
 * The log lines the virtual-display window should show.
 *
 * The window on the virtual display cannot be scrolled or filtered by hand, so it mirrors what
 * the user is looking at on the main screen: change the level chips or the query, start the
 * display, and the remote window shows exactly that subset instead of "everything".
 */
data class VirtualDisplayFilter(
    /** Level names (LogLevel.name) to keep; empty means every level. */
    val levels: Set<String> = emptySet(),
    val query: String? = null,
    val caseSensitive: Boolean = true,
) {
    companion object {
        val NONE = VirtualDisplayFilter()

        // Intent extras shared with the window that runs on the virtual display
        const val EXTRA_LEVELS = "com.f0x1d.logfox.vd.levels"
        const val EXTRA_QUERY = "com.f0x1d.logfox.vd.query"
        const val EXTRA_CASE_SENSITIVE = "com.f0x1d.logfox.vd.case_sensitive"
    }
}
