package com.f0x1d.logfox.core.ui.dialog

import android.app.Dialog
import android.content.Context
import android.content.ContextWrapper
import android.content.DialogInterface
import android.os.Bundle
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.CompoundButton
import android.widget.EditText
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.ViewModelProvider
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * An AlertDialog owned by the FragmentManager.
 *
 * Plain `MaterialAlertDialogBuilder(...).show()` dialogs are Activity-owned: a rotation
 * destroys them together with the typed text and the button listeners. A DialogFragment
 * survives in the FragmentManager, but its fields do NOT (the fragment instance is
 * recreated), so the dialog spec is kept in [DialogHostViewModel] and looked up by tag.
 * The widget state (typed text, switches) is stored in the saved-instance Bundle.
 */
class CallbackDialogFragment : DialogFragment() {

    private var savedWidgetState: Bundle? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        savedWidgetState = savedInstanceState
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val builder = MaterialAlertDialogBuilder(requireContext())
        spec()?.configure(requireContext(), savedInstanceState, builder)
        return builder.create()
    }

    override fun onStart() {
        super.onStart()

        // Process death: the spec is gone. An empty dialog would only block the UI.
        if (spec() == null) {
            dismissAllowingStateLoss()
            return
        }

        savedWidgetState?.let { restoreWidgetState(dialog?.window?.decorView, it) }
        savedWidgetState = null
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        saveWidgetState(dialog?.window?.decorView, outState)
    }

    override fun onDismiss(dialog: DialogInterface) {
        super.onDismiss(dialog)

        // On a configuration change DialogFragment.onDestroyView() detaches the dialog's
        // OnDismissListener before dismissing its internal dialog, so reaching here means the
        // dialog is finally gone (not being recreated). Dropping the spec releases the captured
        // lambdas, which may hold ViewModels or large data.
        arguments?.getString(KEY_TAG)?.let { key -> dialogHostViewModel()?.remove(key) }
    }

    private fun dialogHostViewModel(): DialogHostViewModel? {
        val activity = activity ?: return null
        return ViewModelProvider(activity).get(DIALOG_VM_KEY, DialogHostViewModel::class.java)
    }

    private fun spec(): DialogSpec? {
        val key = arguments?.getString(KEY_TAG) ?: return null
        return dialogHostViewModel()?.get(key)
    }

    companion object {
        const val KEY_TAG = "dialog_tag"

        private const val DIALOG_VM_KEY = "logfox_dialog_host"
    }
}

/**
 * Shows a retained dialog. The tag is also the key of its specification, so repeated taps
 * on the same action never stack two identical dialogs.
 */
fun Context.showCallbackDialog(
    tag: String,
    configure: (Context, Bundle?, MaterialAlertDialogBuilder) -> Unit,
) {
    // Preference (and any other themed) context is a ContextThemeWrapper, not the Activity.
    // `this as? FragmentActivity` was therefore null for every settings item, the dialog was
    // never shown and the item looked dead - picking the log backend, the theme, the text
    // size, renaming a filter from settings: none of them opened anything.
    val activity = findFragmentActivity()

    if (activity == null) {
        // Never silent: a missing dialog is indistinguishable from a broken button
        Log.e(DIALOG_LOG_TAG, "showCallbackDialog($tag): context is not a FragmentActivity: $this")

        return
    }

    val existing = activity.supportFragmentManager.findFragmentByTag(tag)

    if (existing is CallbackDialogFragment) {
        // Only a dialog that is actually on screen blocks a second one. A fragment left
        // behind by a failed/aborted show used to make this tag unreachable forever: every
        // later tap returned here and nothing ever appeared ("the setting does nothing")
        if (existing.dialog?.isShowing == true) return

        runCatching {
            // commitNow: the new dialog is shown right after, and a pending removal would
            // still be found by findFragmentByTag (two instances with the same tag)
            activity.supportFragmentManager.beginTransaction()
                .remove(existing)
                .commitNowAllowingStateLoss()
        }.onFailure { Log.w(DIALOG_LOG_TAG, "Failed to drop a stale dialog '$tag'", it) }
    } else if (existing != null) {
        Log.w(DIALOG_LOG_TAG, "A non-dialog fragment already uses the tag '$tag'")

        return
    }

    // Put the spec only after every early-return check: an aborted show must not replace the
    // spec of the dialog already on screen (or leak a large captured lambda).
    val host = ViewModelProvider(activity)
        .get(DIALOG_VM_KEY, DialogHostViewModel::class.java)
    host.put(tag, DialogSpec(configure))

    runCatching {
        CallbackDialogFragment()
            // core:ui:base cannot be imported here (it depends on the theme, which depends on
            // this module), so the single-string bundle is built inline
            .apply { arguments = Bundle(1).apply { putString(CallbackDialogFragment.KEY_TAG, tag) } }
            .show(activity.supportFragmentManager, tag)
    }.onFailure { error ->
        host.remove(tag)
        throw error
    }
}

