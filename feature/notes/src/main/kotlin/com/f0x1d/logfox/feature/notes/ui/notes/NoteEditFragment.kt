package com.f0x1d.logfox.feature.notes.ui.notes

import android.content.ClipboardManager
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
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

private const val MAX_BODY_CHARS = 1_000_000
private const val MAX_SAVED_DRAFT_CHARS = 64_000
private const val STATE_KEY_TITLE = "note_edit_title"
private const val STATE_KEY_BODY = "note_edit_body"

@AndroidEntryPoint
internal class NoteEditFragment : Fragment(R.layout.fragment_note_edit) {

    private val viewModel by viewModels<NoteEditViewModel>()

    private var _binding: FragmentNoteEditBinding? = null
    private val binding get() = requireNotNull(_binding)

    // Guards against the async load overwriting what the user already typed
    private var prefilled = false
    private var userEdited = false
    private var isPrefilling = false

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        _binding = FragmentNoteEditBinding.bind(view)

        // EditText turns freezesText on by default, so a multi-MB crash log pasted here (or
        // loaded from "Save as note") went into the saved-instance Bundle and triggered
        // TransactionTooLargeException on rotation. Only the bounded draft in
        // onSaveInstanceState may travel through the Bundle.
        binding.bodyInput.freezesText = false

        // Restore only a bounded draft; a very long note is reloaded from the database instead.
        val hasSavedDraft = savedInstanceState?.containsKey(STATE_KEY_BODY) == true
        prefilled = hasSavedDraft

        if (hasSavedDraft) {
            binding.titleInput.setText(savedInstanceState?.getString(STATE_KEY_TITLE).orEmpty())
            binding.bodyInput.setText(savedInstanceState?.getString(STATE_KEY_BODY).orEmpty())
        }

        val editWatcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (!isPrefilling) userEdited = true
            }
        }
        binding.titleInput.addTextChangedListener(editWatcher)
        binding.bodyInput.addTextChangedListener(editWatcher)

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
            val separatorLength = if (needsNewline) 1 else 0

            // Never truncate the user's existing text: refuse a paste that would exceed the
            // generous cap and tell the user explicitly why nothing was added.
            if (body.length + separatorLength + text.length > MAX_BODY_CHARS) {
                showMessage(getString(R.string.note_paste_too_large, MAX_BODY_CHARS))
                return@setOnClickListener
            }

            binding.bodyInput.setText(
                buildString {
                    append(body)
                    if (needsNewline) append('\n')
                    append(text)
                },
            )
            binding.bodyInput.setSelection(binding.bodyInput.text?.length ?: 0)

            if ((binding.bodyInput.text?.length ?: 0) > MAX_SAVED_DRAFT_CHARS) {
                showMessage(R.string.note_very_large_warning)
            }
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

                    val hasUserContent = userEdited ||
                        !binding.titleInput.text.isNullOrBlank() ||
                        !binding.bodyInput.text.isNullOrBlank()

                    if (hasUserContent) {
                        // The asynchronous load must never clobber text the user already typed
                        prefilled = true
                        return@collect
                    }

                    prefilled = true
                    isPrefilling = true
                    try {
                        binding.titleInput.setText(note.title)
                        binding.bodyInput.setText(note.body)
                    } finally {
                        isPrefilling = false
                    }
                    userEdited = false

                    if (note.body.length > MAX_SAVED_DRAFT_CHARS) {
                        showMessage(R.string.note_very_large_warning)
                    }
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)

        // Only a bounded draft goes into the Bundle (never a multi-MB crash log). The title is
        // bounded (200 chars) and saved independently so a large body never drops the title too.
        outState.putString(STATE_KEY_TITLE, _binding?.titleInput?.text?.toString().orEmpty())
        val body = _binding?.bodyInput?.text?.toString().orEmpty()
        if (body.length <= MAX_SAVED_DRAFT_CHARS) {
            outState.putString(STATE_KEY_BODY, body)
        }
    }

    /** A snackbar instead of a toast: it can be read slowly and does not block the editor. */
    private fun showMessage(messageRes: Int) = showMessage(getString(messageRes))

    private fun showMessage(message: CharSequence) {
        val root = _binding?.root ?: return

        Snackbar.make(root, message, Snackbar.LENGTH_LONG).show()
    }

    override fun onDestroyView() {
        _binding = null

        super.onDestroyView()
    }
}
