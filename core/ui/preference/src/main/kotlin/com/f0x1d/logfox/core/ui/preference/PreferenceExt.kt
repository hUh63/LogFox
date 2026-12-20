package com.f0x1d.logfox.core.ui.preference

import android.content.Context
import androidx.preference.Preference
import com.f0x1d.logfox.core.ui.dialog.databinding.DialogTextBinding
import com.f0x1d.logfox.core.ui.dialog.showCallbackDialog
import com.f0x1d.logfox.core.ui.dialog.showEditTextDialog
import com.f0x1d.logfox.feature.strings.Strings
import com.google.android.material.dialog.MaterialAlertDialogBuilder

fun Preference.setupAsEditTextPreference(
    setupViews: (DialogTextBinding) -> Unit,
    setupDialog: MaterialAlertDialogBuilder.() -> Unit,
    get: () -> String?,
    save: (Context, String?) -> Unit,
) = setOnPreferenceClickListener {
    context.showEditTextDialog(
        title = title,
        initialText = get(),
        setupViews = setupViews,
        setupDialog = setupDialog,
        onSave = save,
    )
    return@setOnPreferenceClickListener true
}

fun Preference.setupAsListPreference(
    setupDialog: MaterialAlertDialogBuilder.() -> Unit,
    items: Array<String>,
    selected: (Context) -> Int,
    onSelected: (Context, Int) -> Unit,
) = setOnPreferenceClickListener {
    context.showCallbackDialog(
        tag = "list_preference_$title",
        // The dialog's own context, not the one captured when the preference was clicked: after
        // a rotation the captured context belongs to the destroyed activity, currentFragment()
        // on it returned null (wrong radio item highlighted, click did nothing).
        configure = { dialogContext, _, builder ->
            builder
                .setTitle(title)
                .setSingleChoiceItems(items, selected(dialogContext)) { dialog, which ->
                    dialog.cancel()
                    onSelected(dialogContext, which)
                }
                .setPositiveButton(Strings.close, null)
                .apply(setupDialog)
        },
    )
    return@setOnPreferenceClickListener true
}
