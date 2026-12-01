package com.f0x1d.logfox.feature.notes.ui.lognotes

import android.os.Bundle
import android.view.View
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.f0x1d.logfox.core.copy.copyText
import com.f0x1d.logfox.core.ui.dialog.showAreYouSureClearDialog
import com.f0x1d.logfox.core.ui.dialog.showAreYouSureDeleteDialog
import com.f0x1d.logfox.core.ui.view.setupBackButtonForNavController
import com.f0x1d.logfox.feature.notes.R
import com.f0x1d.logfox.feature.notes.databinding.FragmentLogNotesBinding
import com.f0x1d.logfox.feature.notes.model.LogNote
import com.f0x1d.logfox.feature.strings.Strings
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch

/**
 * Notes that were attached to single log lines.
 *
 * Tapping a card copies the whole record (log line + note) so it can be pasted into a bug
 * report; long-pressing deletes it after confirmation.
 */
@AndroidEntryPoint
internal class LogNotesFragment : Fragment(R.layout.fragment_log_notes) {

    private val viewModel by viewModels<LogNotesViewModel>()

    private var _binding: FragmentLogNotesBinding? = null
    private val binding get() = requireNotNull(_binding)

    private val adapter = LogNotesAdapter(
        onClick = { note -> copyToClipboard(note) },
        onLongClick = { note ->
            showAreYouSureDeleteDialog { viewModel.delete(note) }
        },
    )

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        _binding = FragmentLogNotesBinding.bind(view)

        binding.toolbar.setupBackButtonForNavController()
        binding.toolbar.inflateMenu(R.menu.log_notes_menu)
        binding.toolbar.setOnMenuItemClickListener { item ->
            if (item.itemId == R.id.clear_all_item) {
                showAreYouSureClearDialog { viewModel.clearAll() }
                true
            } else {
                false
            }
        }

        binding.recycler.layoutManager = LinearLayoutManager(requireContext())
        binding.recycler.adapter = adapter

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.notes.collect { notes ->
                    adapter.submitList(notes)
                    binding.empty.isVisible = notes.isEmpty()
                    // The count makes "did my note actually save?" answerable without scrolling
                    binding.toolbar.title = "${getString(Strings.log_notes)} (${notes.size})"
                }
            }
        }
    }

    override fun onDestroyView() {
        binding.recycler.adapter = null
        _binding = null

        super.onDestroyView()
    }

    private fun copyToClipboard(note: LogNote) {
        val context = context ?: return

        val text = buildString {
            append('[').append(note.level.letter).append("] ")

            if (note.tag.isNotEmpty()) {
                append(note.tag).append(": ")
            }

            append(note.content)
            append("\n\n")
            append(note.note)
        }

        context.copyText(text)
    }
}
