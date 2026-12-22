package com.f0x1d.logfox.feature.crashes.api.model

/**
 * A bounded window of the per-package crash groups (newest crash of a package plus its count)
 * plus whether more packages exist past it.
 */
data class AppCrashesGroupsWindow(
    val groups: List<AppCrashesCount>,
    val hasMore: Boolean,
)
