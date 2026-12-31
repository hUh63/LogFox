package com.f0x1d.logfox.feature.logging.presentation.list

import com.f0x1d.logfox.feature.logging.api.model.LogLevel

import android.net.Uri
import com.f0x1d.logfox.feature.filters.api.model.UserFilter
import com.f0x1d.logfox.feature.logging.api.model.ExportLogsOptions
import com.f0x1d.logfox.feature.logging.api.model.ExportLogsResult
import com.f0x1d.logfox.feature.logging.api.model.LogLine
import com.f0x1d.logfox.feature.logging.api.model.ShowLogValues

internal sealed interface LogsCommand {
    data class LogsLoaded(
        val logs: List<LogLine>,
        val query: String?,
        val caseSensitive: Boolean,
        val filters: List<UserFilter>,
        val showLogValues: ShowLogValues,
        val searchMode: LogSearchMode = LogSearchMode.NORMAL,
        /** Buffer session counter, used for the exact "N new lines" chip. */
        val appendedTotal: Long = 0L,
        /** Generation of the buffer session [logs] came from; bumped on every clear. */
        val sessionGeneration: Long = 0L,
    ) : LogsCommand

    data class PreferencesUpdated(
        val resumeLoggingWithBottomTouch: Boolean,
        val textSize: Int,
        val logsExpanded: Boolean,
        /**
         * "Keep screen on" and "only credentials & hashes" are settings switches now
         * (Settings -> UI), so they arrive through the same preference flow as the rest.
         */
        val keepScreenOn: Boolean = false,
        val secretsOnly: Boolean = false,
    ) : LogsCommand

    data class ItemClicked(val logLineId: Long) : LogsCommand

    data class SelectLine(val logLineId: Long, val selected: Boolean) : LogsCommand

    /**
     * Selects every visible line as the id range [firstId]..[lastId].
     *
     * The range is taken from the rendered rows (they are in id order), so the command costs
     * nothing to build - the old version boxed every visible id into a set first.
     */
    data class SelectAll(val firstId: Long, val lastId: Long) : LogsCommand

    data object ClearSelection : LogsCommand

    data object SelectedToRecording : LogsCommand

    data class ExportSelectedTo(
        val uri: Uri,
        /** What the export options dialog picked (format, device info). */
        val options: ExportLogsOptions = ExportLogsOptions(),
    ) : LogsCommand

    data object ExportSelectedClicked : LogsCommand

    data class ExportPickerReady(val filename: String) : LogsCommand

    data object SaveCurrentLogsClicked : LogsCommand

    data class SaveCurrentPickerReady(val filename: String) : LogsCommand

    data class SaveCurrentLogsTo(
        val uri: Uri,
        val options: ExportLogsOptions = ExportLogsOptions(),
    ) : LogsCommand

    data object SwitchState : LogsCommand

    data object Pause : LogsCommand

    data object Resume : LogsCommand

    data class CopyLog(val logLineId: Long) : LogsCommand

    data object CopySelectedLogs : LogsCommand

    data class CopyFormattedText(val text: String) : LogsCommand

    data object ToolbarClicked : LogsCommand

    data class CreateFilterFromLog(val logLineId: Long) : LogsCommand

    data object OpenSearch : LogsCommand

    data object OpenFiltersScreen : LogsCommand

    data object OpenExtendedCopy : LogsCommand

    data object ClearLogs : LogsCommand

    data object RestartLogging : LogsCommand

    data object KillService : LogsCommand

    data class LogcatSilentFound(val property: String?) : LogsCommand

    data class SetLevelFilter(val levels: Set<LogLevel>) : LogsCommand

    /**
     * Toggles exactly one level. The reducer derives the new set from the current state,
     * so the UI never has to trust the (possibly stale) visual state of the buttons.
     */
    data class ToggleLevelFilter(val level: LogLevel) : LogsCommand

    /**
     * The "all levels" preset chip.
     *
     * Selects every level, or - when it is already the active state - clears the selection
     * entirely, exactly like tapping a chip that is already checked does. The reducer owns the
     * decision, so the chip can never disagree with the level chips below it.
     */
    data object ToggleAllLevels : LogsCommand

    /**
     * The "errors and above" preset chip: selects [LogLevelPresets.ERRORS] (without the crash
     * focus), or clears those levels when it is already the active state.
     */
    data object ToggleErrorLevels : LogsCommand

    /**
     * The "only crashes & errors" preset chip: selects the error levels *and* turns the crash
     * focus on, or turns it off and clears those levels when it is already the active state.
     */
    data object ToggleCrashOnly : LogsCommand

    /**
     * Sets "only crashes & errors" explicitly instead of toggling it.
     *
     * Enabling also selects the error levels it stands for; disabling only clears the crash
     * focus and leaves the level chips alone.
     */
    data class SetCrashOnly(val enabled: Boolean) : LogsCommand

    /**
     * "Only this tag / PID / package": the three quick filters are mutually exclusive, the
     * reducer keeps only the one that was passed.
     */
    data class ApplyQuickFilter(
        val tag: String? = null,
        val pid: Int? = null,
        val packageName: String? = null,
    ) : LogsCommand

    data object ClearQuickFilters : LogsCommand

    data object ExportFailed : LogsCommand

    /**
     * The export was written: [result] carries the line count and the byte size for the
     * "exported N lines (X KB) to ..." report, [uri] is the destination the user picked.
     */
    data class ExportFinished(val uri: Uri, val result: ExportLogsResult) : LogsCommand

    /**
     * "Share as text". Shares the selection when there is one and the rows the query/filters
     * left on screen otherwise - the same range "copy selected" and "export selected" use.
     */
    data object ShareLogsAsText : LogsCommand

    /** "Share as file": the same range as [ShareLogsAsText], written to `cacheDir/share`. */
    data object ShareLogsAsFile : LogsCommand

    /** "Share this line" from the long press menu of one row. */
    data class ShareLog(val logLineId: Long) : LogsCommand

    /** The text to hand to the share sheet (formatted off the main thread). */
    data class ShareFormattedText(val text: String) : LogsCommand

    /** The shareable content URI of the file written for "share as file". */
    data class ShareFileReady(val uri: Uri) : LogsCommand

    data object ShareFailed : LogsCommand
}
