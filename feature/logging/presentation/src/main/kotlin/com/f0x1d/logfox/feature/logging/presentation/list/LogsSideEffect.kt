package com.f0x1d.logfox.feature.logging.presentation.list

import com.f0x1d.logfox.core.tea.ReliableSideEffect
import android.net.Uri
import com.f0x1d.logfox.feature.logging.api.model.ExportLogsOptions
import com.f0x1d.logfox.feature.logging.api.model.ExportLogsResult
import com.f0x1d.logfox.feature.logging.api.model.LogLevel
import com.f0x1d.logfox.feature.logging.api.model.LogLine

internal sealed interface LogsSideEffect {
    // Business logic side effects - handled by EffectHandler
    data object LoadLogs : LogsSideEffect

    data object ObservePreferences : LogsSideEffect

    data class SyncSelectedLines(val lines: List<LogLine>) : LogsSideEffect

    data class CreateRecordingFromLines(val lines: List<LogLine>) : LogsSideEffect

    data class ExportLogsTo(
        val uri: Uri,
        val lines: List<LogLine>,
        val options: ExportLogsOptions = ExportLogsOptions(),
    ) : LogsSideEffect

    data class FormatAndCopyLog(val logLine: LogLine) : LogsSideEffect

    data class FormatAndCopyLogs(val lines: List<LogLine>) : LogsSideEffect

    /** Formats one line for "share this line" (it is already display formatted). */
    data class FormatAndShareLog(val logLine: LogLine) : LogsSideEffect

    /** Formats the shared range as one text blob, on the IO dispatcher and with a line cap. */
    data class FormatAndShareLogs(val lines: List<LogLine>) : LogsSideEffect

    /** Writes the shared range into `cacheDir/share/logfox-<yyyyMMdd-HHmmss>.txt`. */
    data class WriteLogsForShare(val lines: List<LogLine>) : LogsSideEffect

    data object PrepareExport : LogsSideEffect

    data object PrepareSaveCurrentLogs : LogsSideEffect

    // UI side effects - handled by Fragment
    data object NavigateToRecordings : LogsSideEffect, ReliableSideEffect

    data object OpenFilters : LogsSideEffect, ReliableSideEffect

    data class OpenEditFilter(val filterId: Long) : LogsSideEffect, ReliableSideEffect

    data class OpenEditFilterFromLogLine(
        val uid: String,
        val pid: String,
        val tid: String,
        val packageName: String?,
        val tag: String,
        val content: String,
        val level: LogLevel,
    ) : LogsSideEffect, ReliableSideEffect

    data class CopyText(val text: String) : LogsSideEffect, ReliableSideEffect

    /** Opens the system share sheet with [text] as `EXTRA_TEXT`. */
    data class LaunchShareText(val text: String) : LogsSideEffect, ReliableSideEffect

    /** Opens the system share sheet with the content [uri] as `EXTRA_STREAM`. */
    data class LaunchShareFile(val uri: Uri) : LogsSideEffect, ReliableSideEffect

    data object ShowShareFailed : LogsSideEffect, ReliableSideEffect

    data object NavigateToSearch : LogsSideEffect, ReliableSideEffect

    data object NavigateToExtendedCopy : LogsSideEffect, ReliableSideEffect

    data class LaunchExportPicker(val filename: String) : LogsSideEffect, ReliableSideEffect

    data class LaunchSaveCurrentPicker(val filename: String) : LogsSideEffect, ReliableSideEffect

    data object ClearLogs : LogsSideEffect

    /**
     * Persists the level chips.
     *
     * They only lived in the view model, so anything that re-created it - switching the logging
     * backend tears the activity down - brought back "all levels", which reads as "my filter was
     * cleared for no reason".
     */
    data class PersistLevelFilters(val levels: Set<LogLevel>) :
        LogsSideEffect

    data object RestartLogging : LogsSideEffect

    data object KillService : LogsSideEffect

    data object CheckLogcatSilent : LogsSideEffect

    // UI side effects
    data class LogcatSilentWarning(val property: String) : LogsSideEffect, ReliableSideEffect

    data object ShowExportFailed : LogsSideEffect, ReliableSideEffect

    /**
     * The export finished: the screen reports lines / size / destination.
     *
     * Deliberately *not* [ReliableSideEffect]: a "exported ..." toast replayed minutes later
     * (after the view was recreated) is worse than not showing it - the file is there either
     * way and the user can see it in the picker's last location.
     */
    data class ShowExportSucceeded(
        val uri: Uri,
        val result: ExportLogsResult,
    ) : LogsSideEffect
}
