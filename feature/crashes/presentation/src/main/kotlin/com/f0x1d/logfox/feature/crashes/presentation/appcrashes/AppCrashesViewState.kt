package com.f0x1d.logfox.feature.crashes.presentation.appcrashes

import com.f0x1d.logfox.feature.crashes.presentation.common.model.AppCrashesCountItem

internal data class AppCrashesViewState(
    val packageName: String,
    val appName: String?,
    val crashes: List<AppCrashesCountItem>,

    /** False while the first snapshot is still on its way. */
    val loaded: Boolean,

    /** The database answered with rows past the loaded window: the list can still grow. */
    val hasMore: Boolean = false,

    /** The next page of the window is on its way. */
    val loadingMore: Boolean = false,
)
