package com.f0x1d.logfox.core.recycler.adapter

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import androidx.viewbinding.ViewBinding
import com.f0x1d.logfox.core.recycler.viewholder.BaseViewHolder

/**
 * An adapter that owns its rows and diffs them itself instead of delegating to
 * [androidx.recyclerview.widget.ListAdapter]'s [androidx.recyclerview.widget.AsyncListDiffer].
 *
 * Why this exists: `AsyncListDiffer` computes the diff on a single background thread and drops
 * the result whenever a newer list was submitted in the meantime (`runGeneration`). A list that
 * is replaced every ~300 ms (the log list) and whose diff takes longer than that interval - which
 * starts happening as soon as the buffer holds a few thousand rows, because Myers is O(N * D) -
 * therefore never applies anything: every diff finishes after its generation was superseded, so
 * the rows stay frozen forever while the rest of the screen keeps updating. The user sees a log
 * list that stopped (and level buttons that do nothing) while the summary counters keep moving.
 *
 * Rows are assumed to be strictly ordered by [keyOf]. That is exactly what a log buffer is: new
 * lines append at the tail, the oldest are evicted from the head, so the common update is one
 * range removal plus one range insertion.
 *
 * When the submitted list implements [IncrementalRows] (the log list does) the change it reports
 * is applied directly, i.e. a tick that appends three rows moves three rows instead of copying the
 * whole window. Everything else falls back to comparing keys, which is what this adapter did
 * before and stays correct for arbitrary list shapes.
 */
