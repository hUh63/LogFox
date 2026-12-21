package com.f0x1d.logfox.feature.logging.presentation.search

import com.f0x1d.logfox.core.tea.ReliableSideEffect
import com.f0x1d.logfox.feature.logging.api.model.LogSearchMode

internal sealed interface SearchLogsSideEffect {
    // Business logic side effects - handled by EffectHandler
    data object LoadQuery : SearchLogsSideEffect

    data class SaveQuery(val query: String?) : SearchLogsSideEffect

    data object LoadCaseSensitive : SearchLogsSideEffect

    data class SaveCaseSensitive(val caseSensitive: Boolean) : SearchLogsSideEffect

    data object LoadSearchMode : SearchLogsSideEffect

    data class SaveSearchMode(val mode: LogSearchMode) : SearchLogsSideEffect

    // UI side effects - handled by Fragment
    data object Dismiss : SearchLogsSideEffect, ReliableSideEffect
}
