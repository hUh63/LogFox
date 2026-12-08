package com.f0x1d.logfox.feature.logging.presentation.list

import com.f0x1d.logfox.core.tea.ViewStateMapper
import com.f0x1d.logfox.feature.datetime.api.DateTimeFormatter
import com.f0x1d.logfox.feature.filters.api.model.UserFilter
import com.f0x1d.logfox.feature.filters.api.model.filterAndSearch
import com.f0x1d.logfox.feature.logging.api.model.LogLine
import com.f0x1d.logfox.feature.logging.api.model.ShowLogValues
import com.f0x1d.logfox.feature.logging.presentation.list.model.LogLineItem
import com.f0x1d.logfox.feature.logging.presentation.list.model.toPresentationModel
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject

/**
 * Maps the log state to what the list renders.
 *
 * Every tick used to rebuild the whole list: [LogLine.formatOriginal] (a new string per line,
 * plus one or two formatted dates) and a fresh [LogLineItem] for *every* buffered line. With a
 * 10k-row buffer and a 300 ms update interval that was ~33k strings and objects per second, and
 * with the buffer limit now scaling with the heap it would have been far worse - while the vast
 * majority of those items were identical to the ones from the previous tick.
 *
 * Two layers of reuse fix that:
 *
 * 1. Items are cached per log line id and reused until one of their real inputs changes (shown
 *    values, text size, expanded state, selected state). A cache miss simply re-formats a line,
 *    so a concurrent read can never produce wrong output.
 * 2. The pass itself is incremental. The buffer only appends at the tail and evicts from the
 *    head, so the previous snapshot is normally a *slice* of the new one - shifted by a few
 *    lines at most. When that slice can be proven identical (the tail line is found by id and is
 *    the same object, the head line, the length and the middle line line up as well), only the
 *    freshly appended lines are filtered and mapped, and the rows still alive are reused as-is.
 *
 * The second layer is deliberately conservative: anything that could make a reused row wrong
 * (a different query/filter, another text size, another selection or expansion, a cleared or
 * reordered buffer) makes the pass fall back to a full mapping. Its only fast path is the one
 * that the shape of the buffer guarantees, so a wrong reuse cannot slip through - the worst case
 * is doing exactly the work of the old full pass.
 */
