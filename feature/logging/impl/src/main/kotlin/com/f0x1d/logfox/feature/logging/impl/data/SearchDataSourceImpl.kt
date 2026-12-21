package com.f0x1d.logfox.feature.logging.impl.data

import com.f0x1d.logfox.feature.logging.api.model.LogSearchMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
internal class SearchDataSourceImpl @Inject constructor() : SearchDataSource {
    private val mutableQuery = MutableStateFlow<String?>(null)
    private val mutableCaseSensitive = MutableStateFlow(false)
    private val mutableSearchMode = MutableStateFlow(LogSearchMode.NORMAL)

    override val query: StateFlow<String?> get() = mutableQuery.asStateFlow()
    override val caseSensitive: StateFlow<Boolean> get() = mutableCaseSensitive.asStateFlow()
    override val searchMode: StateFlow<LogSearchMode> get() = mutableSearchMode.asStateFlow()

    // StateFlow assignment is thread-safe; the dispatcher hop on every keystroke was pure overhead
    override suspend fun updateQuery(query: String?) {
        mutableQuery.update { query }
    }

    override suspend fun updateCaseSensitive(caseSensitive: Boolean) {
        mutableCaseSensitive.update { caseSensitive }
    }

    override suspend fun updateSearchMode(mode: LogSearchMode) {
        mutableSearchMode.update { mode }
    }
}
