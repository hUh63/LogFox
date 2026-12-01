package com.f0x1d.logfox.feature.logging.api.exception

/**
 * Thrown when `dmesg` could not be read - on most devices the kernel ring buffer is only
 * readable by root (or through Shizuku), so a plain shell returns "Permission denied".
 */
class DmesgUnavailableException(message: String?) :
    Exception(message ?: "dmesg is not available")
