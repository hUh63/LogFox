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

    /** Reads the persisted search history (SharedPreferences, on the IO dispatcher). */
    data object LoadHistory : SearchLogsSideEffect

    /** Appends "the user searched this" to the history. */
    data class SaveHistoryEntry(val query: String, val mode: LogSearchMode) : SearchLogsSideEffect

    data object ClearHistory : SearchLogsSideEffect

    // UI side effects - handled by Fragment
    data object Dismiss : SearchLogsSideEffect, ReliableSideEffect
}
