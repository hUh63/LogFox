package com.f0x1d.logfox.feature.crashes.api.domain

import com.f0x1d.logfox.feature.crashes.api.model.AppCrash
import kotlinx.coroutines.flow.Flow

interface GetAllCrashesFlowUseCase {
    /** All crashes, or only [packageName]'s when it is given. */
    operator fun invoke(packageName: String? = null): Flow<List<AppCrash>>
}
