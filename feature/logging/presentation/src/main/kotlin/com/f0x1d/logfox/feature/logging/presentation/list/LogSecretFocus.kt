package com.f0x1d.logfox.feature.logging.presentation.list

import com.f0x1d.logfox.feature.logging.api.model.LogLine
import com.f0x1d.logfox.nativebridge.LogFoxNative

/**
 * "Only credentials / secrets" filter: keeps lines that carry a JWT, a hex digest, or a
 * labelled secret value (password / token / api key / authorization ...).
 *
 * Implemented as a bounded set of precompiled patterns evaluated per line (no allocation per
 * line beyond the regex engine state) so the incremental list mapper and copy/export see the
 * exact same lines.
 */
internal object LogSecretFocus {

    /** Three dot-separated base64url segments starting with a JSON header (`eyJ`). */
    private val jwtRegex = Regex("eyJ[A-Za-z0-9_-]{6,}\\.[A-Za-z0-9_-]{6,}\\.[A-Za-z0-9_-]{6,}")

    /** 32..128 hex chars that look like MD5 / SHA-1 / SHA-224 / SHA-256 / SHA-384 / SHA-512. */
    private val hexDigestRegex = Regex("(?<![0-9a-fA-F])[0-9a-fA-F]{32,128}(?![0-9a-fA-F])")

    /** Label followed by a separator and a value of at least 4 non-space chars. */
    private val labeledSecretRegex = Regex(
        "(?i)(?:password|passwd|pwd|secret|token|apikey|api_key|authorization|private_?key|access_?key)" +
            "\\s*[=:]\\s*\\S{4,}",
    )

    /** High-entropy base64 blob of at least 40 chars (a key / cipher text pasted into a log). */
    private val longBase64Regex = Regex("(?<![A-Za-z0-9+/])[A-Za-z0-9+/]{40,}={0,2}(?![A-Za-z0-9+/=])")

    fun matches(line: LogLine): Boolean {
        val content = line.content
        if (content.length < 16) return false

        // One Rust pass replaces the four regex engines below on every line; null means the
        // native library is missing and the regex implementation keeps the same verdict.
        LogFoxNative.containsSecret(content)?.let { return it }

        // Cheap character guards run before each (much more expensive) regex
        if (content.contains("eyJ") && jwtRegex.containsMatchIn(content)) return true
        if ((content.indexOf('=') >= 0 || content.indexOf(':') >= 0) &&
            labeledSecretRegex.containsMatchIn(content)
        ) {
            return true
        }
        if (content.length >= 32 && hexDigestRegex.containsMatchIn(content)) return true
        if (content.length >= 40 && longBase64Regex.containsMatchIn(content)) return true

        return false
    }
}
