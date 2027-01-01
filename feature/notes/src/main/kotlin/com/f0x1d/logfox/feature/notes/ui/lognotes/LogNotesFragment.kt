package com.f0x1d.logfox.feature.notes.ui.lognotes

import android.os.Bundle
import android.view.View
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.f0x1d.logfox.core.context.toast
import com.f0x1d.logfox.core.copy.copyText
import com.f0x1d.logfox.core.recycler.setupForWholeListUpdates
import com.f0x1d.logfox.core.ui.dialog.currentFragment
import com.f0x1d.logfox.core.ui.dialog.showCallbackDialog
import com.f0x1d.logfox.core.ui.dialog.showAreYouSureClearDialog
import com.f0x1d.logfox.core.ui.dialog.showEditTextDialog
import com.f0x1d.logfox.core.ui.view.setThrottledClickListener
import com.f0x1d.logfox.core.ui.view.setupBackButtonForNavController
import com.f0x1d.logfox.feature.notes.R
import com.f0x1d.logfox.feature.notes.databinding.FragmentLogNotesBinding
import com.f0x1d.logfox.feature.notes.model.LogNote
import com.f0x1d.logfox.feature.strings.Strings
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Notes that were attached to single log lines.
 *
 * The list reads only SQLite-side previews; tap = load the full row by id and copy it,
 * long-press = a small action sheet (copy / edit / delete) keyed by id alone so no large
 * text is captured in a dialog spec across rotation.
 */
@AndroidEntryPoint
internal class LogNotesFragment : Fragment(R.layout.fragment_log_notes) {

    private val viewModel by viewModels<LogNotesViewModel>()

    private var _binding: FragmentLogNotesBinding? = null
    private val binding get() = requireNotNull(_binding)

    /** Last count put into the toolbar title; reset with the view. */
    private var renderedCount = -1

    private val adapter = LogNotesAdapter(
        onClick = { note -> copyToClipboard(note.id) },
        onLongClick = { note -> showActions(note.id) },
    )

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        _binding = FragmentLogNotesBinding.bind(view)

        renderedCount = -1

        binding.toolbar.setupBackButtonForNavController()
        binding.toolbar.inflateMenu(R.menu.log_notes_menu)

        // One dialog per tap: a fast double tap stacked a second "clear all" dialog
        binding.toolbar.menu.findItem(R.id.clear_all_item)?.setThrottledClickListener {
            showAreYouSureClearDialog { viewModel.clearAll() }
        }

        binding.searchInput.doAfterTextChanged { text ->
            viewModel.setQuery(text?.toString().orEmpty())
        }

        binding.recycler.layoutManager = LinearLayoutManager(requireContext())
        // Replaced as a whole per query: no layout pass per submission, no row cross-fade
        binding.recycler.setupForWholeListUpdates()
        binding.recycler.adapter = adapter

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.notes.collect { notes ->
                    // A failing frame (a transient DB error while the list is being replaced)
                    // must not take the screen - and the app - down with it
                    runCatching {
                        adapter.submitList(notes)
                        renderEmpty(notes.size)

                        // Only rebuilt when the count changed: the flow re-emits on every note
                        // edit and each of those allocated the same title again
                        if (notes.size != renderedCount) {
                            renderedCount = notes.size
                            binding.toolbar.title =
                                "${getString(Strings.log_notes)} ($renderedCount)"
                        }
                    }.onFailure { throwable ->
                        if (throwable is CancellationException) throw throwable

                        Timber.w(throwable, "Failed to render log notes")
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

    private fun renderEmpty(count: Int) {
        binding.empty.isVisible = count == 0

        if (count == 0) {
            binding.empty.setText(
                if (viewModel.searching) Strings.log_notes_empty_search else Strings.log_notes_empty,
            )
        }
    }

    private fun showActions(id: Long) {
        val context = context ?: return

        // Host-owned callback dialog: survives a rotation and resolves the current fragment.
        // Only the id is captured, never the full log line or note text.
        context.showCallbackDialog(
            tag = "log_note_actions_$id",
            configure = { dialogContext, _, builder ->
                builder.setItems(
                    arrayOf(
                        dialogContext.getString(Strings.copy_log_line),
                        dialogContext.getString(Strings.note_edit),
                        dialogContext.getString(Strings.delete),
                    ),
                ) { _, which ->
                    val fragment = dialogContext.currentFragment<LogNotesFragment>() ?: return@setItems

                    when (which) {
                        0 -> fragment.copyToClipboard(id)
                        1 -> fragment.editNote(id)
                        else -> fragment.viewModel.delete(id)
                    }
                }
            },
        )
    }

    private fun editNote(id: Long) {
        val context = context ?: return

        viewLifecycleOwner.lifecycleScope.launch {
            val note = runCatching { viewModel.getNote(id) }.getOrNull() ?: return@launch
            if (!isAdded || this@LogNotesFragment.context == null) return@launch

            context.showEditTextDialog(
                title = context.getString(Strings.note_edit),
                initialText = note.note,
                draftId = "log_note_${note.id}",
                onSave = { dialogContext, text ->
                    val trimmed = text.orEmpty().trim()

                    // Clearing the text used to do nothing at all: the dialog closed, the old text
                    // stayed and the edit was silently lost. It now removes the note and says so.
                    if (trimmed.isEmpty()) {
                        viewModel.delete(note.id)
                        dialogContext.toast(Strings.log_note_empty_deleted)
                    } else {
                        viewModel.updateNote(note.id, trimmed)
                    }
                },
            )
        }
    }

    private fun copyToClipboard(id: Long) {
        val context = context ?: return

        viewLifecycleOwner.lifecycleScope.launch {
            val note = runCatching { viewModel.getNote(id) }.getOrNull() ?: return@launch
            if (!isAdded || this@LogNotesFragment.context == null) return@launch

            context.copyText(formatCopyText(note))
        }
    }

    private fun formatCopyText(note: LogNote): String = buildString {
        append('[').append(note.level.letter).append("] ")

        if (note.tag.isNotEmpty()) {
            append(note.tag).append(": ")
        }

        append(note.content)
        append("\n\n")
        append(note.note)
    }
}
