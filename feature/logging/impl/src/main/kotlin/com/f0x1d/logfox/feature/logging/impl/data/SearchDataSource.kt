package com.f0x1d.logfox.feature.logging.impl.data

import com.f0x1d.logfox.feature.logging.api.model.LogSearchMode
import kotlinx.coroutines.flow.StateFlow

internal interface SearchDataSource {
    val query: StateFlow<String?>
    val caseSensitive: StateFlow<Boolean>
    val searchMode: StateFlow<LogSearchMode>

    suspend fun updateQuery(query: String?)
    suspend fun updateCaseSensitive(caseSensitive: Boolean)
    suspend fun updateSearchMode(mode: LogSearchMode)
}
