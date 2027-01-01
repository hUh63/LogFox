package com.f0x1d.logfox.feature.logging.presentation.list

import com.f0x1d.logfox.core.tea.ReduceResult
import com.f0x1d.logfox.core.tea.Reducer
import com.f0x1d.logfox.core.tea.noSideEffects
import com.f0x1d.logfox.core.tea.withSideEffects
import com.f0x1d.logfox.feature.filters.api.model.CompiledLogQuery
import com.f0x1d.logfox.feature.filters.api.model.compileMatcher
import com.f0x1d.logfox.feature.filters.api.model.LogFilterMatcher
import com.f0x1d.logfox.feature.logging.api.model.LogLevel
import com.f0x1d.logfox.feature.logging.api.model.LogLine
import javax.inject.Inject

internal class LogsReducer @Inject constructor() : Reducer<LogsState, LogsCommand, LogsSideEffect> {

    override fun reduce(
        state: LogsState,
        command: LogsCommand,
    ): ReduceResult<LogsState, LogsSideEffect> = when (command) {
        is LogsCommand.LogsLoaded -> {
            val paramsChanged = command.query != state.query ||
                command.filters != state.filters ||
                command.caseSensitive != state.caseSensitive ||
                command.searchMode != state.searchMode ||
                command.showLogValues != state.showLogValues ||
                command.sessionGeneration != state.sessionGeneration

            // The service pushes a buffer snapshot every few hundred milliseconds even
            // when nothing arrived. Re-filtering, re-formatting and re-diffing the whole list
            // (up to 10k rows) for those several times a second showed up as jank, GC churn
            // and battery drain
            //
            // The last row is compared as a whole, not just its content: a continuation
            // line can change the tag/level/time as well, and ids are reused after a
            // "clear + restart", so id equality alone would freeze the list on the very
            // first tick of the new session
            val logsUnchanged = !paramsChanged && (
                state.logs === command.logs ||
                    (state.logs.size == command.logs.size &&
                        state.logs.firstOrNull()?.id == command.logs.firstOrNull()?.id &&
                        state.logs.lastOrNull() == command.logs.lastOrNull())
                )

            if (logsUnchanged) return@reduce state.noSideEffects()

            // "Paused" means "do not follow the tail", not "stop receiving rows". Freezing
            // the buffer as well made a list the user had merely scrolled through stop
            // updating for good - indistinguishable from a broken logging pipeline - and the
            // unread counter could never grow while it was frozen.

            // The buffer was emptied from outside (MCP clear_logs, a service restart): no
            // selection/expansion may survive into the next session, whose ids restart at 0.
            // This was handled only for the UI's own ClearLogs command.
            if (command.logs.isEmpty() && state.logs.isNotEmpty()) {
                val cleared = state.copy(
                    logs = command.logs,
                    query = command.query,
                    caseSensitive = command.caseSensitive,
                    filters = command.filters,
                    searchMode = command.searchMode,
                    showLogValues = command.showLogValues,
                    selectedIds = emptySet(),
                    selectAllRange = null,
                    expandedOverrides = emptyMap(),
                    // The buffer was emptied, so its session counter restarted as well
                    appendedTotal = command.appendedTotal,
                    sessionGeneration = command.sessionGeneration,
                )

                return@reduce if (state.selectedIds.isNotEmpty() || state.selectAllRange != null) {
                    cleared.withSideEffects(LogsSideEffect.SyncSelectedLines(emptyList()))
                } else {
                    cleared.noSideEffects()
                }
            }

            // A new session behind the reducer's back ("clear logs" from another screen, a
            // service restart): the buffer was emptied and started collecting again, so the ids
            // restart at 0 while the old snapshot is still non-empty. The tail id - and the head
            // id - go *backwards* in that case, which a growing buffer can never do. The session
            // counter does the same, and it is the signal that still works when the new session
            // has already grown past the old tail (a few hundred lines arrive between two ticks).
            //
            // Clipping the selection to the new id range (the pruning below) is not enough: the
            // new session's ids 0..40 fall inside the old bounds just as well, so the old
            // selection, the old "select all" bounds and the old expansion flags stuck to
            // completely unrelated lines.
            //
            // The buffer's sessionGeneration is authoritative: clear + fast refill can leave
            // the new snapshot with ids and an appendedTotal that no longer look "backwards",
            // which defeated all three heuristics above.
            val previousHeadId = state.logs.firstOrNull()?.id ?: -1L
            val previousTailId = state.logs.lastOrNull()?.id ?: -1L
            val newHeadId = command.logs.firstOrNull()?.id ?: -1L
            val newTailId = command.logs.lastOrNull()?.id ?: -1L

            val sessionRestarted = state.logs.isNotEmpty() &&
                command.logs.isNotEmpty() &&
                (command.sessionGeneration != state.sessionGeneration ||
                    newTailId < previousTailId ||
                    newHeadId < previousHeadId ||
                    command.appendedTotal < state.appendedTotal)

            if (sessionRestarted) {
                val restarted = state.copy(
                    logs = command.logs,
                    query = command.query,
                    caseSensitive = command.caseSensitive,
                    filters = command.filters,
                    searchMode = command.searchMode,
                    showLogValues = command.showLogValues,
                    selectedIds = emptySet(),
                    selectAllRange = null,
                    expandedOverrides = emptyMap(),
                    appendedTotal = command.appendedTotal,
                    sessionGeneration = command.sessionGeneration,
                )

                return@reduce if (state.hasSelection()) {
                    restarted.withSideEffects(LogsSideEffect.SyncSelectedLines(emptyList()))
                } else {
                    restarted.noSideEffects()
                }
            }

            // Drop selection/expand entries of lines that were already evicted from the
            // buffer: the sets were only ever added to, so they grew for the whole session (and
            // ids are reused after a clear, leaking stale expand state into new lines).
            //
            // The buffer only evicts from its head, so when the new snapshot still starts with
            // the very same line nothing was lost and neither set has to be rebuilt - which also
            // keeps their identity stable, letting the view state mapper reuse the previous rows
            // instead of mapping the whole buffer again.
            // The head moving covers eviction and "clear" from the UI (a restart behind the
            // reducer's back is handled above, where the whole selection is dropped).
            val headMoved = previousHeadId != newHeadId

            val needsPruning = headMoved &&
                (state.selectedIds.isNotEmpty() || state.expandedOverrides.isNotEmpty() ||
                    state.selectAllRange != null)

            // Ids increase monotonically and eviction only happens at the head, so the lines
            // still in the buffer are exactly the ids in [headId, tailId]. Testing a range is
            // O(k) over the (small) selection sets; the old code built a HashSet of *every*
            // buffered id - tens of thousands of boxed longs, three times a second, on the main
            // thread - only to drop a handful of entries.
            val headId = command.logs.firstOrNull()?.id
            val tailId = command.logs.lastOrNull()?.id

            // Everything still buffered lies in [headId, tailId]; null means "nothing to prune"
            val keptRange = if (needsPruning && headId != null && tailId != null) {
                headId..tailId
            } else {
                null
            }

            // On a full buffer the head moves on every tick, so this runs on every snapshot:
            // check for a stale entry first (no allocation) and rebuild only when one exists -
            // filterTo/filterKeys used to build a 10k-entry set plus a LinkedHashMap per tick
            // just to throw them away again when nothing was out of range
            val selectedIds = if (keptRange == null) {
                state.selectedIds
            } else {
                val stale = state.selectedIds.any { it < keptRange.first || it > keptRange.last }
                if (!stale) state.selectedIds else state.selectedIds.filterTo(HashSet()) { it in keptRange }
            }

            val expandedOverrides = if (keptRange == null) {
                state.expandedOverrides
            } else {
                val stale = state.expandedOverrides.keys.any { it < keptRange.first || it > keptRange.last }
                if (!stale) state.expandedOverrides else state.expandedOverrides.filterKeys { it in keptRange }
            }

            // "Select all" bounds must not leak onto lines of a new session (ids restart at 0
            // after a clear): keep only the part that is still buffered
            val selectAllRange = if (keptRange == null) {
                state.selectAllRange
            } else {
                state.selectAllRange?.let { range ->
                    val clipped = maxOf(range.first, keptRange.first)..minOf(range.last, keptRange.last)

                    if (clipped.isEmpty()) null else clipped
                }
            }

            val newState = state.copy(
                logs = command.logs,
                query = command.query,
                caseSensitive = command.caseSensitive,
                filters = command.filters,
                searchMode = command.searchMode,
                showLogValues = command.showLogValues,
                expandedOverrides = expandedOverrides,
                selectedIds = selectedIds,
                selectAllRange = selectAllRange,
                appendedTotal = command.appendedTotal,
                sessionGeneration = command.sessionGeneration,
            )

            if (selectedIds.size != state.selectedIds.size) {
                newState.withSideEffects(
                    LogsSideEffect.SyncSelectedLines(newState.logsByIds(selectedIds)),
                )
            } else {
                newState.noSideEffects()
            }
        }

        is LogsCommand.PreferencesUpdated -> {
            state.copy(
                resumeLoggingWithBottomTouch = command.resumeLoggingWithBottomTouch,
                textSize = command.textSize,
                logsExpanded = command.logsExpanded,
                // Driven by the settings (Settings -> UI) now, not by a menu check mark, so
                // they arrive on the very same preference flow as the rest of the options
                keepScreenOn = command.keepScreenOn,
                secretsOnly = command.secretsOnly,
            ).noSideEffects()
        }

        is LogsCommand.ItemClicked -> {
            if (state.hasSelection()) {
                // Changing one row needs concrete ids; the "all" bounds are expanded once here
                // instead of on every rendering pass
                val expanded = state.expandSelection()
                val newIds = expanded.selectedIds.toggle(command.logLineId)

                expanded.copy(selectedIds = newIds)
                    .withSideEffects(LogsSideEffect.SyncSelectedLines(expanded.logsByIds(newIds)))
            } else {
                val currentExpanded = state.expandedOverrides.getOrElse(command.logLineId) {
                    state.logsExpanded
                }
                state.copy(
                    expandedOverrides = state.expandedOverrides +
                        (command.logLineId to !currentExpanded),
                ).noSideEffects()
            }
        }

        is LogsCommand.SelectLine -> {
            val expanded = state.expandSelection()

            val newIds = if (command.selected) {
                expanded.selectedIds + command.logLineId
            } else {
                expanded.selectedIds - command.logLineId
            }

            expanded.copy(selectedIds = newIds)
                .withSideEffects(LogsSideEffect.SyncSelectedLines(expanded.logsByIds(newIds)))
        }

        is LogsCommand.SelectAll -> {
            // "Select all" used to toggle to an empty selection on the second tap, which
            // deselected everything and left selection mode - the opposite of the label.
            // Deselecting is the job of the close button / ClearSelection.
            val range = command.firstId..command.lastId

            if (state.selectAllRange == range) {
                state.noSideEffects()
            } else {
                // O(1): the selection is kept as id bounds, and no id is boxed. Copy/export
                // resolve the bounds against the visible rows when they are actually used.
                state.copy(
                    selectedIds = emptySet(),
                    selectAllRange = range,
                ).noSideEffects()
            }
        }

        is LogsCommand.ClearSelection -> {
            state.copy(selectedIds = emptySet(), selectAllRange = null)
                .withSideEffects(LogsSideEffect.SyncSelectedLines(emptyList()))
        }

        is LogsCommand.SelectedToRecording -> {
            val lines = state.selectedLines()

            if (lines.isEmpty()) {
                // The selection can be non-empty in the state while the active filter hides
                // every selected row (selection mode stays on, see LogsViewState.selecting):
                // recording nothing is worse than doing nothing
                state.noSideEffects()
            } else {
                state.withSideEffects(
                    LogsSideEffect.CreateRecordingFromLines(lines = lines),
                    LogsSideEffect.NavigateToRecordings,
                )
            }
        }

        is LogsCommand.ExportSelectedClicked -> {
            val lines = state.selectedLines()

            if (lines.isEmpty()) {
                // Nothing visible is selected: asking for a file name and writing an empty
                // file is worse than doing nothing
                state.noSideEffects()
            } else {
                state.copy(pendingExportLines = lines).withSideEffects(LogsSideEffect.PrepareExport)
            }
        }

        is LogsCommand.ExportPickerReady -> {
            state.withSideEffects(
                LogsSideEffect.LaunchExportPicker(filename = command.filename),
            )
        }

        is LogsCommand.ExportSelectedTo -> {
            state.copy(pendingExportLines = null).withSideEffects(
                LogsSideEffect.ExportLogsTo(
                    uri = command.uri,
                    lines = state.pendingExportLines ?: state.selectedLines(),
                    options = command.options,
                ),
            )
        }

        is LogsCommand.SaveCurrentLogsClicked -> {
            val lines = state.visibleLogs()

            if (lines.isEmpty()) {
                state.noSideEffects()
            } else {
                state.copy(pendingSaveCurrentLines = lines)
                    .withSideEffects(LogsSideEffect.PrepareSaveCurrentLogs)
            }
        }

        is LogsCommand.SaveCurrentPickerReady -> {
            state.withSideEffects(
                LogsSideEffect.LaunchSaveCurrentPicker(filename = command.filename),
            )
        }

        is LogsCommand.SaveCurrentLogsTo -> {
            state.copy(pendingSaveCurrentLines = null).withSideEffects(
                LogsSideEffect.ExportLogsTo(
                    uri = command.uri,
                    // "Save current logs" means what the list shows, not the whole buffer
                    lines = state.pendingSaveCurrentLines ?: state.visibleLogs(),
                    options = command.options,
                ),
            )
        }

        is LogsCommand.ExportFailed -> {
            state.withSideEffects(LogsSideEffect.ShowExportFailed)
        }

        is LogsCommand.ExportFinished -> {
            // Nothing changed in the state: the report (lines / size / destination) is a pure
            // UI side effect
            state.withSideEffects(LogsSideEffect.ShowExportSucceeded(uri = command.uri, result = command.result))
        }

        is LogsCommand.ShareLogsAsText -> {
            val lines = state.shareLines()

            if (lines.isEmpty()) {
                // Same reason as the export entries: asking the system for a share target and
                // handing it an empty payload looks like a broken button
                state.withSideEffects(LogsSideEffect.ShowShareFailed)
            } else {
                state.withSideEffects(LogsSideEffect.FormatAndShareLogs(lines))
            }
        }

        is LogsCommand.ShareLogsAsFile -> {
            val lines = state.shareLines()

            if (lines.isEmpty()) {
                state.withSideEffects(LogsSideEffect.ShowShareFailed)
            } else {
                state.withSideEffects(LogsSideEffect.WriteLogsForShare(lines))
            }
        }

        is LogsCommand.ShareLog -> {
            val index = state.logs.indexOfId(command.logLineId)
            val logLine = if (index < 0) null else state.logs[index]

            if (logLine == null) return@reduce state.noSideEffects()

            state.withSideEffects(LogsSideEffect.FormatAndShareLog(logLine))
        }

        is LogsCommand.ShareFormattedText -> {
            state.withSideEffects(LogsSideEffect.LaunchShareText(command.text))
        }

        is LogsCommand.ShareFileReady -> {
            state.withSideEffects(LogsSideEffect.LaunchShareFile(command.uri))
        }

        is LogsCommand.ShareFailed -> {
            state.withSideEffects(LogsSideEffect.ShowShareFailed)
        }

        is LogsCommand.SwitchState -> {
            state.copy(paused = !state.paused).noSideEffects()
        }

        is LogsCommand.Pause -> {
            if (state.paused) {
                state.noSideEffects()
            } else {
                state.copy(paused = true).noSideEffects()
            }
        }

        is LogsCommand.Resume -> {
            if (!state.paused) {
                state.noSideEffects()
            } else {
                state.copy(paused = false).noSideEffects()
            }
        }

        is LogsCommand.CopyLog -> {
            val index = state.logs.indexOfId(command.logLineId)
            val logLine = if (index < 0) null else state.logs[index]

            if (logLine == null) return@reduce state.noSideEffects()

            state.withSideEffects(
                LogsSideEffect.FormatAndCopyLog(logLine),
            )
        }

        is LogsCommand.CopySelectedLogs -> {
            val lines = state.selectedLines()

            if (lines.isEmpty()) {
                // Same as the export entry: a selection hidden by the active filter has nothing
                // to copy, and an empty clipboard plus a "copied" snackbar is a lie
                state.noSideEffects()
            } else {
                state.withSideEffects(LogsSideEffect.FormatAndCopyLogs(lines = lines))
            }
        }

        is LogsCommand.CopyFormattedText -> {
            state.withSideEffects(
                LogsSideEffect.CopyText(command.text),
            )
        }

        is LogsCommand.ToolbarClicked -> {
            val sideEffect = when {
                state.filters.isEmpty() -> LogsSideEffect.OpenFilters
                state.filters.size == 1 -> LogsSideEffect.OpenEditFilter(state.filters.first().id)
                else -> LogsSideEffect.OpenEditFilter(state.filters.last().id)
            }
            state.withSideEffects(sideEffect)
        }

        is LogsCommand.CreateFilterFromLog -> {
            val index = state.logs.indexOfId(command.logLineId)
            val logLine = if (index < 0) null else state.logs[index]

            if (logLine == null) return@reduce state.noSideEffects()

            state.withSideEffects(
                LogsSideEffect.OpenEditFilterFromLogLine(
                    uid = logLine.uid,
                    pid = logLine.pid,
                    tid = logLine.tid,
                    packageName = logLine.packageName,
                    tag = logLine.tag,
                    content = logLine.content,
                    level = logLine.level,
                ),
            )
        }

        is LogsCommand.OpenSearch -> {
            state.withSideEffects(LogsSideEffect.NavigateToSearch)
        }

        is LogsCommand.OpenFiltersScreen -> {
            state.withSideEffects(LogsSideEffect.OpenFilters)
        }

        is LogsCommand.OpenExtendedCopy -> {
            // The extended-copy screen reads the shared selection source, so a lazy "all"
            // selection is materialised right before it opens (once, not per tick)
            val expanded = state.expandSelection()

            expanded.withSideEffects(
                LogsSideEffect.SyncSelectedLines(expanded.selectedLines()),
                LogsSideEffect.NavigateToExtendedCopy,
            )
        }

        is LogsCommand.SetLevelFilter -> {
            val levels = command.levels

            state.copy(
                levelFilters = levels,
                // Crash focus only makes sense on top of the error levels: a different level
                // set means the preset chip it belongs to is no longer active
                crashOnly = state.crashOnly && LogLevelPresets.isErrors(levels),
            ).withSideEffects(LogsSideEffect.PersistLevelFilters(levels))
        }

        is LogsCommand.ToggleLevelFilter -> {
            val levels = if (command.level in state.levelFilters) {
                state.levelFilters - command.level
            } else {
                state.levelFilters + command.level
            }

            state.copy(
                levelFilters = levels,
                crashOnly = state.crashOnly && LogLevelPresets.isErrors(levels),
            ).withSideEffects(LogsSideEffect.PersistLevelFilters(levels))
        }

        is LogsCommand.ToggleAllLevels -> {
            // A preset chip is a shortcut over the ordinary level chips: tapping an active
            // "all levels" clears the selection instead of being a dead button
            val levels = if (!state.crashOnly && LogLevelPresets.isAll(state.levelFilters)) {
                emptySet()
            } else {
                LogLevelPresets.ALL
            }

            state.copy(
                levelFilters = levels,
                crashOnly = false,
            ).withSideEffects(LogsSideEffect.PersistLevelFilters(levels))
        }

        is LogsCommand.ToggleErrorLevels -> {
            val active = !state.crashOnly && LogLevelPresets.isErrors(state.levelFilters)
            val levels = if (active) {
                // Cancel the levels the preset stands for; anything else the user had picked
                // stays selected
                state.levelFilters - LogLevelPresets.ERRORS
            } else {
                LogLevelPresets.ERRORS
            }

            state.copy(
                levelFilters = levels,
                crashOnly = false,
            ).withSideEffects(LogsSideEffect.PersistLevelFilters(levels))
        }

        is LogsCommand.ToggleCrashOnly -> {
            if (state.crashOnly) {
                // Tapping the active preset cancels it: the focus goes off and the error levels
                // it had selected are cleared again
                val levels = state.levelFilters - LogLevelPresets.ERRORS

                state.copy(
                    levelFilters = levels,
                    crashOnly = false,
                ).withSideEffects(LogsSideEffect.PersistLevelFilters(levels))
            } else {
                // Selecting the preset selects the ordinary level chips it stands for, so the
                // chip row always agrees with what is actually shown
                val levels = LogLevelPresets.ERRORS

                state.copy(
                    levelFilters = levels,
                    crashOnly = true,
                ).withSideEffects(LogsSideEffect.PersistLevelFilters(levels))
            }
        }

        is LogsCommand.SetCrashOnly -> {
            if (command.enabled) {
                if (state.crashOnly && LogLevelPresets.isErrors(state.levelFilters)) {
                    state.noSideEffects()
                } else {
                    state.copy(
                        levelFilters = LogLevelPresets.ERRORS,
                        crashOnly = true,
                    ).withSideEffects(LogsSideEffect.PersistLevelFilters(LogLevelPresets.ERRORS))
                }
            } else if (state.crashOnly) {
                state.copy(crashOnly = false).noSideEffects()
            } else {
                state.noSideEffects()
            }
        }

        is LogsCommand.ApplyQuickFilter -> {
            // Mutually exclusive by construction: the command sets exactly the field the user
            // picked and resets the other two, so the three filters can never stack up into a
            // combination the user cannot clear in one tap
            state.copy(
                quickTag = command.tag,
                quickPid = command.pid,
                quickPackage = command.packageName,
            ).noSideEffects()
        }

        is LogsCommand.ClearQuickFilters -> {
            if (state.quickTag == null && state.quickPid == null && state.quickPackage == null) {
                state.noSideEffects()
            } else {
                state.copy(
                    quickTag = null,
                    quickPid = null,
                    quickPackage = null,
                ).noSideEffects()
            }
        }

        is LogsCommand.LogcatSilentFound -> {
            val property = command.property

            if (property == null) {
                state.noSideEffects()
            } else {
                state.withSideEffects(LogsSideEffect.LogcatSilentWarning(property))
            }
        }

        is LogsCommand.ClearLogs -> {
            state.copy(
                logs = emptyList(),
                selectedIds = emptySet(),
                // Leaving the select-all bounds behind kept hasSelection() true forever: the
                // next tap toggled a line's selection instead of expanding it, and new ids that
                // happened to fall in the stale range rendered as selected
                selectAllRange = null,
                expandedOverrides = emptyMap(),
                // The export/save flows keep their own snapshot of the lines they were started
                // with; leaving them behind meant an export started before "clear logs" still
                // wrote out lines that no longer exist anywhere in the UI
                pendingExportLines = null,
                pendingSaveCurrentLines = null,
            ).withSideEffects(
                LogsSideEffect.ClearLogs,
                // The shared selection data source is read by the extended-copy screen and by
                // "to recording": without this reset they kept exporting lines the user had
                // already cleared
                LogsSideEffect.SyncSelectedLines(emptyList()),
            )
        }

        is LogsCommand.RestartLogging -> {
            state.withSideEffects(LogsSideEffect.RestartLogging)
        }

        is LogsCommand.KillService -> {
            state.withSideEffects(LogsSideEffect.KillService)
        }
    }

