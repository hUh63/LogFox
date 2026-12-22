package com.f0x1d.logfox.feature.crashes.presentation.list

import com.f0x1d.logfox.feature.crashes.api.model.AppCrashesCount
import com.f0x1d.logfox.feature.preferences.api.CrashesSort

internal data class CrashesState(
    val crashes: List<AppCrashesCount>,
    val searchedCrashes: List<AppCrashesCount>,
    val currentSort: CrashesSort,
    val sortInReversedOrder: Boolean,
    val query: String?,

    /**
     * False until the first snapshot arrives. Without it the screen showed "no crashes yet"
     * for the frames between the store being created and the database answering, so an app with
     * hundreds of crashes opened on an empty-state placeholder.
     */
    val loaded: Boolean = false,
)
