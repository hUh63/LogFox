package com.f0x1d.logfox.feature.logging.presentation.list.model

import com.f0x1d.logfox.core.recycler.adapter.IncrementalRows
import com.f0x1d.logfox.core.recycler.adapter.RowsChange

/**
 * The rendered rows, as an immutable append/evict window.
 *
 * The old mapper built a fresh `ArrayList` of every visible row on every refresh (and the adapter
 * then copied it again into its own array). With a 10k-row buffer and a ~300 ms refresh that is
 * ~2 x 80 KB of pure reference copying per tick, on the thread that also formats dates, and it
 * grows with the buffer size.
 *
 * This is a chunked immutable list instead: rows are stored in fixed-size blocks, appending only
 * touches the (unfull) tail block and the block-pointer array, and evicting only moves a logical
 * head offset (whole blocks are dropped with one pointer copy). A refresh therefore copies
 * O(delta + size / [BLOCK]) instead of O(size) - for a 10k buffer that is a few hundred
 * references instead of ten thousand, and it does not grow with the number of buffered lines the
 * way a full copy does.
 *
 * Blocks are shared between consecutive instances, and each instance also carries the change it
 * applied relative to its predecessor, so [com.f0x1d.logfox.core.recycler.adapter.BaseIncrementalAdapter]
 * can move exactly the rows that changed instead of rebuilding the list.
 *
 * On the «freeze marker» for copy-on-write: blocks are *immutable lists* and every published
 * revision is read from another thread (the adapter reads on the main thread while the mapper
 * builds the next revision), so a published block can never be mutated in place. A freeze flag
 * that allows in-place growth while a block is "not yet shared" would only help inside a single
 * mapper pass (applyDelta followed by mapChanged), because the tail block is shared the moment
 * the revision is handed out - and the published revision is produced on every tick. Measured on
 * the mapper, that is one or two extra appends per user interaction, while a missed freeze would
 * race the adapter's read. The copy-on-write contract is therefore kept by construction (blocks
 * are immutable, every structural step builds new lists for the tail only), and the tail copy
 * itself was made cheaper instead (single pass, no intermediate merged list).
 */
