package com.f0x1d.logfox.feature.terminals.presentation.service

import android.content.Context
import android.os.ParcelFileDescriptor
import android.os.ParcelFileDescriptor.AutoCloseInputStream
import android.os.ParcelFileDescriptor.AutoCloseOutputStream
import androidx.annotation.Keep
import com.f0x1d.logfox.feature.terminals.api.model.TerminalResult
import com.f0x1d.logfox.feature.terminals.presentation.IUserService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.system.exitProcess

class UserService() : IUserService.Stub() {

    private val serviceScopeJob = SupervisorJob()
    private val serviceScope = CoroutineScope(Dispatchers.IO + serviceScopeJob)

    private companion object {
        // A shell command that never exits must not pin a binder thread forever
        const val EXECUTE_TIMEOUT_MS = 60_000L

        /** Unit separator used by the client to keep argument boundaries. */
        const val COMMAND_SEPARATOR = "\u001F"

        // Shutdown must always finish, even if a pipe coroutine is stuck in read()
        const val DESTROY_TIMEOUT_MS = 2_000L

        /** Grace period between SIGTERM and SIGKILL before streams are closed. */
        const val DESTROY_GRACE_MS = 300L

        /** After the process exited, how long to wait for its pipes to reach EOF. */
        const val STREAM_DRAIN_TIMEOUT_MS = 5_000L

        /**
         * stdout and stderr travel back through one Binder reply. Each is capped at 512 KiB
         * (well below Android's ~1 MB transaction buffer limit); excess bytes are still read
         * and discarded so the child never blocks on a full pipe.
         */
        const val MAX_STREAM_BYTES = 512 * 1024

        const val TRUNCATED_SUFFIX = "\n[truncated]"
        const val READ_BUFFER_BYTES = 16 * 1024
    }

    private val latestId = AtomicLong(0L)

    // Binder calls arrive on several threads, a plain HashMap here raced with itself
    private val currentProcesses = ConcurrentHashMap<Long, Process>()

    // Needed for shizuku v13
    @Suppress("UNUSED_PARAMETER")
    @Keep
    constructor(context: Context) : this()

    override fun destroy() {
        // Kill the children BEFORE joining: their pipe coroutines block inside
        // InputStream.read(), which cannot be interrupted by cancellation, so join() would
        // wait forever and exitProcess() would never run - leaking the :service process.
        val processes = currentProcesses.values.toList()
        currentProcesses.clear()

        // Signal every process first so the 300 ms grace periods overlap, then escalate and
        // close streams per process so no privileged child survives outside the map.
        processes.forEach { process -> process.tryDestroy() }
        processes.forEach { process -> finishDestroy(process) }

        serviceScope.cancel()

        runBlocking {
            // Bounded on purpose: never hang a binder thread on shutdown
            withTimeoutOrNull(DESTROY_TIMEOUT_MS) { serviceScopeJob.join() }
        }

        exitProcess(0)
    }

    override fun exit() {
        destroy()
    }

    override fun executeNow(command: String?) = runBlocking(Dispatchers.IO) {
        val args = command?.split(COMMAND_SEPARATOR)?.toTypedArray()

        if (args.isNullOrEmpty()) {
            return@runBlocking TerminalResult(exitCode = -1, errorOutput = "Empty command")
        }

        val process = runCatching { Runtime.getRuntime().exec(args) }
            .getOrElse { throwable ->
                return@runBlocking TerminalResult(
                    exitCode = -1,
                    errorOutput = throwable.message ?: "Failed to start the process",
                )
            }

        try {
            // Drain both pipes while the process runs (a full pipe would block the child).
            // Bounded reads also drain past the cap without buffering it.
            val outputJob = serviceScope.async {
                runCatching { readBoundedStream(process.inputStream, MAX_STREAM_BYTES) }.getOrDefault("")
            }
            val errorJob = serviceScope.async {
                runCatching { readBoundedStream(process.errorStream, MAX_STREAM_BYTES) }.getOrDefault("")
            }

            // waitFor(timeout) instead of wrapping a blocking withTimeoutOrNull: coroutine
            // cancellation cannot interrupt the blocking Process.waitFor().
            val exited = process.waitFor(EXECUTE_TIMEOUT_MS, TimeUnit.MILLISECONDS)

            if (!exited) {
                // Only this child command times out: kill it forcibly and close every stream.
                process.tryDestroyForcibly()
                outputJob.cancel()
                errorJob.cancel()
                closeProcessStreams(process)

                return@runBlocking TerminalResult(
                    exitCode = -1,
                    errorOutput = "Command timed out after ${EXECUTE_TIMEOUT_MS / 1000} s",
                )
            }

            val exitCode = process.exitValue()
            val output = withTimeoutOrNull(STREAM_DRAIN_TIMEOUT_MS) { outputJob.await() }
            val error = withTimeoutOrNull(STREAM_DRAIN_TIMEOUT_MS) { errorJob.await() }

            TerminalResult(exitCode, output.orEmpty(), error.orEmpty())
        } finally {
            // Close all streams on normal completion, drain timeout, timeout return or
            // cancellation (closing them also frees any thread still parked in read()).
            if (runCatching { process.isAlive }.getOrDefault(false)) {
                process.tryDestroy()
                val exitedNow = runCatching { process.waitFor(DESTROY_GRACE_MS, TimeUnit.MILLISECONDS) }
                    .getOrDefault(false)
                if (!exitedNow) process.tryDestroyForcibly()
            }
            closeProcessStreams(process)
        }
    }

