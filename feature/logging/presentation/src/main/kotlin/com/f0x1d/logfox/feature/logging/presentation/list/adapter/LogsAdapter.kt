package com.f0x1d.logfox.feature.logging.presentation.list.adapter

import android.view.LayoutInflater
import android.view.ViewGroup
import com.f0x1d.logfox.core.recycler.adapter.BaseIncrementalAdapter
import com.f0x1d.logfox.feature.logging.presentation.databinding.ItemLogBinding
import com.f0x1d.logfox.feature.logging.presentation.list.model.LogLineItem
import com.f0x1d.logfox.feature.logging.presentation.list.viewholder.LogViewHolder

/**
 * The log list adapter.
 *
 * It used to be a [androidx.recyclerview.widget.ListAdapter], i.e. every 300 ms tick submitted a
 * 10k-row list to `AsyncListDiffer`. Once a diff took longer than the submit interval, each
 * result arrived after its generation had been superseded and was dropped - so the list never
 * updated again while the level summary (which is set directly) kept counting. Log rows are
 * append/evict only, so [BaseIncrementalAdapter] turns each tick into a range removal plus a
 * range insertion, and the adapter can never "miss" an update again.
 */
class LogsAdapter(
    private val onClick: (LogLineItem) -> Unit,
    private val onSelectClick: (LogLineItem) -> Unit,
    private val onCopyClick: (LogLineItem) -> Unit,
    private val onShareClick: (LogLineItem) -> Unit,
    private val onCreateFilterClick: (LogLineItem) -> Unit,
    private val onAddNoteClick: (LogLineItem) -> Unit,
    private val onOnlyTagClick: (LogLineItem) -> Unit,
    private val onOnlyPidClick: (LogLineItem) -> Unit,
    private val onOnlyPackageClick: (LogLineItem) -> Unit,
) : BaseIncrementalAdapter<LogLineItem, ItemLogBinding>() {

    override fun keyOf(item: LogLineItem): Long = item.logLineId

    override fun createHolder(layoutInflater: LayoutInflater, parent: ViewGroup) = LogViewHolder(
        binding = ItemLogBinding.inflate(layoutInflater, parent, false),
        onClick = onClick,
        onSelectClick = onSelectClick,
        onCopyClick = onCopyClick,
        onShareClick = onShareClick,
        onCreateFilterClick = onCreateFilterClick,
        onAddNoteClick = onAddNoteClick,
        onOnlyTagClick = onOnlyTagClick,
        onOnlyPidClick = onOnlyPidClick,
        onOnlyPackageClick = onOnlyPackageClick,
    )
}
