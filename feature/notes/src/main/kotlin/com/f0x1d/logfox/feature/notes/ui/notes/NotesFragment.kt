package com.f0x1d.logfox.feature.notes.ui.notes

import android.os.Bundle
import android.view.View
import androidx.core.os.bundleOf
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.LinearLayoutManager
import com.f0x1d.logfox.core.copy.copyText
import com.f0x1d.logfox.core.ui.dialog.currentFragment
import com.f0x1d.logfox.core.ui.dialog.showAreYouSureDeleteDialog
import com.f0x1d.logfox.core.ui.dialog.showCallbackDialog
import com.f0x1d.logfox.core.ui.view.setupBackButtonForNavController
import com.f0x1d.logfox.feature.navigation.api.Directions
import com.f0x1d.logfox.feature.notes.R
import com.f0x1d.logfox.feature.notes.databinding.FragmentNotesBinding
import com.f0x1d.logfox.feature.notes.domain.GetNoteOnceUseCase
import com.f0x1d.logfox.feature.notes.model.NoteSummary
import com.f0x1d.logfox.feature.strings.Strings
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import javax.inject.Inject
import timber.log.Timber

/** Free-form troubleshooting notes: a note can hold anything, including pasted log excerpts. */
@AndroidEntryPoint
internal class NotesFragment : Fragment(R.layout.fragment_notes) {

    private val viewModel by viewModels<NotesViewModel>()

    /** Copying a note needs its whole body, which the list no longer reads. */
    @Inject
    lateinit var getNoteOnceUseCase: GetNoteOnceUseCase

    private var _binding: FragmentNotesBinding? = null
    private val binding get() = requireNotNull(_binding)

    private val adapter = NotesAdapter(
        onClick = { note -> openEditor(note.id) },
        onLongClick = { note -> showActions(note) },
    )

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        _binding = FragmentNotesBinding.bind(view)

        binding.toolbar.setupBackButtonForNavController()
        binding.toolbar.inflateMenu(R.menu.notes_menu)
        binding.toolbar.setOnMenuItemClickListener { item ->
            if (item.itemId == R.id.sort_item) {
                viewModel.cycleSort()
                updateSortTitle()
                true
            } else {
                false
            }
        }

        updateSortTitle()

        binding.searchInput.doAfterTextChanged { text ->
            viewModel.setQuery(text?.toString().orEmpty())
        }

        binding.recycler.layoutManager = LinearLayoutManager(requireContext())
        binding.recycler.adapter = adapter

        binding.addButton.setOnClickListener { openEditor(null) }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.notes.collect { notes ->
                    // A failing frame (a transient DB error while the list is being replaced)
                    // must not take the screen - and the app - down with it
                    runCatching {
                        adapter.submitList(notes)
                        renderEmpty(notes.size)

                        // The count makes the list self-describing (and, while searching,
                        // proves the query actually ran even when the rows look the same)
                        binding.toolbar.title = "${getString(Strings.notes)} (${notes.size})"

                        binding.toolbar.subtitle = if (viewModel.searching) {
                            getString(Strings.notes_found_count, notes.size)
                        } else {
                            null
                        }
                    }.onFailure { throwable ->
                        if (throwable is CancellationException) throw throwable

                        Timber.w(throwable, "Failed to render notes")
                    }
                }
            }
        }
    }

    override fun onDestroyView() {
        binding.recycler.adapter = null
        _binding = null

        super.onDestroyView()
    }

    private fun updateSortTitle() {
        val title = when (viewModel.currentSort) {
            NotesSort.UPDATED -> Strings.sort_updated
            NotesSort.CREATED -> Strings.sort_created
            NotesSort.TITLE -> Strings.sort_title
        }

        binding.toolbar.menu.findItem(R.id.sort_item)?.title = getString(Strings.sort_by) + ": " + getString(title)
    }

    private fun renderEmpty(count: Int) {
        binding.empty.isVisible = count == 0

        if (count == 0) {
            binding.empty.setText(
                if (viewModel.searching) Strings.notes_empty_search else Strings.notes_empty,
            )
        }
    }

    private fun showActions(note: NoteSummary) {
        val context = context ?: return

        // Host-owned callback dialog: a plain AlertDialog vanished on rotation, and its captured
        // fragment instance no longer owned a view
        context.showCallbackDialog(
            tag = "note_actions_${note.id}",
            configure = { dialogContext, _, builder ->
                builder.setItems(
                    arrayOf(
                        dialogContext.getString(Strings.edit),
                        dialogContext.getString(Strings.copy_note),
                        dialogContext.getString(Strings.delete),
                    ),
                ) { _, which ->
                    val fragment = dialogContext.currentFragment<NotesFragment>() ?: return@setItems

                    when (which) {
                        0 -> fragment.openEditor(note.id)
                        1 -> fragment.copyNote(note.id)
                        else -> fragment.showAreYouSureDeleteDialog { fragment.viewModel.delete(note.id) }
                    }
                }
            },
        )
    }

    private fun copyNote(noteId: Long) {
        val context = context ?: return

        // One row read on demand: the list only keeps previews, so the body is fetched when
        // the user actually copies it
        viewLifecycleOwner.lifecycleScope.launch {
            val note = runCatching { getNoteOnceUseCase(noteId) }.getOrNull() ?: return@launch

            // copyText() applies the clipboard cap and tells the user when it had to trim:
            // setPrimaryClip() on a multi-megabyte note throws TransactionTooLargeException
            context.copyText(if (note.title.isBlank()) note.body else "${note.title}\n\n${note.body}")
        }
    }

    private fun openEditor(noteId: Long?) {
        findNavController().navigate(
            resId = Directions.action_notesFragment_to_noteEditFragment,
            args = bundleOf("noteId" to (noteId ?: -1L)),
        )
    }
}