    /**
     * The range the share entries act on.
     *
     * Exactly the same choice "copy selected" / "export selected" make: the selection while the
     * list is in selection mode, the rows the query and the filters left visible otherwise - so
     * what is shared is what is on screen (and not, for example, the whole 60k line buffer).
     */
    private fun LogsState.shareLines(): List<LogLine> =
        if (hasSelection()) selectedLines() else visibleLogs()

    private fun LogsState.selectedLines(): List<LogLine> {
        val range = selectAllRange

        if (range == null) return logsByIds(selectedIds)

        // Bounds -> concrete lines, resolved against the same visibility rules the list uses.
        // Ids ascend with buffer order, so the slice is found by binary search and each line is
        // tested with a precompiled matcher. Materialising visibleLogs() first ran a full
        // filterAndSearch (regex per line + list copy) over the whole 60k-line buffer on the
        // main thread, inside the store lock, for copy/export/to-recording.
        val start = logs.lowerBoundById(range.first)
        val end = logs.lowerBoundById(range.last + 1)

        if (start >= end) return emptyList()

        val visible = visibleMatcher()

        // Batch the candidate slice before testing: one native scan per regex field per chunk
        // replaces up to two JNI calls per filter (plus query / secrets) per line.
        val candidates = ArrayList<LogLine>(end - start)

        for (index in start until end) {
            val line = logs[index]

            if (line.id in range) candidates.add(line)
        }

        return filterWithMatcher(candidates, visible)
    }

