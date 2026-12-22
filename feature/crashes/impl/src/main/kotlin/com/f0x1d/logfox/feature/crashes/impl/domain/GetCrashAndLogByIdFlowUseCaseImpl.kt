package com.f0x1d.logfox.feature.crashes.impl.domain

import com.f0x1d.logfox.core.di.IODispatcher
import com.f0x1d.logfox.feature.crashes.api.data.CrashLogRepository
import com.f0x1d.logfox.feature.crashes.api.data.CrashesRepository
import com.f0x1d.logfox.feature.crashes.api.data.CrashesRetraceRepository
import com.f0x1d.logfox.feature.crashes.api.domain.CrashLogBundle
import com.f0x1d.logfox.feature.crashes.api.domain.GetCrashAndLogByIdFlowUseCase
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import javax.inject.Inject

internal class GetCrashAndLogByIdFlowUseCaseImpl @Inject constructor(
    private val crashesRepository: CrashesRepository,
    private val crashLogRepository: CrashLogRepository,
    private val crashesRetraceRepository: CrashesRetraceRepository,
    @IODispatcher private val ioDispatcher: CoroutineDispatcher,
) : GetCrashAndLogByIdFlowUseCase {
    override suspend fun invoke(id: Long): Flow<CrashLogBundle?> =
        crashesRepository.getByIdAsFlow(id)
            // Room invalidates the whole AppCrash table: without this any unrelated crash being
            // saved re-read and re-retraced this crash's (multi-megabyte) log file
            .distinctUntilChanged()
            .map { appCrash ->
            appCrash?.let {
                val rawLog = runCatching { crashLogRepository.readRawCrashLog(it) }.getOrNull()

                val log = runCatching {
                    val formatted = crashLogRepository
                        .readCrashLog(it)
                        .joinToString(separator = "\n")

                    // Deobfuscate the stack trace when a mapping.txt was imported (F0x1d/LogFox#264)
                    crashesRetraceRepository.retrace(formatted)
                }.getOrNull()

                CrashLogBundle(crash = it, log = log, rawLog = rawLog)
            }
            // Reading (and parsing) the crash log file is disk IO: keep it off the
            // main thread, a big log used to make the details screen unresponsive
        }.flowOn(ioDispatcher)
}
