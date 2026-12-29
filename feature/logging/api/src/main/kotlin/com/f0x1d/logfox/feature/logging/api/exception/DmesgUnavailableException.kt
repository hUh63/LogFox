package com.f0x1d.logfox.feature.logging.api.exception

/**
 * Why the kernel ring buffer could not be read.
 *
 * The reason is separated from the raw shell message on purpose: `dmesg` prints things like
 * "dmesg: klogctl: Permission denied" on stderr, which is useful in logcat but useless (and
 * scary) on screen. The UI maps the reason to a localized explanation instead.
 */
enum class DmesgUnavailableReason {
    /** The shell is not allowed to read /dev/kmsg or call klogctl (no root / Shizuku). */
    PERMISSION,

    /**
     * Only shell-based backends (plain shell, Shizuku, wireless ADB - all uid 2000) were
     * available and SELinux/Android refused klogctl to that uid. Reading the kernel ring buffer
     * is impossible from them on Android 10+; root is required.
     */
    SHELL_RESTRICTED,

    /** The command ran but produced nothing. */
    EMPTY,

    /** `dmesg` binary missing, timed out, or failed for another reason. */
    OTHER,
}

/**
 * Thrown when `dmesg` could not be read - on most devices the kernel ring buffer is only
 * readable by root (or through Shizuku), so a plain shell returns "Permission denied".
 */
class DmesgUnavailableException(
    val reason: DmesgUnavailableReason = DmesgUnavailableReason.OTHER,
    message: String? = null,
) : Exception(message ?: reason.name) {

    constructor(message: String?) : this(DmesgUnavailableReason.OTHER, message)
}
