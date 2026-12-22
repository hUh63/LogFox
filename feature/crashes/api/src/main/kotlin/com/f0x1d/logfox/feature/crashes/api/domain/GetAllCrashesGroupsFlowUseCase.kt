package com.f0x1d.logfox.feature.crashes.api.domain

import com.f0x1d.logfox.feature.crashes.api.model.AppCrashesGroupsWindow
import kotlinx.coroutines.flow.Flow

/**
 * Streams one entry per package (newest crash + count), aggregated by the database.
 *
 * The read is a window of at most [limit] packages: the list loads one page at first and widens
 * the window when the user reaches its end, instead of grouping the whole history on every write.
 */
fun interface GetAllCrashesGroupsFlowUseCase {
    operator fun invoke(limit: Int): Flow<AppCrashesGroupsWindow>
}
