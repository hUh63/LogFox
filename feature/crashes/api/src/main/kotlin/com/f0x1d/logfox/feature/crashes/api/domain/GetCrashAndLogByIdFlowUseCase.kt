package com.f0x1d.logfox.feature.crashes.api.domain

import com.f0x1d.logfox.feature.crashes.api.model.AppCrash
import kotlinx.coroutines.flow.Flow

/**
 * One crash record plus its log text in two forms:
 *
 * @property crash the stored crash row
 * @property log the log formatted with the user's current display settings (what the details
 *   screen shows; may be null when the log file is gone)
 * @property rawLog the original log text as written by the collector, independent of display
 *   settings (what the diagnosis / MCP report must analyse; null when the file is gone)
 */
data class CrashLogBundle(
    val crash: AppCrash,
    val log: String?,
    val rawLog: String?,
)

interface GetCrashAndLogByIdFlowUseCase {
    suspend operator fun invoke(id: Long): Flow<CrashLogBundle?>
}
