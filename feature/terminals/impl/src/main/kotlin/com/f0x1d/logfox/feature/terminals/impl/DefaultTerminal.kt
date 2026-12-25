package com.f0x1d.logfox.feature.terminals.impl

import com.f0x1d.logfox.core.di.IODispatcher
import com.f0x1d.logfox.feature.terminals.api.base.Terminal
import com.f0x1d.logfox.feature.terminals.api.base.TerminalType
import com.f0x1d.logfox.feature.terminals.api.model.TerminalProcess
import com.f0x1d.logfox.feature.terminals.api.model.TerminalResult
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
internal open class DefaultTerminal @Inject constructor(
    @IODispatcher protected val ioDispatcher: CoroutineDispatcher,
) : Terminal {

    override val type = TerminalType.Default
    override val title = R.string.terminal_default

    override suspend fun isSupported() = true

    override suspend fun executeNow(vararg command: String) = withContext(ioDispatcher) {
        val process = runCatching { Runtime.getRuntime().exec(command) }
            .getOrElse { throwable ->
                return@withContext TerminalResult(
                    exitCode = -1,
                    errorOutput = throwable.message ?: "Failed to start the process",
                )
            }

        try {
            // Bounded reads prevent OOM on unbounded `cat`/spam output: past the 8 MiB cap
            // bytes are still read and discarded so the child never blocks on a full pipe.
            val output = async {
                runCatching { readBoundedStream(process.inputStream, MAX_STREAM_BYTES) }.getOrDefault("")
            }
            val error = async {
                runCatching { readBoundedStream(process.errorStream, MAX_STREAM_BYTES) }.getOrDefault("")
            }

            if (!process.waitFor(EXECUTE_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                runCatching { process.destroyForcibly() }
                output.cancel()
                error.cancel()
                closeProcessStreams(process)

                TerminalResult(
                    exitCode = -1,
                    errorOutput = "Command timed out after ${EXECUTE_TIMEOUT_MS / 1000} s",
                )
            } else {
                val drained = STREAM_DRAIN_TIMEOUT_MS

                TerminalResult(
                    exitCode = process.exitValue(),
                    output = withTimeoutOrNull(drained) { output.await() }.orEmpty(),
                    errorOutput = withTimeoutOrNull(drained) { error.await() }.orEmpty(),
                )
            }
        } finally {
            // Also runs on cancellation (withTimeout/coroutine cancel while awaiting drains):
            // close stdin/stdout/stderr and make sure the child does not survive as an orphan.
            if (runCatching { process.isAlive }.getOrDefault(false)) {
                runCatching { process.destroy() }
                val exited = runCatching {
                    process.waitFor(DESTROY_GRACE_MS, TimeUnit.MILLISECONDS)
                }.getOrDefault(false)
                if (!exited || runCatching { process.isAlive }.getOrDefault(false)) {
                    runCatching { process.destroyForcibly() }
                }
            }
            closeProcessStreams(process)
        }
    }

    override fun execute(vararg command: String) = Runtime.getRuntime().exec(command).run {
        TerminalProcess(
            output = inputStream,
            error = errorStream,
            input = outputStream,
            destroy = {
                runCatching { errorStream.close() }
                runCatching { outputStream.close() }
                runCatching { destroy() }
                if (isAlive) runCatching { destroyForcibly() }
            },
        )
    }

    private fun closeProcessStreams(process: Process) {
        runCatching { process.outputStream.close() }
        runCatching { process.inputStream.close() }
        runCatching { process.errorStream.close() }
    }

    private fun readBoundedStream(input: InputStream, maxBytes: Int): String {
        val output = ByteArrayOutputStream(minOf(maxBytes, 64 * 1024))
        val buffer = ByteArray(READ_BUFFER_BYTES)
        var truncated = false

        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            if (read == 0) continue

            val spaceLeft = maxBytes - output.size()
            if (spaceLeft > 0) {
                val toWrite = minOf(read, spaceLeft)
                output.write(buffer, 0, toWrite)
                if (toWrite < read) truncated = true
            } else {
                truncated = true
            }
        }

        val text = String(output.toByteArray(), Charsets.UTF_8)
        return if (truncated) text + TRUNCATED_SUFFIX else text
    }

    private companion object {
        const val EXECUTE_TIMEOUT_MS = 30_000L

        /** A child process can keep the pipes open after the parent exits. */
        const val STREAM_DRAIN_TIMEOUT_MS = 1_500L

        /** Grace period between SIGTERM and SIGKILL during cleanup. */
        const val DESTROY_GRACE_MS = 300L

        /** Default backend output cap: 8 MiB per stream. */
        const val MAX_STREAM_BYTES = 8 * 1024 * 1024

        const val TRUNCATED_SUFFIX = "\n[truncated]"
        const val READ_BUFFER_BYTES = 16 * 1024
    }
}
