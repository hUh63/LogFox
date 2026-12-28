package com.f0x1d.logfox.feature.logging.api.domain

/**
 * Resizes logcat's ring buffers with `logcat -G <size>K` and verifies the result by reading the
 * sizes back - `-G` reports success on some devices without the value sticking.
 *
 * `-G` is applied globally first (the AOSP `logd` command resizes the ring buffers as a group),
 * then per buffer (`logcat -b <name> -G ...`) for every buffer that is still at its old size.
 * The returned map carries the sizes actually observed afterwards.
 */
interface SetLogcatBufferSizeUseCase {

    /**
     * @param buffers buffer names to resize (`main`, `system`, `crash`); empty means all
     * [DEFAULT_BUFFERS].
     * @param sizeKiB target size per buffer in KiB.
     * @return the buffer sizes read back after the change.
     */
    suspend operator fun invoke(buffers: List<String>, sizeKiB: Int): Result<Map<String, Int>>

    companion object {
        /** The three buffers every modern device has; `logcat -g` may list more. */
        val DEFAULT_BUFFERS = listOf("main", "system", "crash")

        /** The kernel/logd rounds the requested size, so an exact match cannot be demanded. */
        const val TOLERANCE_KIB = 1
    }
}
