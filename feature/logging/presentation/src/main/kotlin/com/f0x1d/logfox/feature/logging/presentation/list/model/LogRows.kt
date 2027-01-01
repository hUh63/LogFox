package com.f0x1d.logfox.feature.logging.presentation.list.model

import com.f0x1d.logfox.core.recycler.adapter.IncrementalRows
import com.f0x1d.logfox.core.recycler.adapter.RowsChange

/** Rows per block. Larger blocks copy more on shrink, smaller ones make more blocks. */
private const val BLOCK = 256

/** [BLOCK] as a shift/mask: the row-to-block conversion runs per row, and `position / BLOCK`
 * is not turned into a shift by ART. */
private const val BLOCK_SHIFT = 8
private const val BLOCK_MASK = BLOCK - 1

/** How many revisions of history a reader may lag behind and still get a change. */
private const val MAX_CHAIN = 8

/**
 * One fixed-capacity block of rows with a freeze marker.
 *
 * The tail block is grown **in place**: [LogRows.append] / [LogRows.applyDelta] write into
 * `items[length]` and bump [length] instead of copying the block into a fresh list. That is
 * safe because a revision only ever reads the slots its own `size` covers - every earlier
 * revision that shares this block is bounded by its own row count, so a slot appended after it
 * was published is unreachable for it, and the write happens-before the next revision is handed
 * out (the state is published through the state flow like every other field).
 *
 * [frozen] is the guard that keeps the in-place path from ever touching a slot a live revision
 * still reads:
 *
 * * a block is frozen when something other than an append could change visible slots - a tail
 *   shrink ([LogRows.removeTail] / [LogRows.applyDelta]) or an element rewrite
 *   ([LogRows.mapChanged]); the new revision then continues on a [copyOf] copy, which is
 *   appendable in place again;
 * * a block is frozen when it is full, so a later append allocates a fresh block;
 * * a block whose [length] is ahead of the logical tail of the revision it is read through
 *   (a descendant appended into it) is treated as shared: the next append copies it first.
 *
 * [appendInPlace] checks the marker, so a mistake here fails during development instead of
 * silently corrupting a row the adapter is reading.
 */
internal class RowBlock {
    val items: Array<LogLineItem?> = arrayOfNulls(BLOCK)

    /** Slots written so far; never above [BLOCK]. Only the latest revision's value is meaningful. */
    var length: Int = 0

    /** Once set, this block is never written again (see the class doc). */
    var frozen: Boolean = false

    fun appendInPlace(row: LogLineItem) {
        check(!frozen) { "append into a frozen row block" }
        check(length < BLOCK) { "row block is full (length=$length)" }

        items[length] = row
        length++
    }

    /** A fresh, unfrozen copy of the first [newLength] slots. */
    fun copyOf(newLength: Int): RowBlock {
        check(newLength in 0..length) { "copyOf($newLength) outside 0..$length" }

        val copy = RowBlock()

        System.arraycopy(items, 0, copy.items, 0, newLength)

        copy.length = newLength

        return copy
    }

    /** A fresh, unfrozen copy of every written slot. */
    fun copy(): RowBlock = copyOf(length)
}

/**
 * The rendered rows, as an append/evict window of fixed-size blocks with a freeze marker.
 *
 * The old mapper built a fresh `ArrayList` of every visible row on every refresh (and the
 * adapter then copied it again into its own array). With a 10k-row buffer and a ~300 ms
 * refresh that is ~2 x 80 KB of pure reference copying per tick, on the thread that also
 * formats dates, and it grows with the buffer size.
 *
 * Rows live in [RowBlock]s: appending writes into the (unfrozen) tail block in place and
 * allocates a block only every [BLOCK] rows, evicting only moves a logical head offset (whole
 * blocks are dropped with one pointer copy). A refresh therefore does O(delta + size / [BLOCK])
 * work and, for the common case of a few appended rows, no copy at all - see [RowBlock] for
 * why in-place growth is safe and what the freeze marker protects.
 *
 * Each instance also carries the change it applied relative to its predecessor, so
 * [com.f0x1d.logfox.core.recycler.adapter.BaseIncrementalAdapter] can move exactly the rows
 * that changed instead of rebuilding the list.
 */
