package com.f0x1d.logfox.feature.crashes.presentation.details

import com.f0x1d.logfox.core.di.DefaultDispatcher
import com.f0x1d.logfox.core.di.IODispatcher
import com.f0x1d.logfox.core.tea.EffectHandler
import com.f0x1d.logfox.feature.crashes.api.diagnosis.CrashLogAnalyzer
import com.f0x1d.logfox.nativebridge.LogFoxNative
import com.f0x1d.logfox.feature.crashes.api.domain.CheckAppDisabledUseCase
import com.f0x1d.logfox.feature.crashes.api.domain.ClearMappingUseCase
import com.f0x1d.logfox.feature.crashes.api.domain.DeleteCrashUseCase
import com.f0x1d.logfox.feature.crashes.api.domain.ImportMappingUseCase
import com.f0x1d.logfox.feature.crashes.api.data.CrashReportFormat
import com.f0x1d.logfox.feature.crashes.api.domain.ExportCrashReportUseCase
import com.f0x1d.logfox.feature.crashes.api.domain.ExportCrashToFileUseCase
import com.f0x1d.logfox.feature.crashes.api.domain.ExportCrashToZipUseCase
import com.f0x1d.logfox.feature.crashes.api.domain.GetCrashAndLogByIdFlowUseCase
import com.f0x1d.logfox.feature.crashes.api.domain.GetProcessExitReasonsUseCase
import com.f0x1d.logfox.feature.crashes.presentation.details.di.CrashId
import com.f0x1d.logfox.feature.datetime.api.DateTimeFormatter
import com.f0x1d.logfox.feature.preferences.api.domain.crashes.GetUseSeparateNotificationsChannelsForCrashesFlowUseCase
import com.f0x1d.logfox.feature.preferences.api.domain.crashes.GetWrapCrashLogLinesFlowUseCase
import com.f0x1d.logfox.feature.preferences.api.domain.crashes.SetWrapCrashLogLinesUseCase
import com.f0x1d.logfox.feature.preferences.api.domain.logs.GetLogsTextSizeFlowUseCase
import com.f0x1d.logfox.feature.preferences.api.domain.logs.SetLogsTextSizeUseCase
import com.f0x1d.logfox.feature.preferences.api.domain.service.GetLogFileExtensionUseCase
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.withContext
import java.util.Locale
import javax.inject.Inject

