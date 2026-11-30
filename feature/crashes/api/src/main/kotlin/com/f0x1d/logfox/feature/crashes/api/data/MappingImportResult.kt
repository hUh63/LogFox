package com.f0x1d.logfox.feature.crashes.api.data

/**
 * Outcome of importing a mapping file. Failures carry enough detail for the UI to explain
 * *why* the file was rejected instead of a generic "could not read".
 */
sealed interface MappingImportResult {

    data object Success : MappingImportResult

    data class Failure(
        val reason: Reason,
        /** Size limit in bytes, filled for [Reason.TOO_LARGE]. */
        val maxBytes: Long = 0,
        /** Method limit, filled for [Reason.TOO_MANY_METHODS]. */
        val maxMethods: Int = 0,
    ) : MappingImportResult

    enum class Reason {
        /** Larger than the configured maximum. */
        TOO_LARGE,

        /** Parsed fine but contains more methods than the index supports. */
        TOO_MANY_METHODS,

        /** No `original -> obfuscated:` line at all, so it is not a mapping file. */
        NOT_A_MAPPING,

        /** The content resolver could not open it, or an I/O error occurred. */
        UNREADABLE,
    }
}
