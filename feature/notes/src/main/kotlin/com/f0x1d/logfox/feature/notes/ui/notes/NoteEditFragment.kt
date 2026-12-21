package com.f0x1d.logfox.feature.notes.ui.notes

import android.content.ClipboardManager
import android.os.Bundle
import android.view.View
import androidx.core.content.getSystemService
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.fragment.findNavController
import com.f0x1d.logfox.core.context.toast
import com.f0x1d.logfox.core.ui.view.setupBackButtonForNavController
import com.f0x1d.logfox.feature.notes.R
import com.f0x1d.logfox.feature.notes.databinding.FragmentNoteEditBinding
import com.f0x1d.logfox.feature.strings.Strings
import com.google.android.material.snackbar.Snackbar
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch

@AndroidEntryPoint
internal class NoteEditFragment : Fragment(R.layout.fragment_note_edit) {

    private val viewModel by viewModels<NoteEditViewModel>()

    private var _binding: FragmentNoteEditBinding? = null
    private val binding get() = requireNotNull(_binding)

    // Guards against the async load overwriting what the user already typed
    private var prefilled = false

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        _binding = FragmentNoteEditBinding.bind(view)

        // After a rotation (or process death) the EditTexts restore what the user typed; loading
        // the database copy over it threw the unsaved edits away. Prefill only on a fresh view.
        if (savedInstanceState != null) prefilled = true

        binding.toolbar.setupBackButtonForNavController()
        binding.toolbar.setTitle(if (viewModel.isNew) Strings.note_new else Strings.note_edit)

        binding.pasteButton.setOnClickListener {
            val clipboard = requireContext().getSystemService<ClipboardManager>()
            val text = clipboard?.primaryClip
                ?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)
                ?.coerceToText(requireContext())
                ?.toString()

            if (text.isNullOrEmpty()) {
                requireContext().toast(Strings.clipboard_empty)
                return@setOnClickListener
            }

            val body = binding.bodyInput.text?.toString().orEmpty()
            val needsNewline = body.isNotEmpty() && !body.endsWith("\n")

            binding.bodyInput.setText(
                buildString {
                    append(body)
                    if (needsNewline) append('\n')
                    append(text)
                },
            )
            binding.bodyInput.setSelection(binding.bodyInput.text?.length ?: 0)
        }

        binding.saveButton.setOnClickListener {
            viewModel.save(
                title = binding.titleInput.text?.toString().orEmpty(),
                body = binding.bodyInput.text?.toString().orEmpty(),
            )
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                // Collected from the live view: the save event may arrive after a rotation,
                // when the fragment that started the save is gone
                launch {
                    viewModel.noteEvents.collect { event ->
                        when (event) {
                            NoteEditEvent.Saved -> findNavController().popBackStack()

                            // The row this editor was opened for is gone: the text was stored as
                            // a new note, and the user has to be told instead of silently
                            // closing the editor. A toast, not a snackbar: the view that would
                            // host the snackbar is destroyed by the navigation right after it
                            NoteEditEvent.SavedAsNewNote -> {
                                requireContext().toast(Strings.note_saved_as_new)

                                findNavController().popBackStack()
                            }

                            // Nothing was written: the editor stays open with the text the user
                            // typed, so the attempt can be repeated
                            is NoteEditEvent.SaveFailed -> showMessage(event.messageRes)
                        }
                    }
                }

                viewModel.existing.collect { note ->
                    if (note == null || prefilled) return@collect

                    prefilled = true

                    binding.titleInput.setText(note.title)
                    binding.bodyInput.setText(note.body)
                }
            }
        }
    }

    /** A snackbar instead of a toast: it can be read slowly and does not block the editor. */
    private fun showMessage(messageRes: Int) {
        val root = _binding?.root ?: return

        Snackbar.make(root, messageRes, Snackbar.LENGTH_LONG).show()
    }

    override fun onDestroyView() {
        _binding = null

        super.onDestroyView()
    }
}