abstract class BaseIncrementalAdapter<T, D : ViewBinding> :
    RecyclerView.Adapter<BaseViewHolder<T, D>>(),
    ItemsProvider<T> {

    /**
     * The rows, as a deque: evicting from the head and appending at the tail are O(1) and move
     * no other element, unlike `ArrayList.removeRange` (a memmove of the whole tail) or the
     * `clear() + addAll()` this adapter used to do on every tick.
     */
    private val items = ArrayDeque<T>()

    /** Stable [List] view of [items]; the same instance for the adapter's whole lifetime. */
    private val itemsView: List<T> = DequeListView(items)

    /** Revision of [IncrementalRows] currently applied, or -1 when rows came from a plain list. */
    private var lastRevision = -1L

    /** The exact list object handed over last time (used by the identity fast path). */
    private var lastSubmitted: List<T>? = null

    final override val currentList: List<T> get() = itemsView

    final override fun getItemCount(): Int = items.size

    abstract fun createHolder(
        layoutInflater: LayoutInflater,
        parent: ViewGroup,
    ): BaseViewHolder<T, D>

    /** Identity of a row: two items with the same key occupy the same slot. */
    protected abstract fun keyOf(item: T): Long

    /**
     * Reports rows whose *content* changed without changing position.
     *
     * The default rebinds them; an adapter with cheap payloads can narrow it down.
     */
    protected open fun onRowsChanged(start: Int, count: Int) {
        if (count > 0) notifyItemRangeChanged(start, count)
    }

    final override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = createHolder(
        layoutInflater = LayoutInflater.from(parent.context),
        parent = parent,
    )

    final override fun onBindViewHolder(holder: BaseViewHolder<T, D>, position: Int) =
        holder.bindTo(items[position])

    final override fun onViewRecycled(holder: BaseViewHolder<T, D>) = holder.recycle()

    final override fun onViewDetachedFromWindow(holder: BaseViewHolder<T, D>) = holder.detach()

    /**
     * Replaces the visible rows and reports the minimal structural change to RecyclerView.
     *
     * The common case (append at the tail, evict from the head) is one removal + one insertion.
     * Any other shape - level filter or query changed, logs cleared, a row reused in the middle -
     * falls back to a full reset, which is a one-off user action and needs no diff either.
     */
    fun submitList(newItems: List<T>, commitCallback: (() -> Unit)? = null) {
        if (newItems is IncrementalRows<*>) {
            @Suppress("UNCHECKED_CAST")
            val incremental = newItems as IncrementalRows<T>

            try {
                if (applyIncremental(incremental, newItems)) {
                    commitCallback?.invoke()
                    return
                }
            } catch (throwable: Throwable) {
                if (throwable is java.util.concurrent.CancellationException) throw throwable

                // A failed incremental step must never leave the adapter out of sync: fall
                // through to the full rebuild below, which is always correct
                android.util.Log.w("LogFoxRows", "incremental row update failed", throwable)
                lastRevision = -1L
                // The rows may have been half applied, so the list last submitted successfully
                // is no longer what this adapter holds: forget it instead of letting the
                // identity fast path below skip the rebuild
                lastSubmitted = null
            }
        }

        if (newItems === itemsView || newItems === lastSubmitted) {
            commitCallback?.invoke()
            return
        }

        lastSubmitted = newItems
        lastRevision = -1L

        try {
            sync(newItems)
        } catch (throwable: Throwable) {
            if (throwable is java.util.concurrent.CancellationException) throw throwable

            // A failed incremental step must never leave the adapter desynced from its rows:
            // fall back to a plain reset, which is always correct
            android.util.Log.w("LogFoxRows", "incremental row update failed, resetting", throwable)
            lastSubmitted = null
            reset(newItems)
        }

        if (newItems is IncrementalRows<*>) {
            @Suppress("UNCHECKED_CAST")
            lastRevision = (newItems as IncrementalRows<T>).revision
        }

        commitCallback?.invoke()
    }

    /**
     * Applies the change the rows report. Returns false when it cannot be trusted, in which case
     * the caller rebuilds from scratch.
     */
    private fun applyIncremental(rows: IncrementalRows<T>, source: List<T>): Boolean {
        // -1 means "this adapter does not know which revision it is holding" (first submit, a
        // plain list, or a step that failed): without a starting revision the change is unknown
        val change = if (lastRevision < 0) null else rows.changeSince(lastRevision)

        if (change == null) return false

        // The caller's window must match what the change describes - otherwise the rows are from
        // a different source (a rebuilt view, a filter change) and a rebuild is required.
        // `rows.size == source.size` used to be checked here as well: `source` *is* the rows, so
        // that comparison could never fail (and the rows interface and the list both answer with
        // the same size for the log window).
        val expected = items.size - change.removedHead - change.removedTail + change.insertedTail

        if (expected != rows.size) return false

        if (change.isEmpty) {
            // Nothing moved, but the rows themselves may have been rewritten in place: selection
            // and the expanded state are per-row flags that are applied by replacing the item
            // instance (see `LogRows.mapChanged`), so a reader that skips the rows here keeps
            // rendering the previous flags forever. Only the instances that differ are copied in
            // and reported; a tick that changed nothing at all walks the window with identity
            // comparisons and tells RecyclerView nothing.
            rebindChangedRows(rows)

            lastSubmitted = source
            lastRevision = rows.revision
            return true
        }

        // Notify as the rows are moved, each range in the coordinates of the dataset at that
        // moment - RecyclerView applies notifications in order, so they stay consistent
        if (change.removedTail > 0) {
            val start = items.size - change.removedTail

            repeat(change.removedTail) { items.removeLast() }
            notifyItemRangeRemoved(start, change.removedTail)
        }

        if (change.removedHead > 0) {
            repeat(change.removedHead) { items.removeFirst() }
            notifyItemRangeRemoved(0, change.removedHead)
        }

        if (change.insertedTail > 0) {
            val start = items.size

            for (index in start until start + change.insertedTail) items.addLast(rows[index])

            notifyItemRangeInserted(start, change.insertedTail)
        }

        // A change that is the merge of several revisions - the reader skipped one, which happens
        // whenever two states come in before this adapter is handed the newer one - cannot say
        // which rows were rewritten in place in the steps it collapsed: the appended and evicted
        // rows are described, a selection or an expansion that came with them is not. Those rows
        // are picked up here by comparing instances, which is one reference comparison per row and
        // only runs when the reader actually fell behind.
        if (rows.revision != lastRevision + 1) rebindChangedRows(rows)

        lastSubmitted = source
        lastRevision = rows.revision
        return true
    }

    /**
     * Copies in the rows whose instance differs from the one held and rebinds them.
     *
     * The window has to match [rows] element by element, which is what every caller above has
     * established before it gets here.
     */
    private fun rebindChangedRows(rows: IncrementalRows<T>) {
        var runStart = -1

        for (index in 0 until rows.size) {
            val row = rows[index]

            if (items[index] !== row) {
                if (runStart < 0) runStart = index

                items[index] = row
            } else if (runStart >= 0) {
                onRowsChanged(runStart, index - runStart)
                runStart = -1
            }
        }

        if (runStart >= 0) onRowsChanged(runStart, rows.size - runStart)
    }

    private fun sync(newItems: List<T>) {
        val oldSize = items.size

        if (newItems.isEmpty()) {
            if (oldSize == 0) return

            items.clear()
            notifyItemRangeRemoved(0, oldSize)
            return
        }

        if (oldSize == 0) {
            items.addAll(newItems)
            notifyItemRangeInserted(0, newItems.size)
            return
        }

        // The head may only move forward (eviction) and the tail only forward (appends).
        // Anything else is a different list, not the same list shifted.
        val newFirstKey = keyOf(newItems[0])
        val oldStart = lowerBound(newFirstKey)

        if (oldStart >= oldSize || keyOf(items[oldStart]) != newFirstKey) {
            reset(newItems)
            return
        }

        // Length of the run of identical keys shared by both lists
        var overlap = 0
        val maxOverlap = minOf(newItems.size, oldSize - oldStart)

        while (overlap < maxOverlap && keyOf(items[oldStart + overlap]) == keyOf(newItems[overlap])) {
            overlap++
        }

        // Every appended row must be newer than everything we are about to drop, otherwise the
        // new list reused an old row in the middle and a range move would produce duplicate slots
        if (overlap < newItems.size && keyOf(items[oldSize - 1]) >= keyOf(newItems[overlap])) {
            reset(newItems)
            return
        }

        val headRemoved = oldStart
        val tailRemoved = oldSize - oldStart - overlap
        val tailAdded = newItems.size - overlap

        // Which of the rows that survive actually changed content (selection, expansion, the
        // last line continuing, text size). Reused instances compare by identity and cost
        // nothing, so a normal tick usually reports nothing at all.
        val changed = ArrayList<IntArray>()
        var runStart = -1

        for (index in 0 until overlap) {
            if (items[oldStart + index] !== newItems[index]) {
                if (runStart < 0) runStart = index
            } else if (runStart >= 0) {
                changed.add(intArrayOf(runStart, index - runStart))
                runStart = -1
            }
        }

        if (runStart >= 0) changed.add(intArrayOf(runStart, overlap - runStart))

        if (headRemoved == 0 && tailRemoved == 0 && tailAdded == 0 && changed.isEmpty()) {
            // Same keys and the same instances: nothing to tell RecyclerView
            return
        }

        // Move the surviving and new rows into place. Only the delta is touched: rows that stay
        // in the list are not copied or re-added.
        repeat(tailRemoved) { items.removeLast() }

        repeat(headRemoved) { items.removeFirst() }

        for (index in overlap until newItems.size) items.addLast(newItems[index])

        for (range in changed) {
            for (offset in 0 until range[1]) {
                items[range[0] + offset] = newItems[range[0] + offset]
            }
        }

        if (tailRemoved > 0) notifyItemRangeRemoved(headRemoved + overlap, tailRemoved)
        if (headRemoved > 0) notifyItemRangeRemoved(0, headRemoved)

        for (range in changed) onRowsChanged(range[0], range[1])

        if (tailAdded > 0) notifyItemRangeInserted(overlap, tailAdded)
    }

    private fun reset(newItems: List<T>) {
        items.clear()
        items.addAll(newItems)

        // One-shot structural change (level filter, query, clear): a dataset change is safe and
        // only rebinds the visible rows, so it needs no diff
        notifyDataSetChanged()
    }

    /** Index of the first row whose key is >= [key], or the size when there is none. */
    private fun lowerBound(key: Long): Int {
        var low = 0
        var high = items.size

        while (low < high) {
            val middle = (low + high) ushr 1

            if (keyOf(items[middle]) < key) low = middle + 1 else high = middle
        }

        return low
    }
}

/** Read-only [List] over a [ArrayDeque]; index access is O(1) on both ends. */
private class DequeListView<T>(private val rows: ArrayDeque<T>) : AbstractList<T>(), RandomAccess {
    override val size: Int get() = rows.size

    override fun get(index: Int): T = rows[index]
}
