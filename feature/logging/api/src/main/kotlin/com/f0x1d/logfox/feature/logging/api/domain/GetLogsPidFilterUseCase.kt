package com.f0x1d.logfox.feature.logging.api.domain

/**
 * Process id the log collector is limited to, read from the settings.
 *
 * Returns a positive pid, or `null` when the setting is empty or not a valid pid: in that case
 * every process is collected.
 */
interface GetLogsPidFilterUseCase {
    operator fun invoke(): Int?
}
