package com.f0x1d.logfox.feature.logging.api.domain

/**
 * Publishes the current buffer snapshot to the UI when it changed.
 *
 * Exists so that "publish the buffer to the UI" and [ClearLogsUseCase] run under the same lock:
 * the periodic publisher used to take its snapshot outside any lock and could write a pre-clear
 * snapshot back right after the clear, so the cleared lines flickered back for one tick (and the
 * session generation went backwards with them).
 */
interface PublishLogsUseCase {
    suspend operator fun invoke()
}