internal class CrashDetailsEffectHandler @Inject constructor(
    @CrashId private val crashId: Long,
    private val getCrashAndLogByIdFlowUseCase: GetCrashAndLogByIdFlowUseCase,
    private val deleteCrashUseCase: DeleteCrashUseCase,
    private val checkAppDisabledUseCase: CheckAppDisabledUseCase,
    private val getProcessExitReasonsUseCase: GetProcessExitReasonsUseCase,
    private val exportCrashToFileUseCase: ExportCrashToFileUseCase,
    private val exportCrashReportUseCase: ExportCrashReportUseCase,
    private val exportCrashToZipUseCase: ExportCrashToZipUseCase,
    private val getWrapCrashLogLinesFlowUseCase: GetWrapCrashLogLinesFlowUseCase,
    private val setWrapCrashLogLinesUseCase: SetWrapCrashLogLinesUseCase,
    private val getUseSeparateNotificationsChannelsForCrashesFlowUseCase: GetUseSeparateNotificationsChannelsForCrashesFlowUseCase,
    private val importMappingUseCase: ImportMappingUseCase,
    private val clearMappingUseCase: ClearMappingUseCase,
    private val getLogsTextSizeFlowUseCase: GetLogsTextSizeFlowUseCase,
    private val setLogsTextSizeUseCase: SetLogsTextSizeUseCase,
    private val getLogFileExtensionUseCase: GetLogFileExtensionUseCase,
    private val dateTimeFormatter: DateTimeFormatter,
    @DefaultDispatcher private val defaultDispatcher: CoroutineDispatcher,
    @IODispatcher private val ioDispatcher: CoroutineDispatcher,
) : EffectHandler<CrashDetailsSideEffect, CrashDetailsCommand> {
    /** Last diagnosed log text and its result: DB writes unrelated to the log reuse it. */
    private var lastDiagnosedLog: String? = null
    private var lastDiagnosis: String? = null
    private var lastDiagnosedLength: Int = -1
    private var lastDiagnosedHash: Int = 0

    private suspend fun diagnoseCached(crashLog: String?): String? {
        if (crashLog == null) return null

        // Value comparison, not identity: the flow re-reads and re-traces the log on every
        // AppCrash row update, so each emission is a brand new String instance and `===` never
        // matched - every unrelated DB write re-ran the whole analyse() (1 MB parse, diagnosis,
        // 240 frame translations) on identical text. Length + hash gate the full equals().
        val cached = lastDiagnosedLog
        if (cached != null && lastDiagnosis != null &&
            crashLog.length == lastDiagnosedLength &&
            crashLog.hashCode() == lastDiagnosedHash &&
            crashLog == cached
        ) {
            return lastDiagnosis
        }

        val result = withContext(defaultDispatcher) { diagnose(crashLog) }

        lastDiagnosedLog = crashLog
        lastDiagnosis = result
        lastDiagnosedLength = crashLog.length
        lastDiagnosedHash = crashLog.hashCode()

        return result
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    override suspend fun handle(
        effect: CrashDetailsSideEffect,
        onCommand: suspend (CrashDetailsCommand) -> Unit,
    ) {
        when (effect) {
            is CrashDetailsSideEffect.LoadCrash -> {
                getCrashAndLogByIdFlowUseCase(crashId).collect { value ->
                    // A null emission means the crash was deleted (blacklisted, cleaned up,
                    // removed from the list). Ignoring it left the screen showing a crash
                    // that no longer exists
                    if (value == null) {
                        onCommand(CrashDetailsCommand.CrashNotFound)
                    } else {
                        val crash = value.crash
                        val crashLog = value.log
                        val diagnosisText = diagnoseCached(value.rawLog ?: crashLog)
                        onCommand(CrashDetailsCommand.CrashLoaded(crash, crashLog, diagnosisText))
                    }
                }
            }

            is CrashDetailsSideEffect.ReloadCrash -> {
                // One-shot. LoadCrash keeps collecting for the whole screen, so re-sending
                // it on every mapping import/clear leaked one more permanent collector, and
                // every later DB write re-read + retraced the log once per leaked collector
                val value = getCrashAndLogByIdFlowUseCase(crashId).firstOrNull()

                value?.let { bundle ->
                    val crash = bundle.crash
                    val crashLog = bundle.log
                    val diagnosisText = diagnoseCached(bundle.rawLog ?: crashLog)
                    onCommand(CrashDetailsCommand.CrashLoaded(crash, crashLog, diagnosisText))
                }
            }

            is CrashDetailsSideEffect.LoadExitReasons -> {
                // Empty on Android 10 and older, and for packages the system refuses to share
                // its exit history for: the section simply stays hidden
                // Binder call to ActivityManager: keep it off the main thread
                val exitReasons = withContext(ioDispatcher) {
                    getProcessExitReasonsUseCase(effect.packageName)
                }

                onCommand(CrashDetailsCommand.ExitReasonsLoaded(exitReasons))
            }

            is CrashDetailsSideEffect.ApplyReplace -> {
                // Applied to the original log, so replacements do not stack on each other.
                // MB-scale replace() must not run on the main thread (F0x1d/LogFox#264)
                val replaced = withContext(defaultDispatcher) {
                    effect.originalLog?.replace(effect.find, effect.replaceWith)
                }
                onCommand(CrashDetailsCommand.ReplaceApplied(effect.originalLog, replaced))
            }

            is CrashDetailsSideEffect.FindInLog -> {
                // Scanning a multi-megabyte log must not run on the main thread
                val ranges = withContext(defaultDispatcher) {
                    findMatches(effect.text, effect.query)
                }
                onCommand(CrashDetailsCommand.SearchMatchesFound(effect.query, ranges))
            }

            is CrashDetailsSideEffect.SetWrapCrashLogLines -> {
                setWrapCrashLogLinesUseCase(effect.wrap)
            }

            is CrashDetailsSideEffect.SetTextSize -> {
                setLogsTextSizeUseCase(effect.size)
            }

            is CrashDetailsSideEffect.ObservePreferences -> {
                combine(
                    getWrapCrashLogLinesFlowUseCase(),
                    getUseSeparateNotificationsChannelsForCrashesFlowUseCase(),
                    getLogsTextSizeFlowUseCase(),
                ) { wrapCrashLogLines, useSeparateNotificationsChannelsForCrashes, textSize ->
                    CrashDetailsCommand.PreferencesUpdated(
                        wrapCrashLogLines = wrapCrashLogLines,
                        useSeparateNotificationsChannelsForCrashes = useSeparateNotificationsChannelsForCrashes,
                        textSize = textSize,
                    )
                }.collect { command ->
                    onCommand(command)
                }
            }

            is CrashDetailsSideEffect.PrepareFileExport -> {
                val filename = exportFilename(effect.packageName, effect.dateAndTime, getLogFileExtensionUseCase())
                onCommand(CrashDetailsCommand.FileExportPickerReady(filename))
            }

            is CrashDetailsSideEffect.PrepareZipExport -> {
                val filename = exportFilename(effect.packageName, effect.dateAndTime, "zip")
                onCommand(CrashDetailsCommand.ZipExportPickerReady(filename))
            }

            is CrashDetailsSideEffect.PrepareReportExport -> {
                val extension = CrashReportFormat.fromKey(effect.format).extension
                val filename = exportFilename(effect.packageName, effect.dateAndTime, extension)
                onCommand(CrashDetailsCommand.ReportExportPickerReady(filename, effect.format))
            }

            is CrashDetailsSideEffect.ExportCrashReport -> {
                val result = exportCrashReportUseCase(
                    crashId = crashId,
                    uri = effect.uri,
                    format = CrashReportFormat.fromKey(effect.format),
                )

                if (result.isFailure) {
                    onCommand(
                        CrashDetailsCommand.ExportFailed(result.exceptionOrNull()?.localizedMessage)
                    )
                } else {
                    onCommand(CrashDetailsCommand.ExportSucceeded)
                }
            }

            is CrashDetailsSideEffect.ImportMapping -> {
                val result = importMappingUseCase(effect.uri)

                onCommand(CrashDetailsCommand.MappingImported(result))
            }

            is CrashDetailsSideEffect.ClearMappingStored -> {
                clearMappingUseCase()

                onCommand(CrashDetailsCommand.MappingCleared)
            }

            is CrashDetailsSideEffect.ExportCrashToZip -> {
                val result = exportCrashToZipUseCase(crashId, effect.uri)

                // The Result used to be dropped entirely: a failed export looked like a
                // success and left a truncated/empty file behind
                if (result.isFailure) {
                    onCommand(
                        CrashDetailsCommand.ExportFailed(result.exceptionOrNull()?.localizedMessage)
                    )
                } else {
                    // "Nothing happened" after picking a destination was indistinguishable
                    // from a silent failure
                    onCommand(CrashDetailsCommand.ExportSucceeded)
                }
            }

            is CrashDetailsSideEffect.ExportCrashToFile -> {
                val result = exportCrashToFileUseCase(crashId, effect.uri)

                if (result.isFailure) {
                    onCommand(
                        CrashDetailsCommand.ExportFailed(result.exceptionOrNull()?.localizedMessage)
                    )
                } else {
                    onCommand(CrashDetailsCommand.ExportSucceeded)
                }
            }

            is CrashDetailsSideEffect.ChangeBlacklist -> {
                checkAppDisabledUseCase(effect.appCrash.packageName)
            }

            is CrashDetailsSideEffect.DeleteCrash -> {
                deleteCrashUseCase(effect.appCrash.id)
            }

            // UI side effects - handled by Fragment
            is CrashDetailsSideEffect.OpenAppInfo -> Unit
            is CrashDetailsSideEffect.OpenNotificationSettings -> Unit
            is CrashDetailsSideEffect.ConfirmBlacklist -> Unit
            is CrashDetailsSideEffect.ConfirmDelete -> Unit
            is CrashDetailsSideEffect.CopyText -> Unit
            is CrashDetailsSideEffect.ShareCrashLog -> Unit
            is CrashDetailsSideEffect.Close -> Unit
            is CrashDetailsSideEffect.ShowReplace -> Unit
            is CrashDetailsSideEffect.MappingImported -> Unit
            is CrashDetailsSideEffect.LaunchMappingPicker -> Unit
            is CrashDetailsSideEffect.LaunchFileExportPicker -> Unit
            is CrashDetailsSideEffect.LaunchReportExportPicker -> Unit
            is CrashDetailsSideEffect.LaunchZipExportPicker -> Unit
            is CrashDetailsSideEffect.ExportFailed -> Unit
            is CrashDetailsSideEffect.ExportSucceeded -> Unit
            is CrashDetailsSideEffect.ViewLogDump -> Unit
            is CrashDetailsSideEffect.LogDumpUnavailable -> Unit
        }
    }

    private fun findMatches(text: String, query: String): List<IntRange> {
        if (query.isEmpty() || text.isEmpty()) return emptyList()

        // One native pass with the exact `indexOf(ignoreCase)` folding rule: the Kotlin loop
        // below compared every character through locale-aware character helpers, which on a
        // multi-megabyte ANR trace took tens of milliseconds per query keystroke
        val native = runCatching {
            LogFoxNative.scanContainsRanges(
                text = text,
                needle = query,
                ignoreCase = true,
                maxMatches = MAX_SEARCH_MATCHES,
            )
        }.getOrNull()

        if (native != null) {
            val ranges = ArrayList<IntRange>(native.size / 2)

            for (index in native.indices step 2) {
                val start = native[index]
                val length = native[index + 1]

                ranges += start until start + length
            }

            return ranges
        }

        // Match on the original text case-insensitively. Indices into a lowercased copy do not
        // line up with the original when lowercasing changes the length (e.g. 'İ' -> "i̇"):
        // highlights landed on wrong characters and could run past the end, which made
        // SpannableString.setSpan throw at the tail of the log. It also copied the whole log
        // (multi-megabyte ANR traces) on every call.
        val ranges = ArrayList<IntRange>()
        var index = 0

        while (ranges.size < MAX_SEARCH_MATCHES) {
            index = text.indexOf(query, index, ignoreCase = true)

            if (index == -1) break

            ranges += index until index + query.length
            index += query.length
        }

        return ranges
    }

    /**
     * Chinese crash diagnosis (ported from CrashLens): exception knowledge base, per-frame
     * semantics and the structured root cause / confidence / repair steps. Runs off the main
     * thread because a crash log can be several megabytes.
     */
    private fun diagnose(crashLog: String?): String? {
        if (crashLog.isNullOrBlank()) return null

        return runCatching {
            val analysis = CrashLogAnalyzer.analyze(crashLog)
            if (!analysis.hasContent) return@runCatching null

            buildString {
                append(analysis.diagnosis.toReportText())
                if (analysis.headlineText.isNotEmpty()) {
                    append("异常说明：").append(analysis.headlineText).append('\n')
                }
                if (analysis.summary.isNotEmpty()) {
                    append('\n').append(analysis.summary)
                }
            }.trim()
        }.getOrNull()
    }

    private companion object {
        // Highlighting every occurrence of "at" in a big log meant tens of thousands of
        // spans (dozens of MB of objects). 1000 is far beyond what anyone can scroll to
        const val MAX_SEARCH_MATCHES = 1_000
    }

    private fun exportFilename(packageName: String, dateAndTime: Long, extension: String): String {
        val pkg = packageName.replace(".", "-")
        val formattedDate = dateTimeFormatter.formatForExport(dateAndTime)
        return "crash-$pkg-$formattedDate.$extension"
    }
}
