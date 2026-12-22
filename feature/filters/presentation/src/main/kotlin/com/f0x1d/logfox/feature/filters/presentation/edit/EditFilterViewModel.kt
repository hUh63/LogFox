package com.f0x1d.logfox.feature.filters.presentation.edit

import com.f0x1d.logfox.core.tea.BaseStoreViewModel
import com.f0x1d.logfox.feature.apps.picker.api.AppsPickerResultHandler
import com.f0x1d.logfox.feature.apps.picker.api.InstalledApp
import com.f0x1d.logfox.feature.filters.presentation.edit.di.EditFilterArgs
import com.f0x1d.logfox.feature.logging.api.model.LogLevel
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject

@HiltViewModel
internal class EditFilterViewModel @Inject constructor(
    args: EditFilterArgs,
    reducer: EditFilterReducer,
    effectHandler: EditFilterEffectHandler,
    viewStateMapper: EditFilterViewStateMapper,
) : BaseStoreViewModel<EditFilterViewState, EditFilterState, EditFilterCommand, EditFilterSideEffect>(
    initialState = args.toInitialState(),
    reducer = reducer,
    effectHandlers = listOf(effectHandler),
    viewStateMapper = viewStateMapper,
    initialSideEffects = buildList {
        if (args.hasValidFilterId) {
            add(EditFilterSideEffect.LoadFilter(args.filterId))
        }

        // Tag candidates come from the current log buffer: computed once, off the main thread,
        // and the tag field shows them only when there is at least one
        add(EditFilterSideEffect.LoadTagSuggestions)
    },
),
    AppsPickerResultHandler {

    override fun onAppSelected(app: InstalledApp): Boolean {
        // The package name is known right away, the uid (and a likely pid) is resolved by the
        // effect handler - it needs the package manager, /proc and the log buffer, which the
        // view model cannot touch on the main thread
        send(EditFilterCommand.ResolveApp(app.packageName))
        return true
    }
}

private fun EditFilterArgs.toInitialState(): EditFilterState {
    val enabledLogLevels = MutableList(LogLevel.entries.size) { false }
    if (hasInitialData && level != null && level >= 0 && level < LogLevel.entries.size) {
        enabledLogLevels[level] = true
    }

    return EditFilterState(
        filter = null,
        name = null,
        including = true,
        enabled = true,
        enabledLogLevels = enabledLogLevels,
        uid = uid,
        pid = pid,
        tid = tid,
        packageName = packageName,
        tag = tag,
        content = content,
        tagRegex = false,
        contentRegex = false,
        // Fields prefilled from a log line count as unsaved changes, so backing out prompts to
        // discard; a blank new filter starts clean. An existing filter loads via FilterLoaded,
        // which resets isDirty to false.
        isDirty = hasInitialData,
    )
}
