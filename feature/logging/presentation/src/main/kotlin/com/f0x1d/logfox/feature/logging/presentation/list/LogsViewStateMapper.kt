package com.f0x1d.logfox.feature.logging.presentation.list

import com.f0x1d.logfox.core.tea.ViewStateMapper
import com.f0x1d.logfox.feature.datetime.api.DateTimeFormatter
import com.f0x1d.logfox.feature.filters.api.model.LogFilterMatcher
import com.f0x1d.logfox.feature.filters.api.model.UserFilter
import com.f0x1d.logfox.feature.filters.api.model.compileMatcher
import com.f0x1d.logfox.feature.filters.api.model.isExpensiveRegex
import com.f0x1d.logfox.feature.logging.api.model.LogLevel
import com.f0x1d.logfox.feature.logging.api.model.LogLine
import com.f0x1d.logfox.feature.logging.api.model.ShowLogValues
import com.f0x1d.logfox.feature.logging.presentation.list.model.LogLineItem
import com.f0x1d.logfox.feature.logging.presentation.list.model.LogRows
import com.f0x1d.logfox.feature.logging.presentation.list.model.toPresentationModel
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject

/**
 * Maps the log state to what the list renders.
 *
 * Every tick used to rebuild the whole list: [LogLine.formatOriginal] (a new string per line,
 * plus one or two formatted dates) and a fresh [LogLineItem] for *every* buffered line, handed
 * over as a new `ArrayList` - and the adapter then copied that list once more into its own array.
 * With a 10k-row buffer at a 300 ms tick that was ~33k strings and objects plus 2 x 10k copied
 * references per second, and with the buffer limit scaling with the heap it would have been worse.
 *
 * Three layers of reuse fix that:
 *
 * 1. Items are cached per log line id and reused until one of their real inputs changes (shown
 *    values, text size, expanded state, selected state). A cache miss simply re-formats a line,
 *    so a concurrent read can never produce wrong output.
 * 2. The pass itself is incremental. The buffer only appends at the tail and evicts from the
 *    head, so the previous snapshot is normally a *slice* of the new one. When that slice can be
 *    proven identical (the tail line is found by id and is the same object, the head line, the
 *    length and the middle line line up as well), only the freshly appended lines are filtered
 *    and mapped, and the rows still alive are reused as-is.
 * 3. The rendered rows are a [LogRows] - a chunked immutable list that appends and evicts
 *    without copying the rows that stay, and that reports the change it applied so the adapter
 *    moves only the delta instead of copying the whole window.
 *
 * The incremental path is deliberately conservative: anything that could make a reused row wrong
 * (a different query/filter/level/format/selection, a cleared or reordered buffer) falls back to
 * a full mapping. Its only fast path is the one the shape of the buffer guarantees, so a wrong
 * reuse cannot slip through - the worst case is doing exactly the work of the old full pass.
 */
