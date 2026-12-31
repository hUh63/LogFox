package com.f0x1d.logfox.core.ui.dialog

import android.content.Context
import android.view.LayoutInflater
import android.view.inputmethod.InputMethodManager
import androidx.core.content.getSystemService
import androidx.core.widget.doAfterTextChanged
import com.f0x1d.logfox.core.ui.dialog.databinding.DialogTextBinding
import com.f0x1d.logfox.feature.strings.Strings
import com.google.android.material.dialog.MaterialAlertDialogBuilder

private const val DRAFTS_FILE_NAME = "dialog_drafts"
private const val DRAFT_KEY_PREFIX = "draft_"
private const val IME_SHOW_DELAY_MS = 100L

/**
 * A text dialog that keeps the typed text across process death.
 *
 * A DialogFragment is restored by the FragmentManager after process death, but its
 * specification (a lambda) is not, so the dialog closes itself and everything the user typed
 * is gone. The typed text is therefore mirrored into a one-shot draft while the dialog is
 * open: any normal exit (save/close) deletes it, so a leftover draft can only be the result
 * of the process being killed — and it is consumed (read + deleted) the next time this
 * dialog is actually shown.
 */
fun Context.showEditTextDialog(
    title: CharSequence?,
    initialText: String?,
    // Identifies the edited item for the draft. A dialog that edits one of many rows (a log
    // note) has a constant title, so the title alone made the draft of item A reappear as the
    // pre-filled text of item B after the process was killed with the dialog open.
    draftId: String? = null,
    setupViews: (DialogTextBinding) -> Unit = {},
    setupDialog: MaterialAlertDialogBuilder.() -> Unit = {},
    onSave: (Context, String?) -> Unit,
) {
    val tag = "edit_text_$title"
    val drafts = getSharedPreferences(DRAFTS_FILE_NAME, Context.MODE_PRIVATE)
    val draftKey = DRAFT_KEY_PREFIX + (draftId ?: tag)

    // Read only here. Deleting the draft must wait for configure(), because showCallbackDialog
    // can early-return (no FragmentActivity, a dialog with this tag is already showing) and
    // deleting before that would lose the text without ever showing the dialog.
    val draft = drafts.getString(draftKey, null)

    showCallbackDialog(
        tag = tag,
        configure = { context, _, builder ->
            drafts.edit().remove(draftKey).apply()

            // Inflate with the CURRENT context: an Activity-owned dialog recreated after a
            // rotation must not hold on to the destroyed Activity's inflater/theme.
            val dialogBinding = DialogTextBinding.inflate(LayoutInflater.from(context))
            setupViews(dialogBinding)
            dialogBinding.text.setText(draft ?: initialText)

            dialogBinding.text.doAfterTextChanged { text ->
                if (text.isNullOrEmpty()) {
                    drafts.edit().remove(draftKey).apply()
                } else {
                    drafts.edit().putString(draftKey, text.toString()).apply()
                }
            }

            var dismissed = false
            var focusRunnable: Runnable? = null
            var imeRunnable: Runnable? = null

            builder
                .setTitle(title)
                .setView(dialogBinding.root)
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    drafts.edit().remove(draftKey).apply()
                    onSave(context, dialogBinding.text.text?.toString())
                }
                .setNegativeButton(Strings.close) { _, _ ->
                    drafts.edit().remove(draftKey).apply()
                }
                // Back press / tapping outside also dismisses the dialog, and those paths
                // skipped the two buttons: the cancelled text stayed in the draft file and
                // came back the next time the same dialog was opened.
                .setOnDismissListener {
                    dismissed = true
                    focusRunnable?.let { dialogBinding.root.removeCallbacks(it) }
                    imeRunnable?.let { dialogBinding.text.removeCallbacks(it) }
                    focusRunnable = null
                    imeRunnable = null
                    drafts.edit().remove(draftKey).apply()
                }
                .apply(setupDialog)

            val requestFocus = Runnable {
                if (!dismissed && dialogBinding.root.isAttachedToWindow) {
                    dialogBinding.text.apply {
                        requestFocus()
                        setSelection(text?.length ?: 0)

                        imeRunnable = Runnable {
                            if (!dismissed && isAttachedToWindow) {
                                context.getSystemService<InputMethodManager>()?.showSoftInput(
                                    this,
                                    InputMethodManager.SHOW_IMPLICIT,
                                )
                            }
                        }.also { delayed ->
                            postDelayed(delayed, IME_SHOW_DELAY_MS)
                        }
                    }
                }
            }
            focusRunnable = requestFocus
            dialogBinding.root.post(requestFocus)
        },
    )
}
