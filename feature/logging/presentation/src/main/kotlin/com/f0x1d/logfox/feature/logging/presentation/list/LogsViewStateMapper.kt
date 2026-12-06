package com.f0x1d.logfox.feature.logging.presentation.list

import com.f0x1d.logfox.core.tea.ViewStateMapper
import com.f0x1d.logfox.feature.datetime.api.DateTimeFormatter
import com.f0x1d.logfox.feature.filters.api.model.filterAndSearch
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
 * Items are therefore cached per log line id and reused until one of their real inputs changes
 * (shown values, text size, expanded state, selected state). The cache is a plain
 * [ConcurrentHashMap] because the view state flow can be collected from more than one place;
 * a miss simply re-formats a line, so a concurrent read can never produce wrong output.
 */
internal class LogsViewStateMapper @Inject constructor(
    private val dateTimeFormatter: DateTimeFormatter,
) : ViewStateMapper<LogsState, LogsViewState> {

    private class CacheEntry(val signature: Int, val item: LogLineItem)

    private val itemCache = ConcurrentHashMap<Long, CacheEntry>(512)

    override fun map(state: LogsState): LogsViewState {
        // Only the persistent filters and the search are applied here. The quick level row
        // is applied by the fragment right before submitting rows, so that toggling a level
        // off can always bring rows back: filtering them in the mapper threw them away from
        // the view state, and turning the level off again showed nothing.
        val filteredLogs = state.logs
            .filterAndSearch(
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

        val logs = ArrayList<LogLineItem>(filteredLogs.size)

        // Counted in the same pass that builds the rows: `any {}` + `count {}` walked the
        // whole filtered list twice more on every tick
        var selectedCount = 0

        for (line in filteredLogs) {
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
        // new line every few ms). Sweeping only when the cache has clearly outgrown the list
        // keeps the hot path free of per-tick bookkeeping.
        if (itemCache.size > filteredLogs.size + 1_024) {
            val alive = filteredLogs.mapTo(HashSet(filteredLogs.size)) { it.id }
            itemCache.keys.retainAll(alive)
        }

        return LogsViewState(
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
    }
}
