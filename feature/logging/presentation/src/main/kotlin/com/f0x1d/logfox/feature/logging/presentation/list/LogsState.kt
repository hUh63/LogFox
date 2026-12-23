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
    val resumeLoggingWithBottomTouch: Boolean,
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

    /** Generation of the buffer session [logs] came from; bumped on every clear. */
    val sessionGeneration: Long = 0L,
) {

    /** Whether anything is selected, in either representation. */
    fun hasSelection(): Boolean = selectAllRange != null || selectedIds.isNotEmpty()

    fun isSelected(id: Long): Boolean =
        (selectAllRange != null && id in selectAllRange) || id in selectedIds

    /**
     * The buffer, [logs], is compared by *identity*; every other field by value.
     *
     * The state is published through a `MutableStateFlow` and the store writes it on every
     * command (`_state.value = reduced.state`), so every write runs `equals` on the old and the
     * new state - on the thread that sent the command, i.e. the main one. With the buffer as an
     * ordinary field that comparison walked all 10 000 lines (each of them a ten-field data class
     * comparison) several times a second, only to conclude that the snapshots differ.
     *
     * The buffer hands out the very same list instance while nothing is appended and a new one
     * as soon as something is, so identity answers the same question in O(1). Two states built
     * from two equal-content instances therefore compare unequal, which makes the flow emit one
     * more value than strictly needed - the safe direction, since a wrong "equal" would drop an
     * update.
     *
     * Note for anyone adding a field: it has to be added to both `equals` and `hashCode` below,
     * or two states that differ in it would be treated as the same one.
     */
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is LogsState) return false

        return logs === other.logs &&
            paused == other.paused &&
            query == other.query &&
            searchMode == other.searchMode &&
            quickTag == other.quickTag &&
            quickPid == other.quickPid &&
            quickPackage == other.quickPackage &&
            levelFilters == other.levelFilters &&
            crashOnly == other.crashOnly &&
            secretsOnly == other.secretsOnly &&
            keepScreenOn == other.keepScreenOn &&
            caseSensitive == other.caseSensitive &&
            filters == other.filters &&
            showLogValues == other.showLogValues &&
            selectedIds == other.selectedIds &&
            selectAllRange == other.selectAllRange &&
            expandedOverrides == other.expandedOverrides &&
            logsExpanded == other.logsExpanded &&
            textSize == other.textSize &&
            resumeLoggingWithBottomTouch == other.resumeLoggingWithBottomTouch &&
            // Identity, like `logs`: these are frozen snapshots assigned when the picker opens;
            // comparing/hashing them by content walked up to 10k lines per state write
            pendingExportLines === other.pendingExportLines &&
            pendingSaveCurrentLines === other.pendingSaveCurrentLines &&
            appendedTotal == other.appendedTotal &&
            sessionGeneration == other.sessionGeneration
    }

    override fun hashCode(): Int {
        var result = System.identityHashCode(logs)

        result = 31 * result + paused.hashCode()
        result = 31 * result + (query?.hashCode() ?: 0)
        result = 31 * result + searchMode.hashCode()
        result = 31 * result + (quickTag?.hashCode() ?: 0)
        result = 31 * result + (quickPid?.hashCode() ?: 0)
        result = 31 * result + (quickPackage?.hashCode() ?: 0)
        result = 31 * result + levelFilters.hashCode()
        result = 31 * result + crashOnly.hashCode()
        result = 31 * result + secretsOnly.hashCode()
        result = 31 * result + keepScreenOn.hashCode()
        result = 31 * result + caseSensitive.hashCode()
        result = 31 * result + filters.hashCode()
        result = 31 * result + showLogValues.hashCode()
        result = 31 * result + selectedIds.hashCode()
        result = 31 * result + (selectAllRange?.hashCode() ?: 0)
        result = 31 * result + expandedOverrides.hashCode()
        result = 31 * result + logsExpanded.hashCode()
        result = 31 * result + textSize
        result = 31 * result + resumeLoggingWithBottomTouch.hashCode()
        result = 31 * result + System.identityHashCode(pendingExportLines)
        result = 31 * result + System.identityHashCode(pendingSaveCurrentLines)
        result = 31 * result + appendedTotal.hashCode()
        result = 31 * result + sessionGeneration.hashCode()

        return result
    }
}
