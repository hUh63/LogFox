package com.f0x1d.logfox.feature.crashes.api.domain

import com.f0x1d.logfox.feature.crashes.api.model.AppCrash
import com.f0x1d.logfox.feature.crashes.api.model.AppCrashesQuery
import com.f0x1d.logfox.feature.crashes.api.model.AppCrashesQueryResult
import com.f0x1d.logfox.feature.crashes.api.model.AppCrashesWindow
import kotlinx.coroutines.flow.Flow

/**
 * The read side of the crash list.
 *
 * [invoke] stays the unbounded flow (the per-app screen needs every crash of one package); the
 * paged reads below are what the crashes list and the MCP `crashes` tool use, so that listing
 * crashes never pulls the whole table into memory.
 */
interface GetAllCrashesFlowUseCase {
    /** All crashes, or only [packageName]'s when it is given. */
    operator fun invoke(packageName: String? = null): Flow<List<AppCrash>>

    /**
     * Live window of the crashes whose package or app name contains [query], at most [limit]
     * rows, plus whether more rows exist past it. Filter and cap run in SQLite.
     */
    fun searchAsFlow(query: String, limit: Int): Flow<AppCrashesWindow>

    /** One filtered page of the stored crashes plus the matched and stored totals. */
    suspend fun query(query: AppCrashesQuery): AppCrashesQueryResult
}