    /** First index whose line id is >= [id] (ids ascend with buffer order). */
    private fun List<LogLine>.lowerBoundById(id: Long): Int {
        var low = 0
        var high = size

        while (low < high) {
            val mid = (low + high) ushr 1

            if (this[mid].id < id) low = mid + 1 else high = mid
        }

        return low
    }

    /**
     * Turns the lazy "all visible" bounds into an explicit id set.
     *
     * Only selection *changes* need ids; a pure "select all" stays a range so the tap is O(1)
     * no matter how many rows are on screen.
     */
    private fun LogsState.expandSelection(): LogsState {
        val range = selectAllRange ?: return this

        return copy(
            selectedIds = selectedLines().mapTo(HashSet()) { it.id },
            selectAllRange = null,
        )
    }

    /**
     * Mirrors [LogsViewStateMapper] exactly: the toolbar counts only lines that survived the
     * query and the user filters, so copy/export must use the same set. It previously ignored
     * both, which put invisible lines into the clipboard and into exported files.
     *
     * It now goes through [visibleLineMatcher] like the selection paths do. The old
     * `filterAndSearch` helper only knew the plain (normal) search: in inverted mode it returned
     * the exact complement of what the screen showed, and in regex mode it did a literal
     * contains() - so "save current logs" wrote a different file than the list on screen.
     */
    private fun LogsState.visibleLogs(): List<LogLine> =
        filterWithMatcher(logs, visibleMatcher())