    override fun execute(command: String?): Long {
        // Keep the map bounded: finished processes were never removed before
        currentProcesses.entries.removeAll { entry -> !entry.value.isAlive }

        val processId = latestId.incrementAndGet()

        val args = command?.split(COMMAND_SEPARATOR)?.toTypedArray()

        if (args.isNullOrEmpty()) {
            return -1L
        }

        val process = Runtime.getRuntime().exec(args)
        currentProcesses[processId] = process

        return processId
    }

    override fun processOutput(processId: Long): ParcelFileDescriptor? {
        val process = currentProcesses[processId] ?: return null

        return pipeFrom(process.inputStream)
    }

    override fun processError(processId: Long): ParcelFileDescriptor? {
        val process = currentProcesses[processId] ?: return null

        return pipeFrom(process.errorStream)
    }

    private fun pipeFrom(inputStream: InputStream): ParcelFileDescriptor {
        val pipe = ParcelFileDescriptor.createPipe()

        val job = serviceScope.launch {
            try {
                AutoCloseOutputStream(pipe[1]).use { output ->
                    try {
                        inputStream.copyTo(output)
                        runCatching { output.flush() }
                    } catch (e: Exception) {
                        // Client closed the pipe or the child closed its stream.
                    }
                }
            } finally {
                // Close both the source process stream and our pipe write end on every exit.
                runCatching { inputStream.close() }
                runCatching { pipe[1].close() }
            }
        }

        job.invokeOnCompletion {
            // Also covers cancellation before the coroutine body starts, or while parked in read().
            runCatching { inputStream.close() }
            runCatching { pipe[1].close() }
        }

        return pipe[0]
    }

    override fun processInput(processId: Long): ParcelFileDescriptor? {
        val process = currentProcesses[processId] ?: return null

        val pipe = ParcelFileDescriptor.createPipe()
        val job = serviceScope.launch {
            try {
                AutoCloseInputStream(pipe[0]).use { input ->
                    try {
                        input.copyTo(process.outputStream)
                        runCatching { process.outputStream.flush() }
                    } catch (e: Exception) {
                        // Pipe closed or stdin closed; EOF is still delivered in finally.
                    } finally {
                        // Deliver EOF to the child once copy reaches EOF (or stops): without
                        // closing/flushing process.outputStream the child waits on stdin forever.
                        runCatching { process.outputStream.flush() }
                        runCatching { process.outputStream.close() }
                    }
                }
            } finally {
                runCatching { process.outputStream.close() }
                runCatching { pipe[0].close() }
            }
        }

        job.invokeOnCompletion {
            runCatching { process.outputStream.close() }
            runCatching { pipe[0].close() }
        }

        return pipe[1]
    }

    override fun destroyProcess(processId: Long) {
        val process = currentProcesses.remove(processId) ?: return
        destroyProcessGracefully(process)
    }

    private fun destroyProcessGracefully(process: Process) {
        process.tryDestroy()
        finishDestroy(process)
    }

    /** Waits out the grace period after tryDestroy, SIGKILLs if still alive, then closes streams. */
    private fun finishDestroy(process: Process) {
        val exited = runCatching {
            process.waitFor(DESTROY_GRACE_MS, TimeUnit.MILLISECONDS)
        }.getOrDefault(false)

        if (!exited && runCatching { process.isAlive }.getOrDefault(false)) {
            process.tryDestroyForcibly()
        }

        closeProcessStreams(process)
    }

    private fun closeProcessStreams(process: Process) {
        runCatching { process.outputStream.close() }
        runCatching { process.inputStream.close() }
        runCatching { process.errorStream.close() }
    }

    /**
     * Reads up to [maxBytes] into memory; bytes past the cap are read and discarded so the
     * child process never blocks on a full pipe, and a truncation notice is appended.
     */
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

    // Cancellable implementation
    private suspend fun InputStream.copyTo(
        out: OutputStream,
        bufferSize: Int = DEFAULT_BUFFER_SIZE,
    ): Long = withContext(Dispatchers.IO) {
        var bytesCopied: Long = 0
        val buffer = ByteArray(bufferSize)
        var bytes = read(buffer)

        while (bytes >= 0 && isActive) {
            out.write(buffer, 0, bytes)
            bytesCopied += bytes
            bytes = read(buffer)
        }

        return@withContext bytesCopied
    }

    private fun Process.tryDestroy() = runCatching {
        destroy()
    }

    private fun Process.tryDestroyForcibly() = runCatching {
        destroyForcibly()
    }
}
