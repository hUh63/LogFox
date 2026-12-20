package com.f0x1d.logfox.feature.logging.impl.data

import com.f0x1d.logfox.feature.logging.api.model.LogLine
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
internal class SelectedLogLinesDataSourceImpl @Inject constructor() : SelectedLogLinesDataSource {
    private val mutableLines = MutableStateFlow(emptyList<LogLine>())

    override val selectedLines: Flow<List<LogLine>> get() = mutableLines.asStateFlow()

    override suspend fun updateSelectedLines(selectedLines: List<LogLine>) {
        // No dispatcher hop and no defensive copy: the list is already immutable and the
        // previous withContext + toMutableList copied every selection change on a worker
        mutableLines.value = selectedLines
    }
}