internal class LogsViewStateMapper @Inject constructor(
    private val dateTimeFormatter: DateTimeFormatter,
) : ViewStateMapper<LogsState, LogsViewState> {

    private class CacheEntry(val signature: Int, val item: LogLineItem)

    /**
     * The filter/query/level predicate, compiled once per change instead of once per pass.
     *
     * Compiling the matcher means walking every user filter and resolving its (cached) regex - not
     * huge, but it ran on every refresh tick for every appended line batch.
     */
    private class Visibility(
        val filters: List<UserFilter>,
        val query: String?,
        val caseSensitive: Boolean,
        val searchMode: LogSearchMode,
        val levels: Set<LogLevel>,
        val crashOnly: Boolean,
        val secretsOnly: Boolean,
        private val matcher: LogFilterMatcher,
    ) {
        /** Regex compiled once per visibility change; null when the pattern is invalid. */
        private val queryRegex: Regex? = run {
            val pattern = query

            // A user-typed pattern runs against every buffered line on every tick. Refuse to
            // compile exponential shapes (they fall back to the literal search below) and cap
            // the length; an unused regex cannot be interrupted by cancelling the coroutine.
            if (pattern != null && searchMode == LogSearchMode.REGEX && !isExpensiveRegex(pattern)) {
                runCatching {
                    Regex(pattern, if (caseSensitive) emptySet() else setOf(RegexOption.IGNORE_CASE))
                }.getOrNull()
            } else {
                null
            }
        }

        fun isFor(state: LogsState): Boolean =
            (filters === state.filters || filters == state.filters) &&
                query == state.query &&
                caseSensitive == state.caseSensitive &&
                searchMode == state.searchMode &&
                crashOnly == state.crashOnly &&
                secretsOnly == state.secretsOnly &&
                (levels === state.levelFilters || levels == state.levelFilters)

        fun matches(logLine: LogLine): Boolean {
            // Level filtering used to happen in the fragment, which rebuilt the whole visible
            // list (an O(n) copy plus a 10k-iteration loop) on every tick whenever a level chip
            // was active. Letting the incremental pass know about it costs one comparison per
            // appended line and removes that pass entirely.
            if (levels.isNotEmpty() && logLine.level !in levels) return false

            if (crashOnly && !LogCrashFocus.matches(logLine)) return false

            if (secretsOnly && !LogSecretFocus.matches(logLine)) return false

            if (!matcher.matches(logLine)) return false

            if (query == null) return true

            val matched = when (searchMode) {
                LogSearchMode.REGEX -> {
                    val regex = queryRegex
                        // An invalid pattern falls back to a literal search instead of
                        // silently showing nothing
                        ?: return logLine.tag.contains(query, ignoreCase = !caseSensitive) ||
                            logLine.content.contains(query, ignoreCase = !caseSensitive)
                    // Bound the text handed to the engine: a single merged dump line can be
                    // tens of KB and backtracking cost grows with the input length
                    regex.containsMatchIn(logLine.tag.take(MAX_REGEX_TEXT_CHARS)) ||
                        regex.containsMatchIn(logLine.content.take(MAX_REGEX_TEXT_CHARS))
                }

                else -> {
                    val ignoreCase = !caseSensitive
                    logLine.tag.contains(query, ignoreCase = ignoreCase) ||
                        logLine.content.contains(query, ignoreCase = ignoreCase)
                }
            }

            return if (searchMode == LogSearchMode.INVERT) !matched else matched
        }

        companion object {
            /** Text above this length is only matched on its prefix by user regexes. */
            private const val MAX_REGEX_TEXT_CHARS = 8 * 1024

            fun create(state: LogsState) = Visibility(
                filters = state.filters,
                query = state.query,
                caseSensitive = state.caseSensitive,
                searchMode = state.searchMode,
                levels = state.levelFilters,
                crashOnly = state.crashOnly,
                secretsOnly = state.secretsOnly,
                matcher = state.filters.compileMatcher(),
            )
        }
    }

    /**
     * Everything the previous pass was built from, so the next pass can extend it.
     *
     * The input list is kept as a reference on purpose: the overlap check compares the lines at
     * its ends (and in the middle) with the lines found in the new snapshot *by identity*. Two
     * lines that merely share an id but are different objects (ids restart at 0 after "clear
     * logs" + "restart logging") therefore never pass, which is what keeps stale text out of
     * the list.
     */
    private class Snapshot(
        val input: List<LogLine>,
        val visibility: Visibility,
        val showLogValues: ShowLogValues,
        val textSize: Int,
        val logsExpanded: Boolean,
        val selectedIds: Set<Long>,
        val selectAllRange: LongRange?,
        val expandedOverrides: Map<Long, Boolean>,
        val selectedCount: Int,
    ) {
        /** True when every row would format to the same text it did in the previous pass. */
        fun sameFormat(state: LogsState): Boolean =
            (showLogValues === state.showLogValues || showLogValues == state.showLogValues) &&
                textSize == state.textSize &&
                logsExpanded == state.logsExpanded
    }

    private val itemCache = ConcurrentHashMap<Long, CacheEntry>(512)

    private var visibility: Visibility? = null

    /**
     * The rows handed to the adapter. Replaced (never mutated) by every pass, which is what lets
     * the mapper run off the main thread while the adapter reads them on it.
     */
    private var rows: LogRows = LogRows.empty()

    @Volatile
    private var last: Snapshot? = null

    @Synchronized
    override fun map(state: LogsState): LogsViewState {
        val input = state.logs
        val prev = last
        val currentVisibility = visibilityFor(state)

        // Selection and expansion live per row, so a change to them invalidates every reused item
        // even though the buffers are unchanged. They are user-driven and rare; a full pass is
        // both correct and cheap in that case.
        val reusable = if (prev != null &&
            prev.visibility === currentVisibility &&
            prev.sameFormat(state) &&
            prev.selectedIds === state.selectedIds &&
            prev.selectAllRange == state.selectAllRange &&
            prev.expandedOverrides === state.expandedOverrides
        ) {
            prev
        } else {
            null
        }

        // The buffer hands out the very same snapshot instance when nothing was appended, so
        // this is the common idle tick: no work at all, and the adapter gets the same rows.
        if (reusable != null && reusable.input === input) {
            return viewState(state, rows, reusable.selectedCount)
        }

        var incremental = false
        var appendedFrom = 0
        var evictedRows = 0
        var replacedTailRow = false
        var selectedCount = 0

        if (reusable != null && reusable.input.isNotEmpty() && input.isNotEmpty() && rows.size > 0) {
            val previousInput = reusable.input
            val previousLast = previousInput.last()

            // Ids increase with time, so the previous tail can be located by binary search.
            val endIndex = indexOfId(input, previousLast.id)

            // A multi-line entry (a stack trace continuation) is appended by replacing the LAST
            // line with a new LogLine of the same id. The identity check below failed for that,
            // so every continuation line re-filtered and re-mapped the whole window - exactly
            // when the buffer is busiest (a crash trace).
            val tailReplaced = endIndex >= 0 &&
                endIndex == input.size - 1 &&
                input[endIndex] !== previousLast

            if (endIndex >= 0 && (input[endIndex] === previousLast || tailReplaced)) {
                // Lines evicted from the buffer's head are the ones before the new head's id.
                val keptFrom = firstIndexAtLeastId(previousInput, input[0].id)
                val previousTail = if (tailReplaced) previousInput.size - 1 else previousInput.size
                val overlap = previousTail - keptFrom
                // Number of old lines kept at the head of the new snapshot. When the tail was
                // replaced, previousLast is gone (previousTail already excludes it) and the
                // retained prefix ends right before it; otherwise the previous last line is
                // still there at endIndex, so the prefix covers endIndex + 1 lines. Without
                // the +1 the prefix length was always one short of `overlap` for plain
                // appends, so the incremental path never ran outside continuation lines.
                val retained = if (tailReplaced) endIndex else endIndex + 1
                val middle = retained ushr 1

                // The retained prefix has the same length and the head and middle lines are the
                // same objects as before: the slice cannot have been rebuilt, so the lines in
                // between are the same too.
                val samePrefix = if (retained <= 0) {
                    overlap == 0
                } else {
                    retained == overlap &&
                        input[0] === previousInput[keptFrom] &&
                        input[middle] === previousInput[keptFrom + middle]
                }

                if (samePrefix) {
                    // Rows whose line was evicted from the buffer leave the window as well
                    evictedRows = rows.firstIndexAtLeastId(input[0].id)
                    var removedSelected = rows.selectedCountBefore(evictedRows)

                    if (tailReplaced && rows.lastLineId() == previousLast.id) {
                        replacedTailRow = true
                        if (rows[rows.size - 1].selected) removedSelected++
                    }

                    selectedCount = reusable.selectedCount - removedSelected
                    appendedFrom = if (tailReplaced) endIndex else endIndex + 1
                    incremental = true
                }
            }
        }

        val lines = if (incremental) {
            if (appendedFrom < input.size) input.subList(appendedFrom, input.size) else emptyList()
        } else {
            input
        }

        val mapped = ArrayList<LogLineItem>(lines.size)
        // One hash for the whole pass: it was recomputed per line inside the cache signature
        val formatSignature = state.showLogValues.hashCode() * 31 + state.textSize

        for (line in lines) {
            if (!currentVisibility.matches(line)) continue

            val item = mapLine(line, state, formatSignature)

            mapped.add(item)

            if (item.selected) selectedCount++
        }

        rows = if (incremental) {
            var trimmed = if (evictedRows > 0) rows.removeHead(evictedRows) else rows

            if (replacedTailRow) trimmed = trimmed.removeTail(1)

            if (mapped.isEmpty()) trimmed else trimmed.append(mapped)
        } else {
            rows.replace(mapped)
        }

        // Once lines get evicted from the buffer their entries would stay behind forever (a
        // new line every few ms). Sweeping only when the cache has clearly outgrown the rows
        // keeps the hot path free of per-tick bookkeeping. Ids only increase inside a session,
        // so dropping everything below the first visible id is enough - and it allocates
        // nothing, unlike the old build-a-set-then-retainAll sweep that walked the whole cache.
        if (itemCache.size > rows.size + 1_024) {
            val oldestVisible = rows.firstLineId()

            if (oldestVisible < 0) {
                // Every line was cleared; nothing in the cache can be reused by the next session
                // anyway (ids restart from 0, and the signature includes the timestamp)
                itemCache.clear()
            } else {
                itemCache.keys.removeAll { it < oldestVisible }
                // Ids restart from 0 after a clear, leaving entries above the new head behind
                if (itemCache.size > rows.size + 1_024) itemCache.clear()
            }
        }

        last = Snapshot(
            input = input,
            visibility = currentVisibility,
            showLogValues = state.showLogValues,
            textSize = state.textSize,
            logsExpanded = state.logsExpanded,
            selectedIds = state.selectedIds,
            selectAllRange = state.selectAllRange,
            expandedOverrides = state.expandedOverrides,
            selectedCount = selectedCount,
        )

        return viewState(state, rows, selectedCount)
    }

    /** Formats one line, reusing the cached item when nothing it depends on changed. */
    private fun mapLine(line: LogLine, state: LogsState, formatSignature: Int): LogLineItem {
        val expanded = state.expandedOverrides.getOrElse(line.id) { state.logsExpanded }
        val selected = state.isSelected(line.id)

        // dateAndTime is part of the signature because line ids restart from 0 after
        // "clear logs" + "restart logging" (the buffer is empty, so the next session starts
        // at id 0). Without it a cached item for the *old* id 0 would be reused for a brand
        // new line and the list would show stale text under fresh rows.
        //
        // Selection is deliberately *not* part of the signature: it does not change the
        // rendered text, and "select all" flips it for every row at once - which used to
        // re-format every line (buildString per row) instead of copying a small item object.
        var signature = line.dateAndTime.hashCode() * 31 + formatSignature
        signature = signature * 31 + if (expanded) 1 else 0

        val cached = itemCache[line.id]

        if (cached != null && cached.signature == signature) {
            val item = cached.item

            return if (item.selected == selected) item else item.copy(selected = selected)
        }

        return line.toPresentationModel(
            displayText = line.formatOriginal(
                values = state.showLogValues,
                formatDate = dateTimeFormatter::formatDate,
                formatTime = dateTimeFormatter::formatTime,
            ),
            expanded = expanded,
            selected = selected,
            // Guards against a 0 saved by an older build: 0 sp renders invisible rows
            textSize = state.textSize.coerceIn(6, 40).toFloat(),
        ).also { item -> itemCache[line.id] = CacheEntry(signature, item) }
    }

    /** The compiled predicate for [state], reused while its inputs are unchanged. */
    private fun visibilityFor(state: LogsState): Visibility {
        val current = visibility

        if (current != null && current.isFor(state)) return current

        return Visibility.create(state).also { visibility = it }
    }

    private fun viewState(
        state: LogsState,
        logs: List<LogLineItem>,
        selectedCount: Int,
    ) = LogsViewState(
        logs = logs,
        logsChanged = state.logsChanged,
        paused = state.paused,
        query = state.query,
        searchMode = state.searchMode,
        levelFilters = state.levelFilters,
        crashOnly = state.crashOnly,
        secretsOnly = state.secretsOnly,
        keepScreenOn = state.keepScreenOn,
        filters = state.filters,
        // Count only selected lines that survived the current query/filters/levels. The toolbar
        // used to claim "N selected" while far fewer rows were highlighted, and copy/export
        // included lines the user could not see
        selecting = selectedCount > 0,
        selectedCount = selectedCount,
        resumeLoggingWithBottomTouch = state.resumeLoggingWithBottomTouch,
        listRevision = state.listRevision,
    )

    /** Lines are stored in time order, so their ids strictly increase inside one buffer. */
    private fun indexOfId(list: List<LogLine>, id: Long): Int {
        var low = 0
        var high = list.size - 1

        while (low <= high) {
            val middle = (low + high) ushr 1
            val middleId = list[middle].id

            when {
                middleId < id -> low = middle + 1
                middleId > id -> high = middle - 1
                else -> return middle
            }
        }

        return -1
    }

    /** First index whose id is at least [id]; [list].size when there is none. */
    private fun firstIndexAtLeastId(list: List<LogLine>, id: Long): Int {
        var low = 0
        var high = list.size

        while (low < high) {
            val middle = (low + high) ushr 1

            if (list[middle].id < id) low = middle + 1 else high = middle
        }

        return low
    }
}
