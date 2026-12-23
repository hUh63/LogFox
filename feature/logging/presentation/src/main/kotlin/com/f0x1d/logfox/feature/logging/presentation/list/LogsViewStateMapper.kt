package com.f0x1d.logfox.feature.logging.presentation.list

import android.content.Context
import com.f0x1d.logfox.core.tea.ViewStateMapper
import com.f0x1d.logfox.feature.datetime.api.DateTimeFormatter
import com.f0x1d.logfox.feature.filters.api.model.CompiledLogQuery
import com.f0x1d.logfox.feature.filters.api.model.LogFilterMatcher
import com.f0x1d.logfox.feature.filters.api.model.UserFilter
import com.f0x1d.logfox.feature.filters.api.model.compileMatcher
import com.f0x1d.logfox.feature.logging.api.model.LogLevel
import com.f0x1d.logfox.feature.logging.api.model.LogLine
import com.f0x1d.logfox.feature.logging.api.model.ShowLogValues
import com.f0x1d.logfox.feature.logging.presentation.R
import com.f0x1d.logfox.feature.logging.presentation.list.model.LogLineItem
import com.f0x1d.logfox.feature.logging.presentation.list.model.LogRows
import com.f0x1d.logfox.feature.logging.presentation.list.model.toPresentationModel
import dagger.hilt.android.qualifiers.ApplicationContext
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
 * 4. Selection and expansion are per-row flags, not a property of the pass: when only they
 *    change (a checkbox tap, an expand/collapse) the filter chain does not run again at all -
 *    [LogRows.mapChanged] reuses every row and copies only the flags of the rows that changed.
 *    Before, ticking one checkbox re-filtered the whole buffer (every user filter plus the
 *    query regex) just to set one flag.
 *
 * The incremental path is deliberately conservative: anything that could make a reused row wrong
 * (a different query/filter/level/format, a cleared or reordered buffer) falls back to
 * a full mapping. Its only fast path is the one the shape of the buffer guarantees, so a wrong
 * reuse cannot slip through - the worst case is doing exactly the work of the old full pass.
 */