    private fun filterWithMatcher(
        candidates: List<LogLine>,
        visible: VisibleMatcher,
    ): List<LogLine> {
        val verdicts = visible.batchVerdicts(candidates)
            ?: return candidates.filter { visible.matches(it) }

        val result = ArrayList<LogLine>()

        for (index in candidates.indices) {
            if (verdicts[index] == 1.toByte()) result.add(candidates[index])
        }

        return result
    }

    private fun LogsState.logsByIds(ids: Set<Long>): List<LogLine> {
        if (ids.isEmpty()) return emptyList()

        // Ids increase strictly with buffer order, so each lookup is a binary search and only
        // the requested lines are tested against the filter chain. Materialising the whole
        // filtered window first (the previous version) cost an O(n) regex pass plus a full
        // list copy on the main thread for every checkbox tap and every tick that evicted a
        // selected line.
        //
        // Sorted as a primitive array: `ids.sorted()` boxed every id (a "select all" of a full
        // buffer is thousands of Longs) and sorted them through a comparator.
        val sortedIds = ids.toLongArray()
        sortedIds.sort()

        val candidates = ArrayList<LogLine>(sortedIds.size)

        for (id in sortedIds) {
            val index = logs.indexOfId(id)

            if (index >= 0) candidates.add(logs[index])
        }

        return filterWithMatcher(candidates, visibleMatcher())
    }

