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
 * lines append at the tail, the oldest are evicted from the head, so the common update becomes
 * one range removal plus one range insertion with no diff pass at all.
 */
abstract class BaseIncrementalAdapter<T, D : ViewBinding> :
    RecyclerView.Adapter<BaseViewHolder<T, D>>(),
    ItemsProvider<T> {

    private val items = ArrayList<T>()

    /**
     * The exact list object handed over last time.
     *
     * The mapper returns the very same (immutable) row list while nothing changed, which makes an
     * idle refresh tick a reference comparison instead of a full copy of every row plus the
     * overlap scan below. Callers must pass immutable lists - view state lists are.
     */
    private var lastSubmitted: List<T>? = null

    final override val currentList: List<T> get() = items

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
        if (newItems === items || newItems === lastSubmitted) {
            commitCallback?.invoke()
            return
        }

        lastSubmitted = newItems

        try {
            sync(newItems)
        } catch (throwable: Throwable) {
            if (throwable is java.util.concurrent.CancellationException) throw throwable

            // A failed incremental step must never leave the adapter desynced from its rows:
            // fall back to a plain reset, which is always correct
            android.util.Log.w("LogFoxRows", "incremental row update failed, resetting", throwable)
            reset(newItems)
        }

        commitCallback?.invoke()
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

        // Apply the new rows in one go, then dispatch the change like DiffUtil does:
        // removals use the old coordinates, changes and insertions the new ones
        items.clear()
        items.addAll(newItems)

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
