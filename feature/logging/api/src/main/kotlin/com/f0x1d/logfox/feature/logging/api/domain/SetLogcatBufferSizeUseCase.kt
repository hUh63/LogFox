package com.f0x1d.logfox.feature.logging.api.domain

/**
 * Resizes logcat's ring buffers with `logcat -b <buffers> -G <size>K` and verifies the result by
 * reading the sizes back - `-G` reports success on some devices without the value sticking.
 */
interface SetLogcatBufferSizeUseCase {

    /**
     * @param buffers buffer names to resize (`main`, `system`, `crash`); empty means all
     * [DEFAULT_BUFFERS].
     * @param sizeKiB target size per buffer in KiB.
     */
    suspend operator fun invoke(buffers: List<String>, sizeKiB: Int): Result<Unit>

    companion object {
        /** The three buffers every modern device has; `logcat -g` may list more. */
        val DEFAULT_BUFFERS = listOf("main", "system", "crash")

        /** The kernel rounds the requested size, so an exact match cannot be demanded. */
        const val TOLERANCE_KIB = 1
    }
}
