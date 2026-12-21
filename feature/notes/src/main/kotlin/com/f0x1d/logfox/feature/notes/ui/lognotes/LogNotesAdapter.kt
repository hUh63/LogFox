package com.f0x1d.logfox.feature.notes.ui.lognotes

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.f0x1d.logfox.feature.logging.api.model.LogLevel
import com.f0x1d.logfox.feature.notes.databinding.ItemLogNoteBinding
import com.f0x1d.logfox.feature.notes.model.LogNote
import com.f0x1d.logfox.feature.notes.ui.formatRelativeTime

internal class LogNotesAdapter(
    private val onClick: (LogNote) -> Unit,
    private val onLongClick: (LogNote) -> Unit,
) : ListAdapter<LogNote, LogNotesAdapter.Holder>(DIFF) {

    private companion object {
        val DIFF = object : DiffUtil.ItemCallback<LogNote>() {
            override fun areItemsTheSame(oldItem: LogNote, newItem: LogNote) = oldItem.id == newItem.id

            override fun areContentsTheSame(oldItem: LogNote, newItem: LogNote) = oldItem == newItem
        }
    }

    inner class Holder(val binding: ItemLogNoteBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Holder(
        ItemLogNoteBinding.inflate(LayoutInflater.from(parent.context), parent, false),
    )

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val note = getItem(position)
        val binding = holder.binding

        binding.level.text = note.level.letter
        binding.level.setTextColor(levelColor(note.level))

        binding.logLine.text = if (note.tag.isNotEmpty()) {
            "${note.tag}: ${note.content}"
        } else {
            note.content
        }

        binding.noteText.text = note.note

        // The reference time is read inside formatRelativeTime (see NotesTime): this list is
        // bounded by the notes of the log session, so the per-bind call stays cheap
        binding.time.text = formatRelativeTime(note.createdAt)

        // A tap copies the whole thing: the note alone is useless without its log line
        binding.card.setOnClickListener { onClick(note) }
        binding.card.setOnLongClickListener {
            onLongClick(note)
            true
        }
    }

    private fun levelColor(level: LogLevel): Int = when (level) {
        LogLevel.FATAL, LogLevel.ERROR -> 0xFFFF6B6B.toInt()
        LogLevel.WARNING -> 0xFFFFC107.toInt()
        LogLevel.INFO -> 0xFF4CAF50.toInt()
        LogLevel.DEBUG -> 0xFF64B5F6.toInt()
        LogLevel.VERBOSE, LogLevel.SILENT -> 0xFF9E9E9E.toInt()
    }
}
