package com.f0x1d.logfox.feature.logging.presentation.list

import com.f0x1d.logfox.feature.logging.api.model.LogLevel

import com.f0x1d.logfox.feature.filters.api.model.UserFilter
import com.f0x1d.logfox.feature.logging.api.model.LogLine
import com.f0x1d.logfox.feature.logging.api.model.ShowLogValues

internal data class LogsState(
    val logs: List<LogLine>,
    /**
     * "Do not follow the tail while new rows arrive" - *not* "stop receiving rows".
     *
     * The rows keep updating in the background; the list simply stops scrolling to the end,
     * so reading history is not disturbed by an auto-scroll. Freezing the buffer itself made
     * a list the user had scrolled through look permanently broken.
     */
    val paused: Boolean,
    val query: String?,
    /** Normal / inverted / regex search mode (see [LogSearchMode]). */
    val searchMode: LogSearchMode = LogSearchMode.NORMAL,
    /**
     * "Only this tag / PID / package" quick filters, set from a long press on a log line.
     *
     * They are mutually exclusive (applying one clears the other two) and live in memory only:
     * they are a "show me this one thing right now" gesture, not a saved filter.
     */
    val quickTag: String? = null,
    val quickPid: Int? = null,
    val quickPackage: String? = null,
    val levelFilters: Set<LogLevel>,
    /** "Only crashes / errors" noise filter (kept in memory only, like the pause state). */
    val crashOnly: Boolean = false,
    /** "Only credentials / secrets" filter (JWT / hash / labelled secret values). */
    val secretsOnly: Boolean = false,
    /** Keep the screen on while reading logs (Logcat Reader Pro behaviour). */
    val keepScreenOn: Boolean = false,
    val caseSensitive: Boolean,
    val filters: List<UserFilter>,
    val showLogValues: ShowLogValues,
    val selectedIds: Set<Long>,
    /**
     * Id bounds of the last "select all", as `firstId..lastId` at the moment it was tapped.
     *
     * Selecting 10k lines used to box every id into a `HashSet` on the main thread for a click
     * whose result is "all of these". The bounds express the same thing in O(1); the explicit
     * [selectedIds] set is only used again once the user changes the selection (see
     * `expandSelection`), which is a real decision and happens once.
     */
    val selectAllRange: LongRange? = null,
    val expandedOverrides: Map<Long, Boolean>,
    val logsExpanded: Boolean,
    val textSize: Int,
    val logsChanged: Boolean,
    val resumeLoggingWithBottomTouch: Boolean,
    /**
     * Monotonic counter bumped by every command that can change the *visible* list.
     *
     * [logsChanged] alone was not reliable: commands like [LogsCommand.Pause] set it back to
     * `false`, so a level-button tap could be followed by a list submit that never happened.
     * A counter can only grow, so the fragment can always tell whether the list it shows is
     * up to date.
     */
    val listRevision: Long = 0L,
    /**
     * Lines snapshotted when the export picker was opened.
     *
     * The export used to be computed after the system picker returned: meanwhile the buffer
     * kept evicting old lines and the selection was pruned on every update, so the file could
     * silently contain fewer lines than were selected - or be empty.
     */
    val pendingExportLines: List<LogLine>? = null,
    /** Same snapshot trick for "save current logs" (which exports the visible list). */
    val pendingSaveCurrentLines: List<LogLine>? = null,

    /**
     * Lines appended to the buffer in this collecting session, as last reported by the service.
     *
     * The "N new lines" chip is the difference between this and the value sampled while the list
     * was following the tail. Counting the rows of the rendered list instead capped the chip at
     * the buffer size (a full 40k buffer showed "40000 new lines" forever) and cost a scan.
     * Defaults to 0 so a state built without it (tests, initial state) is still valid.
     */
    val appendedTotal: Long = 0L,
) {

    /** Whether anything is selected, in either representation. */
    fun hasSelection(): Boolean = selectAllRange != null || selectedIds.isNotEmpty()

    fun isSelected(id: Long): Boolean =
        (selectAllRange != null && id in selectAllRange) || id in selectedIds
}