    /**
     * The visibility predicate [LogsViewStateMapper] applies, as a reusable lambda: filters are
     * compiled once per call instead of once per line, and no intermediate list is built.
     *
     * The query itself is compiled by [CompiledLogQuery], the very same class the mapper uses:
     * this method used to carry its own copy of the regex/normal/inverted rule *without* the
     * mapper's [isExpensiveRegex] guard and 8 KiB text cap, so an exponential pattern froze the
     * main thread here, and copy/export ("save current logs", "copy selected") could see a
     * different set of lines than the screen.
     */
    private fun LogsState.visibleMatcher(): VisibleMatcher = VisibleMatcher(
        matcher = filters.compileMatcher(),
        compiledQuery = CompiledLogQuery.of(
            mode = searchMode,
            query = query,
            caseSensitive = caseSensitive,
        ),
        levels = levelFilters,
        crashOnlyFilter = crashOnly,
        secretsOnlyFilter = secretsOnly,
        quickTagFilter = quickTag,
        quickPidText = quickPid?.toString(),
        quickPackageFilter = quickPackage,
    )

    /** Binary search by id: ids are strictly increasing inside a buffer snapshot. */
    private fun List<LogLine>.indexOfId(id: Long): Int {
        var low = 0
        var high = size

        while (low < high) {
            val middle = (low + high) ushr 1

            if (this[middle].id < id) low = middle + 1 else high = middle
        }

        return if (low < size && this[low].id == id) low else -1
    }

