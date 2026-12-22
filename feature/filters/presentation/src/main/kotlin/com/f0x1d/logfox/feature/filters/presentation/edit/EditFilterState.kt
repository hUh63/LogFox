package com.f0x1d.logfox.feature.filters.presentation.edit

import com.f0x1d.logfox.feature.filters.api.model.UserFilter

internal data class EditFilterState(
    val filter: UserFilter?,
    val name: String?,
    val including: Boolean,
    val enabled: Boolean,
    val enabledLogLevels: List<Boolean>,
    val uid: String?,
    val pid: String?,
    val tid: String?,
    val packageName: String?,
    val tag: String?,
    val content: String?,
    val tagRegex: Boolean,
    val contentRegex: Boolean,
    // Flipped to true by the reducer on any edit; used to confirm before discarding unsaved changes.
    val isDirty: Boolean = false,
    /**
     * Tag suggestions for the tag field: the most frequent tags of the current log buffer,
     * computed off the main thread when the screen opens. Empty means "no candidates" and the
     * field does not show a drop down at all.
     */
    val tagSuggestions: List<String> = emptyList(),
)
