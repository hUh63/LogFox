package com.f0x1d.logfox.feature.dataviewer.presentation.common.viewholder

import androidx.core.view.isVisible
import com.f0x1d.logfox.core.recycler.viewholder.BaseViewHolder
import com.f0x1d.logfox.feature.dataviewer.presentation.DataViewerRow
import com.f0x1d.logfox.feature.dataviewer.presentation.DataViewerRowIds
import com.f0x1d.logfox.feature.dataviewer.presentation.databinding.ItemDataViewerRowBinding
import com.f0x1d.logfox.feature.strings.Strings

internal class DataViewerViewHolder(
    binding: ItemDataViewerRowBinding,
    private val click: (DataViewerRow) -> Unit,
) : BaseViewHolder<DataViewerRow, ItemDataViewerRowBinding>(binding) {

    init {
        binding.root.setOnClickListener {
            currentItem?.let(click)
        }
    }

    override fun ItemDataViewerRowBinding.bindTo(data: DataViewerRow) {
        title.text = rowTitle(data)
        subtitle.text = data.subtitle
        subtitle.isVisible = data.subtitle != null
    }

    /**
     * The entry points of the root screen carry no label from the mapper (it runs off the main
     * thread and has no resources), they are resolved here.
     */
    private fun ItemDataViewerRowBinding.rowTitle(data: DataViewerRow): String = when (data.id) {
        DataViewerRowIds.LOCAL_DATABASES -> root.context.getString(Strings.data_viewer_local_databases)

        DataViewerRowIds.LOCAL_SHARED_PREFERENCES ->
            root.context.getString(Strings.data_viewer_local_shared_preferences)

        DataViewerRowIds.REMOTE -> root.context.getString(Strings.data_viewer_remote)

        else -> data.title
    }
}