internal class LogsViewStateMapper @Inject constructor(
    private val dateTimeFormatter: DateTimeFormatter,
) : ViewStateMapper<LogsState, LogsViewState> {

    private class CacheEntry(val signature: Int, val item: LogLineItem)

    private val itemCache = ConcurrentHashMap<Long, CacheEntry>(512)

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
        val filters: List<UserFilter>,
        val query: String?,
        val caseSensitive: Boolean,
        val showLogValues: ShowLogValues,
        val textSize: Int,
        val logsExpanded: Boolean,
        val selectedIds: Set<Long>,
        val expandedOverrides: Map<Long, Boolean>,
        val items: List<LogLineItem>,
        val selectedCount: Int,
    ) {
        /** True when the visible set of lines cannot have changed (same query and filters). */
        fun sameFilter(state: LogsState): Boolean =
            (filters === state.filters || filters == state.filters) &&
                query == state.query &&
                caseSensitive == state.caseSensitive

        /** True when every row would format to the same text it did in the previous pass. */
        fun sameFormat(state: LogsState): Boolean =
            (showLogValues === state.showLogValues || showLogValues == state.showLogValues) &&
                textSize == state.textSize &&
                logsExpanded == state.logsExpanded
    }

    @Volatile
    private var last: Snapshot? = null

    override fun map(state: LogsState): LogsViewState {
        val input = state.logs
        val prev = last

        // Selection and expansion live per row, so a change to them invalidates every reused item
        // even though the buffers are unchanged. They are user-driven and rare; a full pass is
        // both correct and cheap in that case.
        val reusable = if (prev != null &&
            prev.sameFilter(state) &&
            prev.sameFormat(state) &&
            prev.selectedIds === state.selectedIds &&
            prev.expandedOverrides === state.expandedOverrides
        ) {
            prev
        } else {
            null
        }

        // The buffer hands out the very same snapshot instance when nothing was appended, so
        // this is the common idle tick: no work at all, and the adapter gets an identical list.
        if (reusable != null && reusable.input === input) {
            return viewState(state, reusable.items, reusable.selectedCount)
        }

        // The part of the previous pass that is still inside the new snapshot, if any.
        var baseItems: List<LogLineItem>? = null
        var baseSelectedCount = 0
        var appendedFrom = 0

        if (reusable != null && reusable.input.isNotEmpty() && input.isNotEmpty()) {
            val previousInput = reusable.input

            // Ids increase with time, so the previous tail can be located by binary search.
            val endIndex = indexOfId(input, previousInput.last().id)
            if (endIndex >= 0 && input[endIndex] === previousInput.last()) {
                // Lines evicted from the buffer's head are the ones before the new head's id.
                val keptFrom = firstIndexAtLeastId(previousInput, input[0].id)
                val overlap = previousInput.size - keptFrom
                val middle = endIndex ushr 1

                // Same length, and the head and middle lines are the same objects as before:
                // the slice cannot have been rebuilt, so the lines in between are the same too.
                if (endIndex + 1 == overlap &&
                    input[0] === previousInput[keptFrom] &&
                    input[middle] === previousInput[keptFrom + middle]
                ) {
                    // Every filtered row before the surviving head has been evicted as well.
                    // Rows map one to one onto the filtered lines, so the row ids can be searched.
                    val firstAlive = firstIndexAtLeastItemId(reusable.items, input[0].id)
                    baseItems = reusable.items.subList(firstAlive, reusable.items.size)
                    baseSelectedCount = reusable.selectedCount - countSelected(reusable.items, firstAlive)
                    appendedFrom = endIndex + 1
                }
            }
        }

        // Only the lines appended since the previous pass are filtered and mapped. With no base
        // this is the whole buffer, i.e. the old full pass.
        val appendedLines = if (appendedFrom < input.size) input.subList(appendedFrom, input.size) else emptyList()
        val appendedFiltered = appendedLines.filterAndSearch(
            filters = state.filters,
            query = state.query,
            caseSensitive = state.caseSensitive,
        )

        // Everything that affects the *formatted* text, hashed once per pass instead of
        // being compared field by field for every row
        val formatSignature = state.showLogValues.hashCode() * 31 + state.textSize
        val expandedDefault = state.logsExpanded
        val selectedIds = state.selectedIds
        val overrides = state.expandedOverrides

        val totalFiltered = (baseItems?.size ?: 0) + appendedFiltered.size
        val logs = ArrayList<LogLineItem>(totalFiltered)
        if (baseItems != null) logs.addAll(baseItems)

        // Counted in the same pass that builds the rows: `any {}` + `count {}` walked the
        // whole filtered list twice more on every tick. Reused rows keep the count they had,
        // minus the ones that were evicted.
        var selectedCount = baseSelectedCount

        for (line in appendedFiltered) {
            val expanded = overrides.getOrElse(line.id) { expandedDefault }
            val selected = line.id in selectedIds

            if (selected) selectedCount++

            // dateAndTime is part of the signature because line ids restart from 0 after
            // "clear logs" + "restart logging" (the buffer is empty, so the next session starts
            // at id 0). Without it a cached item for the *old* id 0 would be reused for a brand
            // new line and the list would show stale text under fresh rows.
            var signature = line.dateAndTime.hashCode() * 31 + formatSignature
            signature = signature * 31 + if (expanded) 1 else 0
            signature = signature * 31 + if (selected) 1 else 0

            val cached = itemCache[line.id]
            val item = if (cached != null && cached.signature == signature) {
                cached.item
            } else {
                line.toPresentationModel(
                    displayText = line.formatOriginal(
                        values = state.showLogValues,
                        formatDate = dateTimeFormatter::formatDate,
                        formatTime = dateTimeFormatter::formatTime,
                    ),
                    expanded = expanded,
                    selected = selected,
                    // Guards against a 0 saved by an older build: 0 sp renders invisible rows
                    textSize = state.textSize.coerceIn(6, 40).toFloat(),
                ).also { itemCache[line.id] = CacheEntry(signature, it) }
            }

            logs.add(item)
        }

        // Once lines get evicted from the buffer their entries would stay behind forever (a
        // new line every few ms). Sweeping only when the cache has clearly outgrown the rows
        // keeps the hot path free of per-tick bookkeeping. Ids only increase inside a session,
        // so dropping everything below the first visible id is enough - and it allocates
        // nothing, unlike the old build-a-set-then-retainAll sweep that walked the whole cache.
        if (itemCache.size > logs.size + 1_024) {
            val oldestVisible = logs.firstOrNull()?.logLineId
            if (oldestVisible == null) {
                // Every line was cleared; nothing in the cache can be reused by the next session
                // anyway (ids restart from 0, and the signature includes the timestamp)
                itemCache.clear()
            } else {
                itemCache.keys.removeAll { it < oldestVisible }
                // Ids restart from 0 after a clear, leaving entries above the new head behind
                if (itemCache.size > logs.size + 1_024) itemCache.clear()
            }
        }

        last = Snapshot(
            input = input,
            filters = state.filters,
            query = state.query,
            caseSensitive = state.caseSensitive,
            showLogValues = state.showLogValues,
            textSize = state.textSize,
            logsExpanded = state.logsExpanded,
            selectedIds = selectedIds,
            expandedOverrides = overrides,
            items = logs,
            selectedCount = selectedCount,
        )

        return viewState(state, logs, selectedCount)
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
        levelFilters = state.levelFilters,
        filters = state.filters,
        // Count only selected lines that survived the current query/filters. The toolbar
        // used to claim "N selected" while far fewer rows were highlighted, and
        // copy/export included lines the user could not see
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

    /** Same as [firstIndexAtLeastId], over the rendered rows (which keep the line order). */
    private fun firstIndexAtLeastItemId(items: List<LogLineItem>, id: Long): Int {
        var low = 0
        var high = items.size
        while (low < high) {
            val middle = (low + high) ushr 1
            if (items[middle].logLineId < id) low = middle + 1 else high = middle
        }
        return low
    }

    private fun countSelected(items: List<LogLineItem>, end: Int): Int {
        var count = 0
        for (index in 0 until end) {
            if (items[index].selected) count++
        }
        return count
    }
}