/**
 * Finds the current (post-rotation) instance of a fragment for dialog callbacks.
 *
 * The whole fragment tree is searched, not only the activity's direct children: every screen
 * is hosted inside a NavHostFragment, whose fragments live in its childFragmentManager. Looking
 * only at `supportFragmentManager.fragments` therefore found just the NavHost (and the dialog
 * itself), so all dialog callbacks - pick a backend, confirm a deletion, rename a filter -
 * resolved to null and the tap silently did nothing.
 */
inline fun <reified T : androidx.fragment.app.Fragment> Context.currentFragment(): T? =
    findFragmentActivity()?.supportFragmentManager?.findAddedFragment(T::class.java)

/**
 * Unwraps ContextStyle/ContextWrapper chains (Preference contexts, themed contexts) to reach
 * the hosting [FragmentActivity]. Dialogs are shown through the activity's FragmentManager,
 * so every caller that only holds a wrapped Context must go through this first.
 */
fun Context.findFragmentActivity(): FragmentActivity? {
    var current: Context? = this
    var depth = 0

    while (current != null && depth++ < MAX_CONTEXT_WRAPPER_DEPTH) {
        if (current is FragmentActivity) return current

        val base = (current as? ContextWrapper)?.baseContext
        current = if (base === current) null else base
    }

    return null
}

fun <T : androidx.fragment.app.Fragment> androidx.fragment.app.FragmentManager.findAddedFragment(
    type: Class<T>,
): T? {
    // toList(): the manager must not be iterated while callbacks could modify it
    fragments.toList().forEach { fragment ->
        if (type.isInstance(fragment) && fragment.isAdded) return type.cast(fragment)

        val child = fragment.childFragmentManager

        if (child.fragments.isNotEmpty()) {
            child.findAddedFragment(type)?.let { return it }
        }
    }

    return null
}

private const val DIALOG_VM_KEY = "logfox_dialog_host"
private const val DIALOG_LOG_TAG = "LogFoxDialog"
private const val MAX_CONTEXT_WRAPPER_DEPTH = 16
private const val KEY_TEXT_PREFIX = "widget_text_"
private const val KEY_CHECKED_PREFIX = "widget_checked_"

private fun View.forEachWidget(block: (View) -> Unit) {
    if (id != View.NO_ID) block(this)
    if (this is ViewGroup) {
        for (index in 0 until childCount) getChildAt(index).forEachWidget(block)
    }
}

private const val MAX_SAVED_EDIT_TEXT_CHARS = 64_000

private fun saveWidgetState(root: View?, outState: Bundle) {
    root ?: return
    root.forEachWidget { view ->
        when (view) {
            // An unbounded note text in a saved-instance Bundle can trigger
            // TransactionTooLargeException on rotation. Drafts are kept by EditTextDialog;
            // only bounded widget text is restored from the Bundle.
            is EditText -> {
                val text = view.text
                if (text != null && text.length <= MAX_SAVED_EDIT_TEXT_CHARS) {
                    outState.putCharSequence(KEY_TEXT_PREFIX + view.id, text)
                }
            }
            is CompoundButton -> outState.putBoolean(KEY_CHECKED_PREFIX + view.id, view.isChecked)
        }
    }
}

private fun restoreWidgetState(root: View?, state: Bundle) {
    root ?: return
    root.forEachWidget { view ->
        val textKey = KEY_TEXT_PREFIX + view.id
        val checkedKey = KEY_CHECKED_PREFIX + view.id
        when {
            view is EditText && state.containsKey(textKey) -> {
                view.setText(state.getCharSequence(textKey))
                view.setSelection(view.text?.length ?: 0)
            }
            view is CompoundButton && state.containsKey(checkedKey) -> {
                view.isChecked = state.getBoolean(checkedKey)
            }
        }
    }
}
