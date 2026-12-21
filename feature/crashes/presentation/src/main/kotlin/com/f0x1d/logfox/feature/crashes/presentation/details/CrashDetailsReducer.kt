package com.f0x1d.logfox.feature.crashes.presentation.details

import com.f0x1d.logfox.feature.crashes.api.data.MappingImportResult

import com.f0x1d.logfox.core.tea.ReduceResult
import com.f0x1d.logfox.core.tea.Reducer
import com.f0x1d.logfox.core.tea.noSideEffects
import com.f0x1d.logfox.core.tea.withSideEffects
import com.f0x1d.logfox.feature.crashes.api.data.notificationChannelId
import javax.inject.Inject

internal class CrashDetailsReducer @Inject constructor() : Reducer<CrashDetailsState, CrashDetailsCommand, CrashDetailsSideEffect> {

    override fun reduce(
        state: CrashDetailsState,
        command: CrashDetailsCommand,
    ): ReduceResult<CrashDetailsState, CrashDetailsSideEffect> = when (command) {
        is CrashDetailsCommand.CrashLoaded -> {
            // A reload for the same log text (e.g. the row was updated by another screen) must
            // not drop the user's search or the replacement they applied
            val sameLog = state.originalCrashLog === command.crashLog ||
                (state.originalCrashLog != null && state.originalCrashLog == command.crashLog)
            val newState = state.copy(
                crash = command.crash,
                crashLog = command.crashLog,
                originalCrashLog = command.crashLog,
                // The old ranges are dropped because the text may have changed (a mapping import
                // reloads it); keeping the query without its highlights left the search box showing
                // a term nothing was highlighted for
                searchQuery = if (sameLog) state.searchQuery else "",
                searchMatchRanges = if (sameLog) state.searchMatchRanges else emptyList(),
                diagnosisText = if (sameLog) state.diagnosisText else command.diagnosisText,
                loaded = true,
            )

            // The crash flow re-emits the same row on every DB write (a new log line, a mapping
            // import, ...): the exit history is only re-read when the app changed
            if (state.crash?.packageName != command.crash.packageName) {
                newState.withSideEffects(
                    CrashDetailsSideEffect.LoadExitReasons(command.crash.packageName),
                )
            } else {
                newState.noSideEffects()
            }
        }

        is CrashDetailsCommand.ExitReasonsLoaded -> state.copy(
            exitReasons = command.exitReasons,
        ).noSideEffects()

        is CrashDetailsCommand.CrashNotFound -> state.copy(
            crash = null,
            crashLog = null,
            originalCrashLog = null,
            searchMatchRanges = emptyList(),
            diagnosisText = null,
            exitReasons = emptyList(),
            loaded = true,
        ).noSideEffects()

        is CrashDetailsCommand.CopyDiagnosis -> {
            val diagnosisText = state.diagnosisText

            if (diagnosisText != null) {
                state.withSideEffects(CrashDetailsSideEffect.CopyText(diagnosisText))
            } else {
                state.noSideEffects()
            }
        }

        is CrashDetailsCommand.ImportMappingClicked -> state.withSideEffects(
            CrashDetailsSideEffect.LaunchMappingPicker,
        )

        is CrashDetailsCommand.ImportMapping -> state.withSideEffects(
            CrashDetailsSideEffect.ImportMapping(command.uri),
        )

        is CrashDetailsCommand.MappingImported -> state.copy(
            mappingAvailable = command.result is MappingImportResult.Success || state.mappingAvailable,
        ).withSideEffects(
            CrashDetailsSideEffect.MappingImported(command.result),
            CrashDetailsSideEffect.ReloadCrash,
        )

        is CrashDetailsCommand.ClearMappingClicked -> state.withSideEffects(
            CrashDetailsSideEffect.ClearMappingStored,
        )

        is CrashDetailsCommand.MappingCleared -> state.copy(
            mappingAvailable = false,
        ).withSideEffects(
            CrashDetailsSideEffect.ReloadCrash,
        )

        is CrashDetailsCommand.ExportFailed -> state.withSideEffects(
            CrashDetailsSideEffect.ExportFailed(command.message),
        )

        is CrashDetailsCommand.ExportSucceeded -> state.withSideEffects(
            CrashDetailsSideEffect.ExportSucceeded,
        )

        is CrashDetailsCommand.ViewLogDumpClicked -> {
            val dumpFile = state.crash?.logDumpFile

            if (dumpFile != null) {
                state.withSideEffects(CrashDetailsSideEffect.ViewLogDump(dumpFile))
            } else {
                state.withSideEffects(CrashDetailsSideEffect.LogDumpUnavailable)
            }
        }

        is CrashDetailsCommand.ShowReplaceDialog -> state.withSideEffects(
            CrashDetailsSideEffect.ShowReplace,
        )

        is CrashDetailsCommand.ApplyReplace -> state.copy(
            // Applied to the original log, so replacements do not stack on each other.
            // Lets the user strip noisy R8 tokens out of a stacktrace (F0x1d/LogFox#264)
            crashLog = state.originalCrashLog?.replace(command.find, command.replaceWith)
                ?: state.crashLog,
            searchQuery = "",
            searchMatchRanges = emptyList(),
        ).noSideEffects()

        is CrashDetailsCommand.ClearReplace -> state.copy(
            crashLog = state.originalCrashLog,
            searchQuery = "",
            searchMatchRanges = emptyList(),
        ).noSideEffects()

        is CrashDetailsCommand.BlacklistStatusLoaded -> state.copy(
            blacklisted = command.blacklisted,
        ).noSideEffects()

        is CrashDetailsCommand.WrapLinesClicked -> state.withSideEffects(
            CrashDetailsSideEffect.SetWrapCrashLogLines(wrap = !state.wrapCrashLogLines),
        )

        is CrashDetailsCommand.PreferencesUpdated -> state.copy(
            wrapCrashLogLines = command.wrapCrashLogLines,
            useSeparateNotificationsChannelsForCrashes = command.useSeparateNotificationsChannelsForCrashes,
            textSize = command.textSize,
        ).noSideEffects()

        is CrashDetailsCommand.IncreaseTextSize -> state.withSideEffects(
            CrashDetailsSideEffect.SetTextSize(
                size = (state.textSize + TEXT_SIZE_STEP).coerceAtMost(TEXT_SIZE_MAX),
            ),
        )

        is CrashDetailsCommand.DecreaseTextSize -> state.withSideEffects(
            CrashDetailsSideEffect.SetTextSize(
                size = (state.textSize - TEXT_SIZE_STEP).coerceAtLeast(TEXT_SIZE_MIN),
            ),
        )

        is CrashDetailsCommand.OpenAppInfoClicked -> {
            val appCrash = state.crash
            if (appCrash != null) {
                state.withSideEffects(
                    CrashDetailsSideEffect.OpenAppInfo(appCrash.packageName),
                )
            } else {
                state.noSideEffects()
            }
        }

        is CrashDetailsCommand.OpenNotificationSettingsClicked -> {
            val appCrash = state.crash
            if (appCrash != null) {
                state.withSideEffects(
                    CrashDetailsSideEffect.OpenNotificationSettings(appCrash.notificationChannelId),
                )
            } else {
                state.noSideEffects()
            }
        }

        is CrashDetailsCommand.BlacklistClicked -> {
            val appCrash = state.crash
            if (appCrash != null) {
                if (state.blacklisted == false) {
                    state.withSideEffects(CrashDetailsSideEffect.ConfirmBlacklist)
                } else {
                    state.withSideEffects(CrashDetailsSideEffect.ChangeBlacklist(appCrash))
                }
            } else {
                state.noSideEffects()
            }
        }

        is CrashDetailsCommand.ConfirmBlacklist -> {
            val appCrash = state.crash
            if (appCrash != null) {
                state.withSideEffects(CrashDetailsSideEffect.ChangeBlacklist(appCrash))
            } else {
                state.noSideEffects()
            }
        }

        is CrashDetailsCommand.DeleteClicked -> state.withSideEffects(
            CrashDetailsSideEffect.ConfirmDelete,
        )

        is CrashDetailsCommand.ConfirmDelete -> {
            val appCrash = state.crash
            if (appCrash != null) {
                state.withSideEffects(
                    CrashDetailsSideEffect.DeleteCrash(appCrash),
                    CrashDetailsSideEffect.Close,
                )
            } else {
                state.noSideEffects()
            }
        }

        is CrashDetailsCommand.ExportCrashReportClicked -> {
            val appCrash = state.crash
            if (appCrash != null && state.crashLog != null) {
                state.withSideEffects(
                    CrashDetailsSideEffect.PrepareReportExport(
                        packageName = appCrash.packageName,
                        dateAndTime = appCrash.dateAndTime,
                        format = command.format,
                    ),
                )
            } else {
                state.noSideEffects()
            }
        }

        is CrashDetailsCommand.ReportExportPickerReady -> {
            state.withSideEffects(
                CrashDetailsSideEffect.LaunchReportExportPicker(filename = command.filename),
            )
        }

        is CrashDetailsCommand.ExportCrashReport -> {
            state.withSideEffects(
                CrashDetailsSideEffect.ExportCrashReport(
                    uri = command.uri,
                    format = command.format,
                ),
            )
        }

        is CrashDetailsCommand.ExportCrashToFileClicked -> {
            val appCrash = state.crash
            if (appCrash != null && state.crashLog != null) {
                state.withSideEffects(
                    CrashDetailsSideEffect.PrepareFileExport(
                        packageName = appCrash.packageName,
                        dateAndTime = appCrash.dateAndTime,
                    ),
                )
            } else {
                state.noSideEffects()
            }
        }

        is CrashDetailsCommand.ExportCrashToZipClicked -> {
            val appCrash = state.crash
            if (appCrash != null) {
                state.withSideEffects(
                    CrashDetailsSideEffect.PrepareZipExport(
                        packageName = appCrash.packageName,
                        dateAndTime = appCrash.dateAndTime,
                    ),
                )
            } else {
                state.noSideEffects()
            }
        }

        is CrashDetailsCommand.FileExportPickerReady -> {
            state.withSideEffects(
                CrashDetailsSideEffect.LaunchFileExportPicker(filename = command.filename),
            )
        }

        is CrashDetailsCommand.ZipExportPickerReady -> {
            state.withSideEffects(
                CrashDetailsSideEffect.LaunchZipExportPicker(filename = command.filename),
            )
        }

        is CrashDetailsCommand.ExportCrashToFile -> {
            state.withSideEffects(
                CrashDetailsSideEffect.ExportCrashToFile(
                    uri = command.uri,
                ),
            )
        }

        is CrashDetailsCommand.ExportCrashToZip -> {
            state.withSideEffects(
                CrashDetailsSideEffect.ExportCrashToZip(
                    uri = command.uri,
                ),
            )
        }

        is CrashDetailsCommand.CopyCrashLog -> {
            val crashLog = state.crashLog
            if (crashLog != null) {
                state.withSideEffects(
                    CrashDetailsSideEffect.CopyText(crashLog),
                )
            } else {
                state.noSideEffects()
            }
        }

        is CrashDetailsCommand.ShareCrashLog -> {
            val crashLog = state.crashLog
            if (crashLog != null) {
                state.withSideEffects(
                    CrashDetailsSideEffect.ShareCrashLog(crashLog, state.crash?.logFile),
                )
            } else {
                state.noSideEffects()
            }
        }

        is CrashDetailsCommand.SearchInLog -> {
            // Matching is done off the main thread: the reducer runs synchronously from the
            // SearchView callback, and lowercasing + scanning a multi-megabyte ANR log froze
            // the UI on every keystroke
            if (command.query.isEmpty()) {
                state.copy(searchQuery = command.query, searchMatchRanges = emptyList())
                    .noSideEffects()
            } else {
                state.copy(searchQuery = command.query)
                    .withSideEffects(
                        CrashDetailsSideEffect.FindInLog(
                            query = command.query,
                            text = state.crashLog.orEmpty(),
                        ),
                    )
            }
        }

        is CrashDetailsCommand.SearchMatchesFound -> {
            // Results can arrive out of order; only the current query may update the ranges
            if (command.query != state.searchQuery) {
                state.noSideEffects()
            } else {
                state.copy(searchMatchRanges = command.ranges).noSideEffects()
            }
        }
    }

    private companion object {
        const val TEXT_SIZE_STEP = 2
        const val TEXT_SIZE_MIN = 8
        const val TEXT_SIZE_MAX = 30
    }
}
