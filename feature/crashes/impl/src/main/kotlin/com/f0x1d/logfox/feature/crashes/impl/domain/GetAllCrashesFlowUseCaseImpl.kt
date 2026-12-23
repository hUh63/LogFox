package com.f0x1d.logfox.feature.crashes.impl.domain

import com.f0x1d.logfox.feature.crashes.api.data.CrashesRepository
import com.f0x1d.logfox.feature.crashes.api.domain.GetAllCrashesFlowUseCase
import com.f0x1d.logfox.feature.crashes.api.model.AppCrash
import com.f0x1d.logfox.feature.crashes.api.model.AppCrashesQuery
import com.f0x1d.logfox.feature.crashes.api.model.AppCrashesQueryResult
import com.f0x1d.logfox.feature.crashes.api.model.AppCrashesWindow
import kotlinx.coroutines.flow.Flow
import javax.inject.Inject

internal class GetAllCrashesFlowUseCaseImpl @Inject constructor(
    private val crashesRepository: CrashesRepository,
) : GetAllCrashesFlowUseCase {
    override fun invoke(packageName: String?): Flow<List<AppCrash>> =
        if (packageName == null) {
            crashesRepository.getAllAsFlow()
        } else {
            crashesRepository.getAllByPackageAsFlow(packageName)
        }

    override fun searchAsFlow(query: String, limit: Int): Flow<AppCrashesWindow> =
        crashesRepository.searchWindowAsFlow(query = query, limit = limit)

    override fun byPackageAsFlow(packageName: String, limit: Int): Flow<AppCrashesWindow> =
        crashesRepository.getByPackageWindowAsFlow(packageName = packageName, limit = limit)

    override suspend fun query(query: AppCrashesQuery): AppCrashesQueryResult =
        crashesRepository.query(query)
}
