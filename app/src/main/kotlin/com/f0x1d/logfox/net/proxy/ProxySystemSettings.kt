package com.f0x1d.logfox.net.proxy

import com.f0x1d.logfox.feature.terminals.api.base.Terminal
import com.f0x1d.logfox.feature.terminals.api.model.TerminalResult
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Reads and writes the system-wide HTTP proxy setting through a [Terminal] (root, Shizuku or
 * ADB), because `settings put global` is not available to a normal app.
 *
 * Every command is passed as separate arguments (`settings`, `put`, `global`, `http_proxy`,
 * `127.0.0.1:<port>`) instead of one shell string: the terminals hand the array straight to
 * the privileged shell, so nothing is re-tokenised and a value can never turn into a second
 * command.
 */
@Singleton
class ProxySystemSettings @Inject constructor() {

    /** Result of reading the current proxy: [value] is the raw `settings get` output. */
    data class ReadResult(val value: String?, val error: String?)

    /** The `http_proxy` value as reported by `settings get` (`null` when it was never set). */
    suspend fun read(terminal: Terminal): ReadResult = try {
        val result = terminal.executeNow("settings", "get", "global", "http_proxy")

        if (result.isSuccessful) {
            ReadResult(result.output.trim().ifEmpty { null }, null)
        } else {
            ReadResult(null, result.errorOutput.trim().ifEmpty { "exit code ${result.exitCode}" })
        }
    } catch (e: Exception) {
        Timber.w(e, "failed to read the system proxy")

        ReadResult(null, e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName)
    }

    /** Points the system proxy at [LOOPBACK]:[port]. */
    suspend fun set(terminal: Terminal, port: Int): TerminalResult = put(terminal, "$LOOPBACK:$port")

    /**
     * Puts the value read before the capture back. A missing original (`null` / empty) is
     * restored as the magic [NO_PROXY] value instead of clearing the setting, because that is
     * what the system writes when no proxy is configured.
     */
    suspend fun restore(terminal: Terminal, original: String?): TerminalResult =
        put(terminal, restoreValue(original))

    private suspend fun put(terminal: Terminal, value: String): TerminalResult = try {
        terminal.executeNow("settings", "put", "global", "http_proxy", value)
    } catch (e: Exception) {
        Timber.w(e, "failed to write the system proxy")

        TerminalResult(
            exitCode = -1,
            errorOutput = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName,
        )
    }

    companion object {
        /** The proxy only listens on loopback, so the setting points there too. */
        const val LOOPBACK = "127.0.0.1"

        /** `settings get` prints this when the setting was never written. */
        const val UNSET_VALUE = "null"

        /** The value that means "no proxy" to the framework. */
        const val NO_PROXY = ":0"

        /**
         * A proxy this app itself wrote: `<loopback>:<port>`. The proxy only ever listens on
         * loopback, so such a value is never a real upstream proxy of the user - it is either a
         * leftover of a capture whose process died, or a dead port left by another tool.
         */
        private val OWN_LOOPBACK = Regex("""(127\.0\.0\.1|localhost|\[::1\]|::1):\d{1,5}""")

        /** True when [value] means that no proxy is configured. */
        fun isNoProxy(value: String?): Boolean {
            val trimmed = value?.trim().orEmpty()

            return trimmed.isEmpty() || trimmed.equals(UNSET_VALUE, ignoreCase = true) || trimmed == NO_PROXY
        }

        /** True when [value] points at a local port (our own format), never at a real proxy. */
        fun isOwnLoopback(value: String?): Boolean =
            OWN_LOOPBACK.matches(value?.trim().orEmpty())

        /**
         * What has to be written to `http_proxy` to bring [original] back.
         *
         * A loopback value is normalised to [NO_PROXY]: restoring it would restore a dead port,
         * which is exactly the state the restore exists to get out of - the device would have no
         * network at all.
         */
        fun restoreValue(original: String?): String {
            val trimmed = original?.trim().orEmpty()

            return if (isNoProxy(trimmed) || isOwnLoopback(trimmed)) NO_PROXY else trimmed
        }
    }
}
