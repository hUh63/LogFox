package com.f0x1d.logfox.feature.crashes.api.domain

import com.f0x1d.logfox.feature.crashes.api.model.AppCrashesCount
import kotlinx.coroutines.flow.Flow

/**
 * Streams one entry per package (newest crash + count), aggregated by the database.
 */
fun interface GetAllCrashesGroupsFlowUseCase {
    operator fun invoke(): Flow<List<AppCrashesCount>>
}
