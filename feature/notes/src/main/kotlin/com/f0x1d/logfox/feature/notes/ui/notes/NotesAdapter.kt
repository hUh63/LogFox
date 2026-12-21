package com.f0x1d.logfox.feature.notes.ui.notes

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.f0x1d.logfox.feature.notes.databinding.ItemNoteBinding
import com.f0x1d.logfox.feature.notes.model.NoteSummary

internal class NotesAdapter(
    private val onClick: (NoteSummary) -> Unit,
    private val onLongClick: (NoteSummary) -> Unit,
) : ListAdapter<NoteRow, NotesAdapter.Holder>(DIFF) {

    private companion object {
        val DIFF = object : DiffUtil.ItemCallback<NoteRow>() {
            override fun areItemsTheSame(oldItem: NoteRow, newItem: NoteRow) =
                oldItem.note.id == newItem.note.id

            // The time text is part of the row: when the minute changes the row has to be rebound,
            // otherwise a stale "5 minutes ago" stays on screen forever
            override fun areContentsTheSame(oldItem: NoteRow, newItem: NoteRow) = oldItem == newItem
        }
    }

    inner class Holder(val binding: ItemNoteBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Holder(
        ItemNoteBinding.inflate(LayoutInflater.from(parent.context), parent, false),
    )

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val row = getItem(position)
        val note = row.note
        val binding = holder.binding

        binding.title.text = note.title.ifBlank { "—" }
        binding.body.text = note.preview
        binding.body.isVisible = note.preview.isNotBlank()

        // Already formatted by the ViewModel: DateUtils.getRelativeTimeSpanString was called from
        // here, on every bind of every row, while the text it produced never changed
        binding.time.text = row.timeText

        binding.card.setOnClickListener { onClick(note) }
        binding.card.setOnLongClickListener {
            onLongClick(note)
            true
        }
    }
}
