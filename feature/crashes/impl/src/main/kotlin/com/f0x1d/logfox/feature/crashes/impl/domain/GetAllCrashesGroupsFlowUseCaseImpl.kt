package com.f0x1d.logfox.feature.crashes.impl.domain

import com.f0x1d.logfox.feature.crashes.api.data.CrashesRepository
import com.f0x1d.logfox.feature.crashes.api.domain.GetAllCrashesGroupsFlowUseCase
import com.f0x1d.logfox.feature.crashes.api.model.AppCrashesGroupsWindow
import kotlinx.coroutines.flow.Flow
import javax.inject.Inject

internal class GetAllCrashesGroupsFlowUseCaseImpl @Inject constructor(
    private val repository: CrashesRepository,
) : GetAllCrashesGroupsFlowUseCase {

    override fun invoke(limit: Int): Flow<AppCrashesGroupsWindow> = repository.getGroupsWindowAsFlow(limit)
}