internal class LogRows private constructor(
    /**
     * Fixed-size row blocks. Every block but the last one holds exactly [BLOCK] rows; only the
     * tail may be partially filled, which is what makes [get] a division instead of a scan.
     */
    private val blocks: List<List<LogLineItem>>,
    /** Logical start inside the first block; whole evicted blocks are dropped, not kept. */
    private val headSkip: Int,
    override val size: Int,
    override val revision: Long,
    /** Net change relative to [previous], or null when the next reader has to rebuild. */
    private val change: RowsChange?,
    private val previous: LogRows?,
    /**
     * How many revisions back [previous] reaches. The chain is cut at [MAX_CHAIN], because
     * every node keeps the block pointers (and therefore the rendered rows) of its own
     * revision alive: an unbounded chain grew by two nodes per refresh tick, so memory
     * followed the number of ticks instead of the number of visible rows.
     */
    private val chainDepth: Int,
) : AbstractList<LogLineItem>(), IncrementalRows<LogLineItem> {

    /**
     * The next revision. [previous] is dropped once the history reaches [MAX_CHAIN]: readers
     * that lag further behind than that already rebuild (see [changeSince]), so keeping the
     * older nodes alive only held on to rows that are no longer in any window.
     */
    private fun next(
        blocks: List<List<LogLineItem>>,
        headSkip: Int,
        size: Int,
        change: RowsChange?,
    ): LogRows {
        val depth = chainDepth + 1
        val linked = depth <= MAX_CHAIN

        return LogRows(
            blocks = blocks,
            headSkip = headSkip,
            size = size,
            revision = revision + 1,
            change = if (linked) change else null,
            previous = if (linked) this else null,
            chainDepth = if (linked) depth else 0,
        )
    }

    override fun get(index: Int): LogLineItem {
        if (index < 0 || index >= size) throw IndexOutOfBoundsException("index=$index, size=$size")

        val position = headSkip + index
        val blockIndex = position / BLOCK

        return blocks[blockIndex][position - blockIndex * BLOCK]
    }

    fun firstLineId(): Long = if (size == 0) -1L else this[0].logLineId

    fun lastLineId(): Long = if (size == 0) -1L else this[size - 1].logLineId

    /** Index of the first row whose line id is at least [id]; [size] when there is none. */
    fun firstIndexAtLeastId(id: Long): Int {
        var low = 0
        var high = size

        while (low < high) {
            val middle = (low + high) ushr 1

            if (this[middle].logLineId < id) low = middle + 1 else high = middle
        }

        return low
    }

    /** How many of the first [end] rows are selected. */
    fun selectedCountBefore(end: Int): Int {
        var count = 0

        for (index in 0 until end) if (this[index].selected) count++

        return count
    }

    /** How many of all rows are selected. */
    fun selectedCount(): Int = selectedCountBefore(size)

    fun append(added: List<LogLineItem>): LogRows {
        if (added.isEmpty()) return this

        val newBlocks = ArrayList<List<LogLineItem>>(blocks.size + 1)
        newBlocks.addAll(blocks)

        var index = 0
        val tail = newBlocks.lastOrNull()

        if (tail != null && tail.size < BLOCK) {
            // Grow the tail block only: the other blocks are shared with the previous instance.
            //
            // The old shape built one `merged` list of tail + added and then re-chunked it into
            // fresh lists, i.e. copied every element twice and allocated a throw-away list the
            // size of the whole delta. Now the tail is filled to BLOCK once and the remaining
            // rows become whole blocks straight from `added` (a single copy).
            newBlocks.removeAt(newBlocks.size - 1)

            val room = BLOCK - tail.size
            val intoTail = minOf(room, added.size)
            val filled = ArrayList<LogLineItem>(tail.size + intoTail)
            filled.addAll(tail)
            for (position in 0 until intoTail) filled.add(added[position])
            newBlocks.add(filled)
            index = intoTail

            while (index < added.size) {
                val end = minOf(index + BLOCK, added.size)

                newBlocks.add(added.subList(index, end).toList())
                index = end
            }
        } else {
            while (index < added.size) {
                val end = minOf(index + BLOCK, added.size)

                newBlocks.add(added.subList(index, end).toList())
                index = end
            }
        }

        return next(
            blocks = newBlocks,
            headSkip = headSkip,
            size = size + added.size,
            change = RowsChange(removedHead = 0, removedTail = 0, insertedTail = added.size),
        )
    }

    fun removeHead(count: Int): LogRows {
        if (count <= 0) return this

        if (count >= size) {
            return next(
                blocks = emptyList(),
                headSkip = 0,
                size = 0,
                change = RowsChange(removedHead = size, removedTail = 0, insertedTail = 0),
            )
        }

        var skip = headSkip + count
        var start = 0

        // Whole blocks before the new head are dropped by moving the start index. Every block but
        // the last one is full, so this is at most one block per BLOCK evicted rows
        while (start < blocks.size - 1 && skip >= blocks[start].size) {
            skip -= blocks[start].size
            start++
        }

        val newBlocks = if (start == 0) blocks else blocks.subList(start, blocks.size).toList()

        return next(
            blocks = newBlocks,
            headSkip = skip,
            size = size - count,
            change = RowsChange(removedHead = count, removedTail = 0, insertedTail = 0),
        )
    }

    /** Drops [count] rows from the tail (a replaced multi-line entry, see the mapper). */
    fun removeTail(count: Int): LogRows {
        if (count <= 0) return this

        if (count >= size) {
            return next(
                blocks = emptyList(),
                headSkip = 0,
                size = 0,
                change = RowsChange(removedHead = 0, removedTail = size, insertedTail = 0),
            )
        }

        val newSize = size - count
        val total = headSkip + newSize
        val keepBlocks = (total + BLOCK - 1) / BLOCK
        val lastBlockSize = total - (keepBlocks - 1) * BLOCK

        val newBlocks = ArrayList<List<LogLineItem>>(keepBlocks)

        for (index in 0 until keepBlocks) {
            val block = blocks[index]

            newBlocks.add(
                if (index == keepBlocks - 1 && block.size != lastBlockSize) {
                    block.subList(0, lastBlockSize).toList()
                } else {
                    block
                },
            )
        }

        return next(
            blocks = newBlocks,
            headSkip = headSkip,
            size = newSize,
            change = RowsChange(removedHead = 0, removedTail = count, insertedTail = 0),
        )
    }

    /**
     * Applies head eviction, optional tail replacement and tail append in ONE revision.
     *
     * Calling [removeHead], [removeTail] and [append] in sequence produced up to three
     * intermediate instances and three consecutive revisions per refresh tick. An adapter whose
     * `lastRevision` was the one before the tick then saw a revision gap and had to merge the
     * chain and run `rebindChangedRows` across the entire window on the main thread. Reporting
     * the net [RowsChange] from a single [next] call keeps the headSkip / full-block sharing
     * invariants and moves only the delta.
     *
     * [onKept], when non-null, visits every surviving row during the same traversal so callers
     * can accumulate bookkeeping (e.g. the selected count) without another O(size) pass.
     */
    fun applyDelta(
        removedHead: Int,
        removedTail: Int,
        added: List<LogLineItem>,
        onKept: ((LogLineItem) -> Unit)? = null,
    ): LogRows {
        val head = removedHead.coerceIn(0, size)
        var kept = size - head
        val tail = removedTail.coerceIn(0, kept)
        kept -= tail

        if (head == 0 && tail == 0 && added.isEmpty()) {
            if (onKept != null) for (index in 0 until size) onKept(this[index])
            return this
        }

        // Kept rows are visited once in logical order, so the caller can accumulate bookkeeping
        // (e.g. the selected count) without another O(size) pass.
        if (onKept != null) {
            for (index in head until head + kept) onKept(this[index])
        }

        // An empty window must not carry a headSkip pointing past its first block: the next
        // append would index into it (mirrors removeHead / removeTail empty-window branches).
        if (kept == 0) {
            return next(
                blocks = buildBlocks(added),
                headSkip = 0,
                size = added.size,
                change = RowsChange(removedHead = head, removedTail = tail, insertedTail = added.size),
            )
        }

        // Head eviction: drop whole blocks and keep the remainder as headSkip (same invariant as
        // removeHead: every block but the last holds exactly BLOCK rows).
        var skip = headSkip + head
        var start = 0

        while (start < blocks.size - 1 && skip >= blocks[start].size) {
            skip -= blocks[start].size
            start++
        }

        val newBlocks = ArrayList<List<LogLineItem>>(blocks.size - start + 1)

        for (index in start until blocks.size) newBlocks.add(blocks[index])

        // Tail replacement: truncate the last kept block (same as removeTail).
        val total = skip + kept
        val keepBlocks = (total + BLOCK - 1) / BLOCK
        val lastBlockSize = total - (keepBlocks - 1) * BLOCK

        while (newBlocks.size > keepBlocks) newBlocks.removeAt(newBlocks.size - 1)

        if (keepBlocks > 0) {
            val lastIndex = keepBlocks - 1
            val last = newBlocks[lastIndex]

            if (last.size != lastBlockSize) {
                newBlocks[lastIndex] = last.subList(0, lastBlockSize).toList()
            }
        }

        // Tail append: grow the (possibly partial) tail block and re-chunk, or add whole new
        // blocks (same as append).
        if (added.isNotEmpty()) {
            var index = 0
            val partial = newBlocks.lastOrNull()

            if (partial != null && partial.size < BLOCK) {
                // Fill the partial tail block once, then whole blocks straight from `added`
                // (the previous shape copied tail + added twice through an intermediate list)
                newBlocks.removeAt(newBlocks.size - 1)

                val room = BLOCK - partial.size
                val intoTail = minOf(room, added.size)
                val filled = ArrayList<LogLineItem>(partial.size + intoTail)
                filled.addAll(partial)
                for (position in 0 until intoTail) filled.add(added[position])
                newBlocks.add(filled)
                index = intoTail

                while (index < added.size) {
                    val end = minOf(index + BLOCK, added.size)
                    newBlocks.add(added.subList(index, end).toList())
                    index = end
                }
            } else {
                while (index < added.size) {
                    val end = minOf(index + BLOCK, added.size)
                    newBlocks.add(added.subList(index, end).toList())
                    index = end
                }
            }
        }

        return next(
            blocks = newBlocks,
            headSkip = skip,
            size = kept + added.size,
            change = RowsChange(removedHead = head, removedTail = tail, insertedTail = added.size),
        )
    }

    fun replace(rows: List<LogLineItem>): LogRows = next(
        blocks = buildBlocks(rows),
        headSkip = 0,
        size = rows.size,
        // A replacement cannot be described as head/tail movement, so readers rebuild
        change = null,
    )

    /**
     * Rewrites the rows [transform] returns a new item for, reusing everything else.
     *
     * Selection and expansion are per-row flags, so toggling one of them used to invalidate
     * every reused row and fall back to a complete mapping pass - re-running the whole filter
     * chain (the user filters and the query regex) over the entire buffer for one checkbox tap.
     *
     * Only the blocks that actually contain a changed row are copied; every other block (and
     * therefore almost every row) is shared with this instance. [transform] returns `null` for
     * "unchanged", which allocates nothing at all.
     *
     * The step reports an *empty* [RowsChange] - no row moved, the window is the same - and not
     * `null`: `null` means "this revision cannot be described", which made [changeSince] answer
     * null for every reader of the chain, so the adapter fell back to comparing the whole window
     * key by key on the tick after every single checkbox tap or expand. With the empty change the
     * chain keeps replaying, and the adapter picks up the rows whose instance differs (that is
     * what carries the new flags - see `BaseIncrementalAdapter.applyIncremental`).
     */
    fun mapChanged(transform: (LogLineItem) -> LogLineItem?): LogRows {
        if (size == 0) return this

        var newBlocks: ArrayList<List<LogLineItem>>? = null
        var openBlockIndex = -1
        var openBlock: ArrayList<LogLineItem>? = null

        for (index in 0 until size) {
            val position = headSkip + index
            val blockIndex = position / BLOCK

            if (blockIndex != openBlockIndex) {
                // The previous block is finished: publish its copy when it has one
                val finished = openBlock

                if (finished != null) newBlocks!![openBlockIndex] = finished

                openBlockIndex = blockIndex
                openBlock = null
            }

            val offset = position - blockIndex * BLOCK
            val updated = transform(blocks[blockIndex][offset]) ?: continue

            // First change in this block: copy the block (and the block array, once)
            var copy = openBlock

            if (copy == null) {
                copy = ArrayList(blocks[blockIndex])

                if (newBlocks == null) newBlocks = ArrayList(blocks)

                openBlock = copy
            }

            copy[offset] = updated
        }

        val lastBlock = openBlock

        if (lastBlock != null) newBlocks!![openBlockIndex] = lastBlock

        val changedBlocks = newBlocks ?: return this

        return next(
            blocks = changedBlocks,
            headSkip = headSkip,
            size = size,
            // Same window, different content: an empty change keeps the replay going (see the
            // doc above), a null would make the next changeSince give up on the whole chain
            change = EMPTY_CHANGE,
        )
    }

    override fun changeSince(fromRevision: Long): RowsChange? {
        if (fromRevision == revision) return EMPTY_CHANGE

        // Walk back to [fromRevision], collecting the steps (newest first) and the window size
        // each step started from
        val steps = ArrayList<RowsChange>(4)
        val baseSizes = ArrayList<Int>(4)
        var node: LogRows? = this
        var depth = 0

        while (node != null && node.revision != fromRevision) {
            // A replacement (or a link that moved out of the history) makes it unknowable
            val step = node.change ?: return null

            steps.add(step)
            baseSizes.add(node.previous?.size ?: 0)
            node = node.previous
            depth++

            // Bounded history: a reader that fell further behind rebuilds, which is correct and
            // only happens when the UI thread was blocked for several refresh intervals
            if (depth > MAX_CHAIN) return null
        }

        if (node == null) return null

        // Replay from the earliest step to the newest: every step is relative to what the
        // previous one produced
        var merged: RowsChange? = null
        var baseSize = 0

        for (index in steps.indices.reversed()) {
            val step = steps[index]

            if (merged == null) {
                merged = step
                baseSize = baseSizes[index]
            } else {
                merged = merge(baseSize, merged, step)
            }
        }

        return merged ?: EMPTY_CHANGE
    }

    /**
     * Collapses two consecutive changes into one.
     *
     * A plain addition is wrong: rows appended by the first change can be evicted by the second
     * one, and asking the adapter to remove rows that never existed in its window would make it
     * remove real rows (or throw). This replays the second change over the window the first one
     * produced: head removals eat base rows first and appended rows afterwards, tail removals eat
     * appended rows first and base rows afterwards.
     */
    private fun merge(baseSize: Int, first: RowsChange, second: RowsChange): RowsChange {
        var head = first.removedHead
        var tail = first.removedTail
        var appended = first.insertedTail

        val baseKept = maxOf(baseSize - first.removedHead - first.removedTail, 0)

        var fromHead = second.removedHead
        val headFromBase = minOf(fromHead, baseKept)

        head += headFromBase
        fromHead -= headFromBase
        appended -= minOf(fromHead, appended)

        var fromTail = second.removedTail
        val tailFromAppended = minOf(fromTail, appended)

        appended -= tailFromAppended
        fromTail -= tailFromAppended
        tail += minOf(fromTail, maxOf(baseSize - head - tail, 0))

        return RowsChange(head, tail, appended + second.insertedTail)
    }

    /**
     * Identity equality on purpose: these instances are mutated-in-place *logically* (a new
     * instance per revision) but the list is huge, so the `List.equals` contract - an O(n) walk
     * that also has to be re-run for every view-state comparison - is not something any caller
     * here wants. Two different instances always differ (their revision does).
     */
    override fun equals(other: Any?): Boolean = this === other

    override fun hashCode(): Int = System.identityHashCode(this)

    companion object {
        /** Rows per block. Larger blocks copy more on append, smaller ones make more blocks. */
        private const val BLOCK = 256

        /** How many revisions of history a reader may lag behind and still get a change. */
        private const val MAX_CHAIN = 8

        private val EMPTY_CHANGE = RowsChange(0, 0, 0)

        fun empty(): LogRows = LogRows(emptyList(), 0, 0, 0L, null, null, 0)

        fun of(rows: List<LogLineItem>): LogRows =
            LogRows(buildBlocks(rows), 0, rows.size, 0L, null, null, 0)

        private fun buildBlocks(rows: List<LogLineItem>): List<List<LogLineItem>> {
            if (rows.isEmpty()) return emptyList()

            val blocks = ArrayList<List<LogLineItem>>((rows.size + BLOCK - 1) / BLOCK)
            var index = 0

            while (index < rows.size) {
                val end = minOf(index + BLOCK, rows.size)

                blocks.add(rows.subList(index, end).toList())
                index = end
            }

            return blocks
        }
    }
}
