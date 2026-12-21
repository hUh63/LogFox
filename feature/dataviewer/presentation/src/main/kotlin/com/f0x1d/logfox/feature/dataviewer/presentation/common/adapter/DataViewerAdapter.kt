package com.f0x1d.logfox.feature.dataviewer.presentation.common.adapter

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import com.f0x1d.logfox.core.recycler.adapter.BaseListAdapter
import com.f0x1d.logfox.feature.dataviewer.presentation.DataViewerRow
import com.f0x1d.logfox.feature.dataviewer.presentation.common.viewholder.DataViewerViewHolder
import com.f0x1d.logfox.feature.dataviewer.presentation.databinding.ItemDataViewerRowBinding

internal class DataViewerAdapter(
    private val click: (DataViewerRow) -> Unit,
) : BaseListAdapter<DataViewerRow, ItemDataViewerRowBinding>(ROW_DIFF) {

    private companion object {
        val ROW_DIFF = object : DiffUtil.ItemCallback<DataViewerRow>() {
            override fun areItemsTheSame(oldItem: DataViewerRow, newItem: DataViewerRow) =
                oldItem.id == newItem.id

            override fun areContentsTheSame(oldItem: DataViewerRow, newItem: DataViewerRow) =
                oldItem == newItem
        }
    }

    override fun createHolder(layoutInflater: LayoutInflater, parent: ViewGroup) = DataViewerViewHolder(
        binding = ItemDataViewerRowBinding.inflate(layoutInflater, parent, false),
        click = click,
    )
}