    private fun Set<Long>.toggle(id: Long): Set<Long> =
        if (id in this) this - id else this + id
}

/**
 * The visibility predicate [LogsViewStateMapper] applies, shared by copy/export/select/share.
 *
 * Batch verdicts come from the same native line scanners the mapper uses: one scan per regex
 * field per 4096-line chunk for the user filters, the search query and the secrets focus,
 * instead of up to five JNI round trips per line. Any row left unknown (`-1`, embedded '\n',
 * oversized line, budget overrun or no native engine) goes through [matches] with exact
 * per-line semantics, so batching can never change which lines are copied or exported.
 */
private class VisibleMatcher(
    val matcher: LogFilterMatcher,
    private val compiledQuery: CompiledLogQuery,
    private val levels: Set<LogLevel>,
    private val crashOnlyFilter: Boolean,
    private val secretsOnlyFilter: Boolean,
    private val quickTagFilter: String?,
    private val quickPidText: String?,
    private val quickPackageFilter: String?,
) {
    private companion object {
        const val VERDICT_MATCHED = 1
        const val VERDICT_REJECTED = 0
    }

    fun matches(
        line: LogLine,
        queryVerdict: Int = -1,
        secretVerdict: Int = -1,
        filterVerdict: Int = -1,
    ): Boolean {
        (quickTagFilter == null || line.tag == quickTagFilter) || return false
        (quickPidText == null || line.pid == quickPidText) || return false
        (quickPackageFilter == null || line.packageName == quickPackageFilter) || return false
        // The level set is exact: an empty set means no level is selected.
        line.level in levels || return false
        if (crashOnlyFilter && !LogCrashFocus.matches(line)) return false

        if (secretsOnlyFilter) {
            val secretMatched = when (secretVerdict) {
                VERDICT_MATCHED -> true
                VERDICT_REJECTED -> false
                else -> LogSecretFocus.matches(line)
            }

            if (!secretMatched) return false
        }

        val filterMatched = when (filterVerdict) {
            VERDICT_MATCHED -> true
            VERDICT_REJECTED -> false
            else -> matcher.matches(line)
        }

        if (!filterMatched) return false

        return when (queryVerdict) {
            VERDICT_MATCHED -> true
            VERDICT_REJECTED -> false
            else -> compiledQuery.matches(line)
        }
    }

    /** Returns 1/0 verdicts for every row answered by the batch engines, -1 otherwise. */
    fun batchVerdicts(lines: List<LogLine>): ByteArray? {
        if (lines.isEmpty()) return null

        val queryVerdicts = compiledQuery.batchMatches(lines)
        val secretVerdicts = if (secretsOnlyFilter) LogSecretFocus.batchMatches(lines) else null
        val filterVerdicts = matcher.batchMatches(lines)

        if (queryVerdicts == null && secretVerdicts == null && filterVerdicts == null) return null

        val verdicts = ByteArray(lines.size) { -1 }

        for (index in lines.indices) {
            val q = queryVerdicts?.get(index)?.toInt() ?: -1
            val s = secretVerdicts?.get(index)?.toInt() ?: -1
            val f = filterVerdicts?.get(index)?.toInt() ?: -1

            if (q != -1 && s != -1 && f != -1) {
                verdicts[index] = if (matches(lines[index], q, s, f)) 1 else 0
            }
        }

        return verdicts
    }
}
