package com.f0x1d.logfox.feature.notes.ui.notes

import android.os.Bundle
import android.view.View
import androidx.core.os.bundleOf
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.LinearLayoutManager
import com.f0x1d.logfox.core.ui.dialog.showAreYouSureDeleteDialog
import com.f0x1d.logfox.core.ui.view.setupBackButtonForNavController
import com.f0x1d.logfox.feature.navigation.api.Directions
import com.f0x1d.logfox.feature.notes.R
import com.f0x1d.logfox.feature.notes.databinding.FragmentNotesBinding
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch

/** Free-form troubleshooting notes: a note can hold anything, including pasted log excerpts. */
@AndroidEntryPoint
internal class NotesFragment : Fragment(R.layout.fragment_notes) {

    private val viewModel by viewModels<NotesViewModel>()

    private var _binding: FragmentNotesBinding? = null
    private val binding get() = requireNotNull(_binding)

    private val adapter = NotesAdapter(
        onClick = { note -> openEditor(note.id) },
        onLongClick = { note ->
            showAreYouSureDeleteDialog { viewModel.delete(note) }
        },
    )

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        _binding = FragmentNotesBinding.bind(view)

        binding.toolbar.setupBackButtonForNavController()

        binding.recycler.layoutManager = LinearLayoutManager(requireContext())
        binding.recycler.adapter = adapter

        binding.addButton.setOnClickListener { openEditor(null) }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.notes.collect { notes ->
                    adapter.submitList(notes)
                    binding.empty.isVisible = notes.isEmpty()
                }
            }
        }
    }

    override fun onDestroyView() {
        binding.recycler.adapter = null
        _binding = null

        super.onDestroyView()
    }

    private fun openEditor(noteId: Long?) {
        findNavController().navigate(
            resId = Directions.action_notesFragment_to_noteEditFragment,
            args = bundleOf("noteId" to (noteId ?: -1L)),
        )
    }
}
