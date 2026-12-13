package com.f0x1d.logfox.feature.crashes.impl.domain

import com.f0x1d.logfox.feature.crashes.api.data.CrashesRepository
import com.f0x1d.logfox.feature.crashes.api.domain.GetAllCrashesGroupsFlowUseCase
import javax.inject.Inject

internal class GetAllCrashesGroupsFlowUseCaseImpl @Inject constructor(
    private val repository: CrashesRepository,
) : GetAllCrashesGroupsFlowUseCase {

    override fun invoke() = repository.getGroupsAsFlow()
}
