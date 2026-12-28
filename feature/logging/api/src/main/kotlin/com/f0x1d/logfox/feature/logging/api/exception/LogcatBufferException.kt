package com.f0x1d.logfox.feature.logging.api.exception

/**
 * Why a logcat ring buffer read/write failed.
 *
 * Like [DmesgUnavailableReason] the reason is kept apart from the raw shell message: shells
 * print things like «failed to set log size: Operation not permitted» which is useful in logs
 * but meaningless (and scary) in a dialog. The UI maps [PERMISSION] to an explanation with the
 * next step (pick a Root / Shizuku / ADB terminal) instead of showing the shell text alone.
 */
enum class LogcatBufferFailure {
    /** The active terminal is not allowed to resize (or even list) logd's buffers. */
    PERMISSION,

    /** The command ran but no buffer line could be parsed. */
    EMPTY,

    /** `logcat` missing, timed out, unsupported terminal, or another failure. */
    OTHER,
}

/** Thrown when `logcat -g` / `logcat -G` could not do its job through the selected terminal. */
class LogcatBufferException(
    val reason: LogcatBufferFailure = LogcatBufferFailure.OTHER,
    message: String? = null,
) : Exception(message ?: reason.name) {

    constructor(message: String?) : this(LogcatBufferFailure.OTHER, message)
}