internal class LogRows private constructor(
    /**
     * Row blocks. Every block but the last one holds exactly [BLOCK] rows; only the tail may be
     * partially filled, which is what makes [get] a division instead of a scan.
     */
    private val blocks: List<RowBlock>,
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

    /** Logical row count of the last block (the only partial one). */
    private fun lastBlockLength(): Int {
        if (blocks.isEmpty()) return 0

        return headSkip + size - (blocks.size - 1) * BLOCK
    }

    /**
     * The next revision. [previous] is dropped once the history reaches [MAX_CHAIN]: readers
     * that lag further behind than that already rebuild (see [changeSince]), so keeping the
     * older nodes alive only held on to rows that are no longer in any window.
     */
    private fun next(
        blocks: List<RowBlock>,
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
        val blockIndex = position ushr BLOCK_SHIFT

        return blocks[blockIndex].items[position and BLOCK_MASK]!!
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

        val newBlocks = ArrayList<RowBlock>(blocks.size + 1)
        newBlocks.addAll(blocks)

        var index = appendIntoTail(newBlocks, added, lastBlockLength())

        while (index < added.size) {
            index = appendFreshBlocks(newBlocks, added, index)
        }

        return next(
            blocks = newBlocks,
            headSkip = headSkip,
            size = size + added.size,
            change = RowsChange(removedHead = 0, removedTail = 0, insertedTail = added.size),
        )
    }

    /**
     * Appends as much of [added] as fits into the tail block, in place when the block is not
     * frozen, and returns how many rows were consumed.
     *
     * [logicalTail] is how many rows the tail block holds in the revision being built. A block
     * whose [RowBlock.length] is ahead of it was grown in place by a descendant revision, and a
     * frozen one must not be written again: both are copied first, so the new revision gets an
     * unfrozen tail that keeps the "every block but the last is full" invariant.
     */
    private fun appendIntoTail(
        blocks: MutableList<RowBlock>,
        added: List<LogLineItem>,
        logicalTail: Int,
    ): Int {
        if (blocks.isEmpty() || logicalTail >= BLOCK || logicalTail < 0) return 0

        var tail = blocks[blocks.size - 1]

        if (tail.length > logicalTail) {
            tail.frozen = true
            tail = tail.copyOf(logicalTail)
            blocks[blocks.size - 1] = tail
        } else if (tail.frozen) {
            tail = tail.copyOf(logicalTail)
            blocks[blocks.size - 1] = tail
        }

        if (tail.length != logicalTail) return 0

        val intoTail = minOf(BLOCK - tail.length, added.size)

        for (position in 0 until intoTail) tail.appendInPlace(added[position])

        if (tail.length == BLOCK) tail.frozen = true

        return intoTail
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
        while (start < blocks.size - 1 && skip >= BLOCK) {
            skip -= BLOCK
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

        val newBlocks = ArrayList<RowBlock>(keepBlocks)

        for (index in 0 until keepBlocks) {
            val block = blocks[index]

            newBlocks.add(
                if (index == keepBlocks - 1 && block.length != lastBlockSize) {
                    // The dropped rows are still visible to a live revision: freeze the shared
                    // block and keep a shorter (appendable in place) copy
                    block.frozen = true
                    block.copyOf(lastBlockSize)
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

        while (start < blocks.size - 1 && skip >= BLOCK) {
            skip -= BLOCK
            start++
        }

        val newBlocks = ArrayList<RowBlock>(blocks.size - start + 1)

        for (index in start until blocks.size) newBlocks.add(blocks[index])

        // Tail replacement: truncate the last kept block (same as removeTail).
        val total = skip + kept
        val keepBlocks = (total + BLOCK - 1) / BLOCK
        val lastBlockSize = total - (keepBlocks - 1) * BLOCK

        while (newBlocks.size > keepBlocks) newBlocks.removeAt(newBlocks.size - 1)

        if (keepBlocks > 0) {
            val lastIndex = keepBlocks - 1
            val last = newBlocks[lastIndex]

            if (last.length != lastBlockSize) {
                // Rows past lastBlockSize stay visible to the previous revision: freeze the
                // shared block, then continue on a copy whose free slots are appendable again
                last.frozen = true
                newBlocks[lastIndex] = last.copyOf(lastBlockSize.coerceAtMost(last.length))
            }
        }

        // Tail append: grow the (unfrozen) tail block in place and allocate whole blocks beyond
        if (added.isNotEmpty()) {
            var index = appendIntoTail(newBlocks, added, lastBlockSize)

            while (index < added.size) {
                index = appendFreshBlocks(newBlocks, added, index)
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
     * Only the blocks that actually contain a changed row are copied (their shared originals
     * are frozen so the in-place append path never writes into them again); every other block
     * (and therefore almost every row) is shared with this instance. [transform] returns `null`
     * for "unchanged", which allocates nothing at all.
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

        var newBlocks: ArrayList<RowBlock>? = null
        var openBlockIndex = -1
        var openBlock: RowBlock? = null

        for (index in 0 until size) {
            val position = headSkip + index
            val blockIndex = position ushr BLOCK_SHIFT

            if (blockIndex != openBlockIndex) {
                // The previous block is finished: publish its copy when it has one
                val finished = openBlock

                if (finished != null) newBlocks!![openBlockIndex] = finished

                openBlockIndex = blockIndex
                openBlock = null
            }

            val offset = position and BLOCK_MASK
            val block = blocks[blockIndex]
            val updated = transform(block.items[offset]!!) ?: continue

            // First change in this block: copy the block (and the block array, once). The
            // original is frozen so no later append can grow it under a live revision.
            var copy = openBlock

            if (copy == null) {
                block.frozen = true

                val logical = if (blockIndex == blocks.size - 1) {
                    lastBlockLength()
                } else {
                    BLOCK
                }

                copy = block.copyOf(logical.coerceAtMost(block.length))

                if (newBlocks == null) newBlocks = ArrayList(blocks)

                openBlock = copy
            }

            copy.items[offset] = updated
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
        private val EMPTY_CHANGE = RowsChange(0, 0, 0)

        fun empty(): LogRows = LogRows(emptyList(), 0, 0, 0L, null, null, 0)

        fun of(rows: List<LogLineItem>): LogRows =
            LogRows(buildBlocks(rows), 0, rows.size, 0L, null, null, 0)

        private fun buildBlocks(rows: List<LogLineItem>): List<RowBlock> {
            if (rows.isEmpty()) return emptyList()

            val blocks = ArrayList<RowBlock>((rows.size + BLOCK - 1) / BLOCK)
            var index = 0

            while (index < rows.size) {
                val block = RowBlock()
                val end = minOf(index + BLOCK, rows.size)

                for (position in index until end) block.appendInPlace(rows[position])

                blocks.add(block)
                index = end
            }

            return blocks
        }

        /** Appends whole blocks straight from [added] starting at [from]; returns the next index. */
        private fun appendFreshBlocks(
            blocks: MutableList<RowBlock>,
            added: List<LogLineItem>,
            from: Int,
        ): Int {
            val end = minOf(from + BLOCK, added.size)
            val block = RowBlock()

            for (position in from until end) block.appendInPlace(added[position])

            blocks.add(block)

            return end
        }
    }
}
