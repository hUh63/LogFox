package com.f0x1d.logfox.feature.crashes.presentation.details

import com.f0x1d.logfox.feature.crashes.api.data.MappingImportResult

import android.net.Uri
import com.f0x1d.logfox.feature.crashes.api.model.AppCrash
import com.f0x1d.logfox.feature.crashes.api.model.ProcessExitInfo

internal sealed interface CrashDetailsCommand {
    data class CrashLoaded(
        val crash: AppCrash,
        val crashLog: String?,
        val diagnosisText: String? = null,
    ) : CrashDetailsCommand

    data object CopyDiagnosis : CrashDetailsCommand

    /** The crash was deleted while the screen (or a restored navigation) pointed at it. */
    data object CrashNotFound : CrashDetailsCommand

    data class BlacklistStatusLoaded(val blacklisted: Boolean?) : CrashDetailsCommand

    /** System recorded exit reasons of the crash's app (Android 11+), newest first. */
    data class ExitReasonsLoaded(val exitReasons: List<ProcessExitInfo>) : CrashDetailsCommand

    data class PreferencesUpdated(
        val wrapCrashLogLines: Boolean,
        val useSeparateNotificationsChannelsForCrashes: Boolean,
        val textSize: Int,
    ) : CrashDetailsCommand

    data object WrapLinesClicked : CrashDetailsCommand

    data object IncreaseTextSize : CrashDetailsCommand

    data object DecreaseTextSize : CrashDetailsCommand

    data object OpenAppInfoClicked : CrashDetailsCommand

    data object OpenNotificationSettingsClicked : CrashDetailsCommand

    data object BlacklistClicked : CrashDetailsCommand

    data object ConfirmBlacklist : CrashDetailsCommand

    data object DeleteClicked : CrashDetailsCommand

    data object ConfirmDelete : CrashDetailsCommand

    data object ExportCrashToFileClicked : CrashDetailsCommand

    data object ExportCrashToZipClicked : CrashDetailsCommand

    data class FileExportPickerReady(val filename: String) : CrashDetailsCommand

    data class ZipExportPickerReady(val filename: String) : CrashDetailsCommand

    data class ExportCrashToFile(val uri: Uri) : CrashDetailsCommand

    data class ExportCrashToZip(val uri: Uri) : CrashDetailsCommand

    data class ExportCrashReportClicked(val format: String) : CrashDetailsCommand

    data class ReportExportPickerReady(val filename: String, val format: String) : CrashDetailsCommand

    data class ExportCrashReport(val uri: Uri, val format: String) : CrashDetailsCommand

    data object CopyCrashLog : CrashDetailsCommand

    data object ViewLogDumpClicked : CrashDetailsCommand

    data object ShareCrashLog : CrashDetailsCommand

    data class SearchInLog(val query: String) : CrashDetailsCommand

    data class SearchMatchesFound(val query: String, val ranges: List<IntRange>) : CrashDetailsCommand

    data object ShowReplaceDialog : CrashDetailsCommand

    data class ApplyReplace(val find: String, val replaceWith: String) : CrashDetailsCommand

    /** Result of applying a replacement off the main thread; [baseLog] guards against stale results. */
    data class ReplaceApplied(val baseLog: String?, val crashLog: String?) : CrashDetailsCommand

    data object ClearReplace : CrashDetailsCommand

    data object ImportMappingClicked : CrashDetailsCommand

    data class ImportMapping(val uri: Uri) : CrashDetailsCommand

    data class MappingImported(val result: MappingImportResult) : CrashDetailsCommand

    data object ClearMappingClicked : CrashDetailsCommand

    data object MappingCleared : CrashDetailsCommand

    /** Export finished with an error; [message] is the localized failure reason. */
    data class ExportFailed(val message: String?) : CrashDetailsCommand

    data object ExportSucceeded : CrashDetailsCommand
}
