package com.f0x1d.logfox.feature.logging.presentation.list

import android.content.Context
import android.util.LongSparseArray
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

    /**
     * Inputs that decide the rendered text of a line, shared by every line of one pass.
     *
     * Compared by value (`==`), never by a rolled-up hash: two different queries such as "Aa"
     * and "BB" have the same 32-bit hash, so a hash signature left the old highlights on the
     * cached row. The canonical highlight fields collapse the no-highlight cases (null, empty
     * or inverted query) into one key so switching between them still reuses cached items.
     */
    private data class FormatKey(
        val showLogValues: ShowLogValues,
        val query: String?,
        val caseSensitive: Boolean,
        val searchMode: LogSearchMode,
        /**
         * Date/time format + zone + locale the formatted text was produced with. Without it a
         * format change in the settings left every cached row (all rows on screen) rendered in
         * the old format until it was evicted from the buffer.
         */
        val dateTimeFormat: String,
    )

    private class CacheEntry(val line: LogLine, val format: FormatKey, val item: LogLineItem)

    /**
     * The base formatted text of a line, independent of the query.
     *
     * [FormatKey] carries the query (the highlighted text depends on it), so typing in the
     * search box missed the item cache for *every* buffered line and re-ran `formatOriginal` -
     * two ICU `SimpleDateFormat` calls per row - for the whole buffer on every keystroke. The
     * base text only depends on the shown values and the date/time format, so it lives in its
     * own cache and survives query, mode and case toggles.
     */
    private class TextEntry(
        val line: LogLine,
        val values: ShowLogValues,
        val dateTimeFormat: String,
        val text: String,
    )

    /** Formatted base text per line id; bounded and pruned together with [itemCache]. */
    private val textCache = LongSparseArray<TextEntry>(512)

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
        val secretsOnly: Boolean,
        val quickTag: String?,
        val quickPid: Int?,
        val quickPackage: String?,
        private val matcher: LogFilterMatcher,
    ) {
        /** Resolved once instead of calling `quickPid.toString()` for every buffered line. */
        val quickPidText: String? = quickPid?.toString()

        /**
         * Canonical highlight inputs for [FormatKey]: when nothing is highlighted (no query,
         * empty query or inverted mode) every such state shares one key.
         */
        val highlightQuery: String? =
            if (searchMode == LogSearchMode.INVERT || query.isNullOrEmpty()) null else query
        val highlightCaseSensitive: Boolean = highlightQuery != null && caseSensitive
        val highlightSearchMode: LogSearchMode =
            if (highlightQuery == null) LogSearchMode.INVERT else searchMode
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
                secretsOnly == state.secretsOnly &&
                quickTag == state.quickTag &&
                quickPid == state.quickPid &&
                quickPackage == state.quickPackage &&
                (levels === state.levelFilters || levels == state.levelFilters)

        fun matches(logLine: LogLine): Boolean =
            matchesBatched(logLine, VERDICT_UNKNOWN, VERDICT_UNKNOWN, VERDICT_UNKNOWN)

        /**
         * [matches] with the batch verdicts already computed for this row: [queryVerdict] and
         * [secretVerdict] are `1` (matched), `0` (rejected) or `-1` (unknown, evaluate here).
         *
         * The checks run in the same cheap-to-expensive order as before; a batched verdict
         * replaces exactly the work it covers, so a row answered by the batch scan never enters
         * the per-line regex path.
         */
        fun matchesBatched(
            logLine: LogLine,
            filterVerdict: Int,
            queryVerdict: Int,
            secretVerdict: Int,
        ): Boolean {
            // Cheap exact-value quick filters come first: a "only this tag / PID / package"
            // gesture rejects almost the entire buffer before any regex is touched.
            if (quickTag != null && logLine.tag != quickTag) return false

            if (quickPidText != null && logLine.pid != quickPidText) return false

            if (quickPackage != null && logLine.packageName != quickPackage) return false

            // Level membership is a cheap set lookup, so it precedes the regex predicates too.
            // The level set is exact (empty = nothing selected, not "everything")
            if (logLine.level !in levels) return false

            // secretsOnly runs up to four regexes; user filters and the query are last.

            if (secretsOnly) {
                val secretMatched = when (secretVerdict) {
                    VERDICT_MATCHED -> true
                    VERDICT_REJECTED -> false
                    else -> LogSecretFocus.matches(logLine)
                }

                if (!secretMatched) return false
            }

            val filterMatched = when (filterVerdict) {
                VERDICT_MATCHED -> true
                VERDICT_REJECTED -> false
                else -> matcher.matches(logLine)
            }

            if (!filterMatched) return false

            return when (queryVerdict) {
                VERDICT_MATCHED -> true
                VERDICT_REJECTED -> false
                else -> compiledQuery.matches(logLine)
            }
        }

        /**
         * Batch verdicts of the user filter chain for [lines], or null when not batched.
         *
         * The same batch engine the reducer already uses: a regex user filter used to cost two
         * JNI round trips per line per field on every full pass (per keystroke, per filter
         * change), while one joined native scan per 4096-line chunk answers the whole chunk.
         */
        fun batchFilterMatches(lines: List<LogLine>): ByteArray? = matcher.batchMatches(lines)

        /** Batch verdicts of the query predicate for [lines], or null when not batched. */
        fun batchQueryMatches(lines: List<LogLine>): ByteArray? = compiledQuery.batchMatches(lines)

        /** Batch verdicts of the secrets-only predicate for [lines], or null when not batched. */
        fun batchSecretMatches(lines: List<LogLine>): ByteArray? =
            if (secretsOnly) LogSecretFocus.batchMatches(lines) else null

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

        companion object {
            const val VERDICT_MATCHED = 1
            const val VERDICT_REJECTED = 0
            const val VERDICT_UNKNOWN = -1

            fun create(state: LogsState) = Visibility(
                filters = state.filters,
                query = state.query,
                caseSensitive = state.caseSensitive,
                searchMode = state.searchMode,
                levels = state.levelFilters,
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
        val formatKey: FormatKey,
        val textSize: Int,
        val logsExpanded: Boolean,
        val selectedIds: Set<Long>,
        val selectAllRange: LongRange?,
        val expandedOverrides: Map<Long, Boolean>,
        val selectedCount: Int,
    ) {
        /**
         * True when every row would format to the same text it did in the previous pass.
         *
         * The whole [FormatKey] is compared, not only `showLogValues`: the key also carries the
         * highlight inputs (query / case / mode), and relying on the visibility identity to
         * change whenever those change is an implicit contract - a future value-equal
         * visibility cache would silently keep stale highlights. `textSize` and `logsExpanded`
         * are deliberately not part of this: neither affects `displayText`, only the
         * `textSize` / `expanded` fields of [LogLineItem], and changing them goes through the
         * per-row flag pass.
         */
        fun sameFormat(formatKey: FormatKey): Boolean = this.formatKey == formatKey
    }

    /**
     * Formatted rows by log line id. A primitive-keyed array map: every lookup of the old
     * `ConcurrentHashMap<Long, CacheEntry>` boxed the id (ten thousand boxes per full pass, the
     * exact cost the pass was optimised to avoid elsewhere), and the map is only ever touched
     * inside `@Synchronized map`, so the concurrent variant was not needed either.
     */
    private val itemCache = LongSparseArray<CacheEntry>(512)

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

        // Everything that decides which rows are shown and how their text is rendered. Per-row
        // flags (selection, expansion, text size) are *not* part of this: a change to them is
        // applied by the cheap per-row pass below (LogRows.mapChanged) instead of re-running the
        // whole filter chain or re-formatting any line.
        // Computed once: it is both the comparison key for `base` and the key the pass uses
        val nextFormatKey = if (prev != null && prev.visibility === currentVisibility) {
            formatKeyOf(state, currentVisibility)
        } else {
            null
        }

        val base = if (prev != null && nextFormatKey != null && prev.sameFormat(nextFormatKey)) {
            prev
        } else {
            null
        }

        val formatKey = nextFormatKey ?: formatKeyOf(state, currentVisibility)

        val sameSelection = base != null &&
            base.selectedIds === state.selectedIds &&
            base.selectAllRange == state.selectAllRange &&
            base.expandedOverrides === state.expandedOverrides
        val sameFlags = base != null && sameSelection &&
            base.textSize == state.textSize &&
            base.logsExpanded == state.logsExpanded

        // The buffer hands out the very same snapshot instance when nothing was appended, so
        // this is the common idle tick: no work at all, and the adapter gets the same rows.
        if (base != null && sameFlags && base.input === input) {
            return viewState(state, rows, base.selectedCount)
        }

        // Idle buffer and only the per-row flags changed (a checkbox tap, an expand/collapse or a
        // text-size change): nothing has to be filtered or re-formatted, every cached
        // displayText instance is reused, and the selected count is accumulated inside the same
        // traversal that rewrites the flags - no extra selectedCount() pass.
        if (base != null && base.input === input) {
            var count = 0
            rows = rows.mapChanged(flagsTransform(state) { if (it) count++ })

            last = snapshot(state, input, currentVisibility, formatKey, count)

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
        // its applyDelta with a plain append), so the incremental path covers that state as well.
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
                    // Rows whose line was evicted from the buffer leave the window as well.
                    evictedRows = rows.firstIndexAtLeastId(input[0].id)

                    // An empty window has no tail row to replace (lastLineId() is -1 there)
                    if (tailReplaced && rows.size > 0 && rows.lastLineId() == previousLast.id) {
                        replacedTailRow = true
                    }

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

        // The post-pass sweep is too late: a full pass over 100k lines inserted all 100k cache
        // entries (plus CacheEntry/CHM nodes) and then deleted 96% of them. Only the newest
        // CACHE_MAX_ENTRIES rows can survive the sweep, so do not allocate entries for older ids
        // in the first place. On an incremental tick the new lines are at the tail and all pass.
        val cacheFloor = if (input.size > CACHE_MAX_ENTRIES) {
            input[input.size - CACHE_MAX_ENTRIES].id
        } else {
            Long.MIN_VALUE
        }

        // On an incremental tick whose flags also change, flagsTransform below walks the final
        // window once and counts all selected rows; everywhere else the count is accumulated
        // right here (kept rows by applyDelta's onKept, new rows in this loop).
        val countMappedHere = sameFlags || !incremental

        // Regex query and secrets-only verdicts computed per chunk in one native call each
        // instead of one (two, for regex) JNI round trips per line; null keeps the per-line path
        val filterBatch = currentVisibility.batchFilterMatches(lines)
        val queryBatch = currentVisibility.batchQueryMatches(lines)
        val secretBatch = currentVisibility.batchSecretMatches(lines)

        for (index in lines.indices) {
            val line = lines[index]

            val filterVerdict = filterBatch?.get(index)?.toInt() ?: Visibility.VERDICT_UNKNOWN
            val queryVerdict = queryBatch?.get(index)?.toInt() ?: Visibility.VERDICT_UNKNOWN
            val secretVerdict = secretBatch?.get(index)?.toInt() ?: Visibility.VERDICT_UNKNOWN

            if (!currentVisibility.matchesBatched(line, filterVerdict, queryVerdict, secretVerdict)) {
                continue
            }

            val item = mapLine(line, state, currentVisibility, formatKey, cacheFloor)

            mapped.add(item)

            if (countMappedHere && item.selected) selectedCount++
        }

        rows = if (incremental) {
            // One revision for the whole net change (head eviction, optional tail replacement,
            // tail append). The old chain of removeHead -> removeTail -> append produced up to
            // three intermediate revisions per tick, so the adapter saw a gap and ran
            // rebindChangedRows over the entire window on the main thread every tick.
            //
            // When the flags also changed, kept rows need a content rebind; that step is emitted
            // as a second revision so applyDelta's structural change stays minimal and the
            // adapter's rebindChangedRows picks up the rewritten item instances.
            // Selection carried over from the previous frame is derived from the previous
            // count: only the evicted head rows and a replaced tail row leave the window, so
            // walking every kept row on every tick (tens of thousands of block lookups at 3 Hz)
            // just to recount what was already known is pure waste.
            if (sameFlags) {
                var carried = base?.selectedCount ?: 0

                val evicted = minOf(evictedRows, rows.size)
                for (index in 0 until evicted) {
                    if (rows[index].selected) carried--
                }

                if (replacedTailRow && rows.size > 0 && rows[rows.size - 1].selected) carried--

                selectedCount += carried
            }

            val delta = rows.applyDelta(
                removedHead = evictedRows,
                removedTail = if (replacedTailRow) 1 else 0,
                added = mapped,
                onKept = null,
            )

            if (sameFlags) {
                delta
            } else {
                selectedCount = 0
                delta.mapChanged(flagsTransform(state) { if (it) selectedCount++ })
            }
        } else {
            rows.replace(mapped)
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
        // The buffer's default display limit is unlimited, so `input.size + CACHE_SLACK` grew
        // with the session and the cache kept one formatted copy (displayText) of every line
        // ever mapped - roughly a second copy of the whole log text. The bound is capped now;
        // past it only the newest entries (the rows the user is looking at) are kept, which is
        // also what the incremental pass touches.
        val cacheLimit = minOf(input.size + CACHE_SLACK, CACHE_MAX_ENTRIES)

        // `>=`: the cache floor only ever inserts CACHE_MAX_ENTRIES entries, so with `>` this
        // sweep never ran in the steady state - the evicted-head entries stayed until the buffer
        // shrank (and then `dropBelow` removed them one by one with removeAt(0))
        if (itemCache.size() >= cacheLimit) {
            val oldestVisible = rows.firstLineId()

            if (oldestVisible < 0) {
                // Nothing is rendered, so nothing can be reused by the next pass either; ids
                // restart from 0 after a clear, and the cache key includes the timestamp
                itemCache.clear()
                textCache.clear()
            } else {
                // Keys are stored in ascending order, so the prefix below the cutoff is dropped
                // with removeAt(0) instead of building a key set and a predicate per entry
                dropBelow(oldestVisible)

                if (itemCache.size() > cacheLimit) {
                    // Ids strictly increase inside a buffer, so the newest `cacheLimit` rows are
                    // exactly the ones whose ids are at least the id at that position
                    if (rows.size > cacheLimit) {
                        val cutoff = rows[rows.size - cacheLimit].logLineId

                        dropBelow(cutoff)
                    }

                    // Ids restart from 0 after a clear, leaving entries above the new head behind
                    if (itemCache.size() > cacheLimit) {
                        itemCache.clear()
                        textCache.clear()
                    }
                }
            }
        }

        last = snapshot(state, input, currentVisibility, formatKey, selectedCount)

        return viewState(state, rows, selectedCount)
    }

    /** The state the next pass compares itself against. */
    private fun snapshot(
        state: LogsState,
        input: List<LogLine>,
        visibility: Visibility,
        formatKey: FormatKey,
        selectedCount: Int,
    ) = Snapshot(
        input = input,
        visibility = visibility,
        formatKey = formatKey,
        textSize = state.textSize,
        logsExpanded = state.logsExpanded,
        selectedIds = state.selectedIds,
        selectAllRange = state.selectAllRange,
        expandedOverrides = state.expandedOverrides,
        selectedCount = selectedCount,
    )

    /**
     * The per-row pass a selection/expansion/text-size change is: every row is reused, only the
     * flags of the rows the user touched are rewritten. No filtering, no formatting, no regex.
     *
     * Empty selection/override collections are short-circuited so a pass over 10k rows does not
     * box 20k `Long` keys into [Map.get] / [Set.contains] calls that can only answer false.
     */
    private fun flagsTransform(
        state: LogsState,
        onSelected: (Boolean) -> Unit,
    ): (LogLineItem) -> LogLineItem? {
        val textSize = textSizeOf(state)
        val selectAllRange = state.selectAllRange
        val hasSelectedIds = state.selectedIds.isNotEmpty()
        val overrides = state.expandedOverrides
        val hasOverrides = overrides.isNotEmpty()
        val globalExpanded = state.logsExpanded
        val selectedIds = state.selectedIds

        return { item ->
            val id = item.logLineId
            val selected = (selectAllRange != null && id in selectAllRange) ||
                (hasSelectedIds && id in selectedIds)
            val expanded = if (hasOverrides) overrides[id] ?: globalExpanded else globalExpanded

            onSelected(selected)

            if (item.selected == selected && item.expanded == expanded && item.textSize == textSize) {
                null
            } else {
                item.copy(selected = selected, expanded = expanded, textSize = textSize)
            }
        }
    }

    /** Guards against a 0 saved by an older build: 0 sp renders invisible rows. */
    private fun textSizeOf(state: LogsState): Float = state.textSize.coerceIn(6, 40).toFloat()

    private fun isSelected(state: LogsState, id: Long): Boolean {
        val range = state.selectAllRange

        return (range != null && id in range) ||
            (state.selectedIds.isNotEmpty() && id in state.selectedIds)
    }

    private fun expandedOf(state: LogsState, id: Long): Boolean {
        val overrides = state.expandedOverrides

        return if (overrides.isEmpty()) state.logsExpanded else overrides[id] ?: state.logsExpanded
    }

    /** One key for the whole pass, built only when the format inputs change. */
    private fun formatKeyOf(state: LogsState, visibility: Visibility): FormatKey = FormatKey(
        showLogValues = state.showLogValues,
        query = visibility.highlightQuery,
        caseSensitive = visibility.highlightCaseSensitive,
        searchMode = visibility.highlightSearchMode,
        dateTimeFormat = dateTimeFormatter.formatKey,
    )

    /** Drops every cached entry whose id is below [cutoff] (keys are kept in ascending order). */
    private fun dropBelow(cutoff: Long) {
        dropBelow(itemCache, cutoff)
        dropBelow(textCache, cutoff)
    }

    private fun <T> dropBelow(cache: LongSparseArray<T>, cutoff: Long) {
        while (cache.size() > 0 && cache.keyAt(0) < cutoff) {
            cache.removeAt(0)
        }
    }

    /** Formats one line, reusing the cached item when nothing it depends on changed. */
    private fun mapLine(
        line: LogLine,
        state: LogsState,
        visibility: Visibility,
        formatKey: FormatKey,
        cacheFloor: Long,
    ): LogLineItem {
        val expanded = expandedOf(state, line.id)
        val selected = isSelected(state, line.id)
        val textSize = textSizeOf(state)

        // The whole LogLine is part of the key: line ids restart from 0 after "clear logs" +
        // "restart logging", and even dateAndTime is not unique across sessions (or within one
        // millisecond), so an Int hash of a few fields could hand a fresh row stale text.
        // LogLine is a data class, so `==` short-circuits on identity for the common cache hit
        // and compares the real field values instead of a collision-prone hash.
        //
        // Selection, expansion and text size are deliberately *not* part of the key: none of
        // them changes the rendered text, and "select all" or a text-size change used to
        // re-format every line (buildString per row) instead of copying a small item object.
        // Identity + FormatKey instead of allocating a CacheKey and doing a deep data-class
        // comparison before every lookup. A cached entry for a different LogLine instance (e.g.
        // after a tail replacement) is simply re-formatted.
        val cached = itemCache.get(line.id)

        if (cached != null && cached.line === line && cached.format == formatKey) {
            val item = cached.item

            return if (item.selected == selected &&
                item.expanded == expanded &&
                item.textSize == textSize
            ) {
                item
            } else {
                // Write the re-flagged copy back: without it every subsequent hit on the same
                // row rebuilt another copy (a select-all + search pass allocated one item per
                // row again)
                val updated = item.copy(selected = selected, expanded = expanded, textSize = textSize)

                if (line.id >= cacheFloor) itemCache.put(line.id, CacheEntry(line, formatKey, updated))

                updated
            }
        }

        val values = state.showLogValues
        val cachedText = textCache.get(line.id)

        val formatted = if (cachedText != null &&
            cachedText.line === line &&
            cachedText.values == values &&
            cachedText.dateTimeFormat == formatKey.dateTimeFormat
        ) {
            cachedText.text
        } else {
            line.formatOriginal(
                values = values,
                formatDate = formatDate,
                formatTime = formatTime,
            ).also { text ->
                if (line.id >= cacheFloor) {
                    textCache.put(line.id, TextEntry(line, values, formatKey.dateTimeFormat, text))
                }
            }
        }

        return line.toPresentationModel(
            // The current query is marked in the rendered text, with the very same matcher that
            // decided the row is a hit (see CompiledLogQuery.highlight). Without a query this is
            // the plain string and no Spannable is created at all.
            displayText = visibility.highlight(formatted, line, values, highlightColor),
            expanded = expanded,
            selected = selected,
            textSize = textSize,
        ).also { item ->
            if (line.id >= cacheFloor) itemCache.put(line.id, CacheEntry(line, formatKey, item))
        }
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

/**
 * Hard cap on cached [LogLineItem]s (see the sweep in [LogsViewStateMapper.map]).
 *
 * Each cached item keeps the formatted text of its line alive, so 32k entries were tens of
 * megabytes of a second copy right next to the buffer. The incremental pass only ever needs
 * the newest rows (the ones the user is looking at), so a few thousand entries are enough to
 * keep the hot path free of formatting work without pinning the whole window in memory.
 */
private const val CACHE_MAX_ENTRIES = 4_096
