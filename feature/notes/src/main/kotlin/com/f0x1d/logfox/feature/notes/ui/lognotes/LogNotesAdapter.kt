package com.f0x1d.logfox.feature.notes.ui.lognotes

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.f0x1d.logfox.feature.logging.api.model.LogLevel
import com.f0x1d.logfox.feature.notes.databinding.ItemLogNoteBinding
import com.f0x1d.logfox.feature.notes.model.LogNoteSummary
import com.f0x1d.logfox.feature.notes.ui.formatRelativeTime

internal class LogNotesAdapter(
    private val onClick: (LogNoteSummary) -> Unit,
    private val onLongClick: (LogNoteSummary) -> Unit,
) : ListAdapter<LogNoteSummary, LogNotesAdapter.Holder>(DIFF) {

    private companion object {
        val DIFF = object : DiffUtil.ItemCallback<LogNoteSummary>() {
            override fun areItemsTheSame(oldItem: LogNoteSummary, newItem: LogNoteSummary) =
                oldItem.id == newItem.id

            override fun areContentsTheSame(oldItem: LogNoteSummary, newItem: LogNoteSummary) =
                oldItem == newItem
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

        val content = note.contentPreview + if (note.contentLength > note.contentPreview.length) "…" else ""
        binding.logLine.text = if (note.tag.isNotEmpty()) {
            "${note.tag}: $content"
        } else {
            content
        }

        binding.noteText.text = note.notePreview +
            if (note.noteLength > note.notePreview.length) "…" else ""

        // The reference time is read inside formatRelativeTime (see NotesTime): this list is
        // bounded by the notes of the log session, so the per-bind call stays cheap
        binding.time.text = formatRelativeTime(note.createdAt)

        // A tap copies the whole thing: the note alone is useless without its log line.
        // The full row is loaded by id on tap, not carried by this preview item.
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