internal class LogsViewStateMapper @Inject constructor(
    private val dateTimeFormatter: DateTimeFormatter,
    @ApplicationContext context: Context,
) : ViewStateMapper<LogsState, LogsViewState> {

    /**
     * Resolved once: formatting a line asked for both formatters through a method reference,
     * i.e. two small allocations per line on the mapping thread.
     */
    private val formatDate: (Long) -> String = dateTimeFormatter::formatDate
    private val formatTime: (Long) -> String = dateTimeFormatter::formatTime

    /** Background of a search hit inside a log row (theme independent, see colors.xml). */
    private val highlightColor: Int = context.getColor(R.color.log_search_highlight)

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
        val quickTag: String?,
        val quickPid: Int?,
        val quickPackage: String?,
        private val matcher: LogFilterMatcher,
    ) {
        /**
         * The query, compiled once per visibility change.
         *
         * [CompiledLogQuery] is the shared implementation the reducer uses as well: a
         * user-typed pattern runs against every buffered line on every tick, so exponential
         * shapes are refused (they fall back to the literal search) and the matched text is
         * capped - an unused regex cannot be interrupted by cancelling the coroutine.
         */
        private val compiledQuery: CompiledLogQuery = CompiledLogQuery.of(
            mode = searchMode,
            query = query,
            caseSensitive = caseSensitive,
        )

        fun isFor(state: LogsState): Boolean =
            (filters === state.filters || filters == state.filters) &&
                query == state.query &&
                caseSensitive == state.caseSensitive &&
                searchMode == state.searchMode &&
                crashOnly == state.crashOnly &&
                secretsOnly == state.secretsOnly &&
                quickTag == state.quickTag &&
                quickPid == state.quickPid &&
                quickPackage == state.quickPackage &&
                (levels === state.levelFilters || levels == state.levelFilters)

        fun matches(logLine: LogLine): Boolean {
            // Level filtering used to happen in the fragment, which rebuilt the whole visible
            // list (an O(n) copy plus a 10k-iteration loop) on every tick whenever a level chip
            // was active. Letting the incremental pass know about it costs one comparison per
            // appended line and removes that pass entirely.
            if (levels.isNotEmpty() && logLine.level !in levels) return false

            if (crashOnly && !LogCrashFocus.matches(logLine)) return false

            if (secretsOnly && !LogSecretFocus.matches(logLine)) return false

            // The "only this tag / PID / package" quick filters set from a long press
            if (quickTag != null && logLine.tag != quickTag) return false

            if (quickPid != null && logLine.pid != quickPid.toString()) return false

            if (quickPackage != null && logLine.packageName != quickPackage) return false

            if (!matcher.matches(logLine)) return false

            return compiledQuery.matches(logLine)
        }

        /**
         * The rendered line with this visibility's query highlighted, or [displayText] itself
         * when there is nothing to mark.
         *
         * The offsets come from the layout [LogLine.formatOriginal] produces - the prefix parts
         * first, then the tag, then `": "` and the content - and are verified against the text
         * before anything is marked, so a change to that layout can only lose the highlight,
         * never put it on the wrong characters.
         */
        fun highlight(
            displayText: String,
            logLine: LogLine,
            values: ShowLogValues,
            color: Int,
        ): CharSequence {
            // Nothing to mark without a query, and an inverted hit means the query is *not*
            // there: both used to walk the line for nothing
            if (searchMode == LogSearchMode.INVERT || !compiledQuery.hasQuery) return displayText

            // displayText = prefix + tag + ": " + content, built by LogLine.formatOriginal
            val contentLength = if (values.content) logLine.content.length else 0
            val separatorLength =
                if (values.tag && values.content) TAG_CONTENT_SEPARATOR_LENGTH else 0
            val tagLength = if (values.tag) logLine.tag.length else 0

            val contentStart = if (values.content) {
                val start = displayText.length - contentLength

                if (start >= 0 &&
                    displayText.regionMatches(start, logLine.content, 0, contentLength)
                ) {
                    start
                } else {
                    -1
                }
            } else {
                -1
            }

            val tagStart = if (tagLength > 0) {
                val start = displayText.length - contentLength - separatorLength - tagLength

                if (start >= 0 && displayText.regionMatches(start, logLine.tag, 0, tagLength)) {
                    start
                } else {
                    -1
                }
            } else {
                -1
            }

            return compiledQuery.highlight(
                displayText = displayText,
                tag = logLine.tag,
                tagStart = tagStart,
                content = logLine.content,
                contentStart = contentStart,
                color = color,
            )
        }

        /**
         * Hash of the inputs that decide where a highlight goes.
         *
         * The item cache is keyed by line id and survives the pass, so a new query has to
         * produce a different item signature - otherwise the rows already cached would keep the
         * marks of the previous query (or none at all).
         */
        fun highlightSignature(): Int {
            val pattern = query ?: return 0

            if (pattern.isEmpty() || searchMode == LogSearchMode.INVERT) return 0

            return (pattern.hashCode() * 31 + if (caseSensitive) 1 else 0) * 31 +
                searchMode.hashCode()
        }

        companion object {
            fun create(state: LogsState) = Visibility(
                filters = state.filters,
                query = state.query,
                caseSensitive = state.caseSensitive,
                searchMode = state.searchMode,
                levels = state.levelFilters,
                crashOnly = state.crashOnly,
                secretsOnly = state.secretsOnly,
                quickTag = state.quickTag,
                quickPid = state.quickPid,
                quickPackage = state.quickPackage,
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
        val formatSignature = signatureOf(state, currentVisibility)

        // Everything that decides which rows are shown and how they are rendered. Selection and
        // expansion are per-row flags and are *not* part of this: a change to them is applied by
        // the cheap per-row pass below (LogRows.mapChanged) instead of re-running the whole
        // filter chain (every user filter plus the query regex) over the buffer for one tap.
        val base = if (prev != null &&
            prev.visibility === currentVisibility &&
            prev.sameFormat(state)
        ) {
            prev
        } else {
            null
        }

        val sameSelection = base != null &&
            base.selectedIds === state.selectedIds &&
            base.selectAllRange == state.selectAllRange &&
            base.expandedOverrides === state.expandedOverrides

        // The buffer hands out the very same snapshot instance when nothing was appended, so
        // this is the common idle tick: no work at all, and the adapter gets the same rows.
        if (base != null && sameSelection && base.input === input) {
            return viewState(state, rows, base.selectedCount)
        }

        // Idle buffer and only the selection/expansion changed: nothing has to be filtered or
        // re-formatted, every row is reused and only the flags of the affected rows are rewritten.
        // This is what a checkbox tap or a row expand/collapse is.
        if (base != null && base.input === input) {
            rows = rows.mapChanged(selectionTransform(state))

            val count = rows.selectedCount()

            last = snapshot(state, input, currentVisibility, count)

            return viewState(state, rows, count)
        }

        var incremental = false
        var appendedFrom = 0
        var evictedRows = 0
        var replacedTailRow = false
        var selectedCount = 0

        // A filter that matches nothing leaves `rows` empty, and requiring a non-empty window here
        // is what made every tick of that state fall back to a full pass: mapping the whole buffer
        // again just to find out that all of it is still hidden. Nothing below needs rows to be
        // non-empty (an empty [LogRows] answers firstIndexAtLeastId with 0, lastLineId with -1 and
        // its removeHead/removeTail/append with a no-op or a plain append), so the incremental
        // path covers that state as well.
        if (base != null && base.input.isNotEmpty() && input.isNotEmpty()) {
            val previousInput = base.input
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

                    // An empty window has no tail row to replace (lastLineId() is -1 there)
                    if (tailReplaced && rows.size > 0 && rows.lastLineId() == previousLast.id) {
                        replacedTailRow = true
                        if (rows[rows.size - 1].selected) removedSelected++
                    }

                    selectedCount = base.selectedCount - removedSelected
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

        for (line in lines) {
            if (!currentVisibility.matches(line)) continue

            val item = mapLine(line, state, currentVisibility, formatSignature)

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

        // The rows kept from the previous pass still carry the selection/expansion of the state
        // they were mapped with, so when that changed while lines were arriving the flags of the
        // affected rows are rewritten here - without touching the text or the filter chain.
        if (incremental && !sameSelection) {
            rows = rows.mapChanged(selectionTransform(state))
            selectedCount = rows.selectedCount()
        }

        // Once lines get evicted from the buffer their entries would stay behind forever (a
        // new line every few ms). Sweeping only when the cache has clearly outgrown the *buffer*
        // keeps the hot path free of per-tick bookkeeping. It has to be the buffer size, not the
        // number of rendered rows: with a query that hides almost everything the rows stay at a
        // handful while the cache fills up with an entry per buffered line, and comparing against
        // the rows cleared the whole cache on every tick.
        //
        // Ids only increase inside a session, so dropping everything below the first visible id is
        // enough - and it allocates nothing, unlike the old build-a-set-then-retainAll sweep that
        // walked the whole cache.
        val cacheLimit = input.size + CACHE_SLACK

        if (itemCache.size > cacheLimit) {
            val oldestVisible = rows.firstLineId()

            if (oldestVisible < 0) {
                // Nothing is rendered, so nothing can be reused by the next pass either; ids
                // restart from 0 after a clear, and the signature includes the timestamp
                itemCache.clear()
            } else {
                itemCache.keys.removeAll { it < oldestVisible }
                // Ids restart from 0 after a clear, leaving entries above the new head behind
                if (itemCache.size > cacheLimit) itemCache.clear()
            }
        }

        last = snapshot(state, input, currentVisibility, selectedCount)

        return viewState(state, rows, selectedCount)
    }

    /** The state the next pass compares itself against. */
    private fun snapshot(
        state: LogsState,
        input: List<LogLine>,
        visibility: Visibility,
        selectedCount: Int,
    ) = Snapshot(
        input = input,
        visibility = visibility,
        showLogValues = state.showLogValues,
        textSize = state.textSize,
        logsExpanded = state.logsExpanded,
        selectedIds = state.selectedIds,
        selectAllRange = state.selectAllRange,
        expandedOverrides = state.expandedOverrides,
        selectedCount = selectedCount,
    )

    /**
     * The per-row pass a selection/expansion change is: every row is reused, only the flags of
     * the rows the user touched are rewritten. No filtering, no formatting, no regex.
     */
    private fun selectionTransform(state: LogsState): (LogLineItem) -> LogLineItem? = { item ->
        val selected = state.isSelected(item.logLineId)
        val expanded = state.expandedOverrides.getOrElse(item.logLineId) { state.logsExpanded }

        if (item.selected == selected && item.expanded == expanded) {
            null
        } else {
            item.copy(selected = selected, expanded = expanded)
        }
    }

    /**
     * One hash for the whole pass: it was recomputed per line inside the cache signature.
     *
     * The visibility's highlight signature is part of it because a cached item carries the
     * highlight of the query it was mapped with (see [mapLine]).
     */
    private fun signatureOf(state: LogsState, visibility: Visibility): Int {
        val values = state.showLogValues.hashCode() * 31 + state.textSize
        val highlight = visibility.highlightSignature()

        return if (highlight == 0) values else values * 31 + highlight
    }

    /** Formats one line, reusing the cached item when nothing it depends on changed. */
    private fun mapLine(
        line: LogLine,
        state: LogsState,
        visibility: Visibility,
        formatSignature: Int,
    ): LogLineItem {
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
        //
        // The same goes for the expanded state: expanding a line only changes the `maxLines` the
        // holder applies (see LogViewHolder.bindTo), not the text - it was in the signature, so
        // one tap re-formatted the line and re-ran the query highlight for nothing. It is copied
        // into the cached item below instead.
        val signature = line.dateAndTime.hashCode() * 31 + formatSignature

        val cached = itemCache[line.id]

        if (cached != null && cached.signature == signature) {
            val item = cached.item

            return if (item.selected == selected && item.expanded == expanded) {
                item
            } else {
                item.copy(selected = selected, expanded = expanded)
            }
        }

        val values = state.showLogValues
        val formatted = line.formatOriginal(
            values = values,
            formatDate = formatDate,
            formatTime = formatTime,
        )

        return line.toPresentationModel(
            // The current query is marked in the rendered text, with the very same matcher that
            // decided the row is a hit (see CompiledLogQuery.highlight). Without a query this is
            // the plain string and no Spannable is created at all.
            displayText = visibility.highlight(formatted, line, values, highlightColor),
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
        paused = state.paused,
        query = state.query,
        searchMode = state.searchMode,
        levelFilters = state.levelFilters,
        crashOnly = state.crashOnly,
        secretsOnly = state.secretsOnly,
        keepScreenOn = state.keepScreenOn,
        filters = state.filters,
        // Selection mode follows the *state*, not the number of visible selected rows: a
        // selection that the active query/level filter hides completely still exists, and
        // reporting "not selecting" hid the bar (and dropped the back-press callback that
        // clears it) while "copy selected" and the next row tap still acted on it
        selecting = state.hasSelection(),
        // Count only selected lines that survived the current query/filters/levels. The toolbar
        // used to claim "N selected" while far fewer rows were highlighted, and copy/export
        // included lines the user could not see
        selectedCount = selectedCount,
        resumeLoggingWithBottomTouch = state.resumeLoggingWithBottomTouch,
        // Part of the mapped state on purpose: with every appended line filtered out the rows do
        // not change at all, so without it `stateIn` considered the view state unchanged and the
        // "N new lines" chip was never updated again
        appendedTotal = state.appendedTotal,
        sessionGeneration = state.sessionGeneration,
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

/**
 * The `": "` [LogLine.formatOriginal] puts between the tag and the content of a rendered line.
 * Needed to project a match inside the tag onto the rendered text (see `Visibility.highlight`).
 */
private const val TAG_CONTENT_SEPARATOR_LENGTH = 2

/** Entries the item cache may hold on top of the buffered lines before it is swept. */
private const val CACHE_SLACK = 1_024
