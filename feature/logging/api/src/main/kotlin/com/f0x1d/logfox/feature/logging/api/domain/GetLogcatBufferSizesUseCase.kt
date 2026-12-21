package com.f0x1d.logfox.feature.logging.api.domain

/**
 * Reads the ring buffer sizes of the device with `logcat -g`.
 *
 * The result maps a buffer name (`main`, `system`, `crash`, ...) to its size in KiB. A failure
 * carries the reason as a readable message (no terminal access, `logcat` not answering, an
 * unexpected output format) so the settings screen can show it as-is.
 */
interface GetLogcatBufferSizesUseCase {
    suspend operator fun invoke(): Result<Map<String, Int>>
}
