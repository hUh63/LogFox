package com.f0x1d.logfox.feature.logging.presentation.list.adapter

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import com.f0x1d.logfox.core.recycler.adapter.BaseListAdapter
import com.f0x1d.logfox.feature.logging.presentation.databinding.ItemLogBinding
import com.f0x1d.logfox.feature.logging.presentation.list.model.LogLineItem
import com.f0x1d.logfox.feature.logging.presentation.list.viewholder.LogViewHolder

/**
 * LogLineItem instances are reused by LogsViewStateMapper until something visible changes,
 * so identity is the cheapest correct "content changed" test. The generic callback compared
 * 13 fields (including the formatted line) for every row on every update tick.
 */
private val logsDiffCallback = object : DiffUtil.ItemCallback<LogLineItem>() {
    override fun areItemsTheSame(oldItem: LogLineItem, newItem: LogLineItem) =
        oldItem.id == newItem.id

    override fun areContentsTheSame(oldItem: LogLineItem, newItem: LogLineItem) =
        oldItem === newItem
}

class LogsAdapter(
    private val onClick: (LogLineItem) -> Unit,
    private val onSelectClick: (LogLineItem) -> Unit,
    private val onCopyClick: (LogLineItem) -> Unit,
    private val onCreateFilterClick: (LogLineItem) -> Unit,
    private val onAddNoteClick: (LogLineItem) -> Unit,
) : BaseListAdapter<LogLineItem, ItemLogBinding>(logsDiffCallback) {

    override fun createHolder(layoutInflater: LayoutInflater, parent: ViewGroup) = LogViewHolder(
        binding = ItemLogBinding.inflate(layoutInflater, parent, false),
        onClick = onClick,
        onSelectClick = onSelectClick,
        onCopyClick = onCopyClick,
        onCreateFilterClick = onCreateFilterClick,
        onAddNoteClick = onAddNoteClick,
    )
}
