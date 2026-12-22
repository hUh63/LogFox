package com.f0x1d.logfox.feature.crashes.presentation.appcrashes

import com.f0x1d.logfox.feature.crashes.api.model.AppCrashesCount

internal data class AppCrashesState(
    val packageName: String,
    val appName: String?,
    val crashes: List<AppCrashesCount>,

    /** False until the first snapshot arrives, so the empty state is not shown while loading. */
    val loaded: Boolean = false,
)
