package com.f0x1d.logfox.feature.notes.ui.notes

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.f0x1d.logfox.feature.notes.databinding.ItemNoteBinding
import com.f0x1d.logfox.feature.notes.model.NoteSummary
import com.f0x1d.logfox.feature.notes.ui.formatRelativeTime

internal class NotesAdapter(
    private val onClick: (NoteSummary) -> Unit,
    private val onLongClick: (NoteSummary) -> Unit,
) : ListAdapter<NoteSummary, NotesAdapter.Holder>(DIFF) {

    private companion object {
        val DIFF = object : DiffUtil.ItemCallback<NoteSummary>() {
            override fun areItemsTheSame(oldItem: NoteSummary, newItem: NoteSummary) = oldItem.id == newItem.id

            override fun areContentsTheSame(oldItem: NoteSummary, newItem: NoteSummary) = oldItem == newItem
        }
    }

    inner class Holder(val binding: ItemNoteBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Holder(
        ItemNoteBinding.inflate(LayoutInflater.from(parent.context), parent, false),
    )

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val note = getItem(position)
        val binding = holder.binding

        binding.title.text = note.title.ifBlank { "—" }
        binding.body.text = note.preview
        binding.body.isVisible = note.preview.isNotBlank()
        binding.time.text = formatRelativeTime(binding.root.context, note.updatedAt)

        binding.card.setOnClickListener { onClick(note) }
        binding.card.setOnLongClickListener {
            onLongClick(note)
            true
        }
    }
}
