package com.f0x1d.logfox.feature.crashes.presentation.details

import com.f0x1d.logfox.feature.crashes.api.model.AppCrash

internal data class CrashDetailsViewState(
    val crash: AppCrash?,
    val crashLog: String?,
    val blacklisted: Boolean?,
    val wrapCrashLogLines: Boolean,
    val useSeparateNotificationsChannelsForCrashes: Boolean,
    val textSize: Int,
    val mappingAvailable: Boolean,
    val searchQuery: String,
    val searchMatchRanges: List<IntRange>,
    val diagnosisText: String?,
    val loaded: Boolean,
)
