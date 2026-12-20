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
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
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

        /** After the process exited, how long to wait for its pipes to reach EOF. */
        const val STREAM_DRAIN_TIMEOUT_MS = 5_000L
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
        // wait forever and exitProcess() would never run - leaking the :service process
        currentProcesses.values.forEach { process -> process.tryDestroy() }
        currentProcesses.clear()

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

        // exec(String) tokenises on whitespace and destroyed arguments that contain a space
        val process = runCatching { Runtime.getRuntime().exec(args) }
            .getOrElse { throwable ->
                return@runBlocking TerminalResult(
                    exitCode = -1,
                    errorOutput = throwable.message ?: "Failed to start the process",
                )
            }

        try {
            // Drain both pipes while the process runs (a full pipe would block the child).
            // They live on the service's own scope rather than as children of this runBlocking
            // block, so a grandchild that keeps a pipe open cannot hold the binder reply after
            // the command itself has exited.
            val outputJob = serviceScope.async {
                runCatching { process.inputStream.readBytes().decodeToString() }.getOrDefault("")
            }
            val errorJob = serviceScope.async {
                runCatching { process.errorStream.readBytes().decodeToString() }.getOrDefault("")
            }

            // waitFor(timeout) instead of wrapping a blocking withTimeoutOrNull: coroutine
            // cancellation cannot interrupt the blocking Process.waitFor(), so the 60 s limit
            // never fired and a stuck command pinned a binder thread forever
            val exited = process.waitFor(EXECUTE_TIMEOUT_MS, TimeUnit.MILLISECONDS)

            if (!exited) {
                process.tryDestroy()
                process.tryDestroyForcibly()
                outputJob.cancel()
                errorJob.cancel()
                runCatching { process.inputStream.close() }
                runCatching { process.errorStream.close() }

                return@runBlocking TerminalResult(
                    exitCode = -1,
                    errorOutput = "Command timed out after ${EXECUTE_TIMEOUT_MS / 1000} s",
                )
            }

            val exitCode = process.exitValue()
            val output = withTimeoutOrNull(STREAM_DRAIN_TIMEOUT_MS) { outputJob.await() }
            val error = withTimeoutOrNull(STREAM_DRAIN_TIMEOUT_MS) { errorJob.await() }

            if (output == null || error == null) {
                // A grandchild that inherited the pipe keeps readBytes() blocked forever, so
                // the drain coroutine stays parked on a Dispatchers.IO thread for the life of
                // the process. Closing the streams makes read() throw and frees the thread.
                runCatching { process.inputStream.close() }
                runCatching { process.errorStream.close() }
            }

            TerminalResult(exitCode, output.orEmpty(), error.orEmpty())
        } finally {
            process.tryDestroy()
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

        serviceScope.launch {
            AutoCloseOutputStream(pipe[1]).use {
                try {
                    inputStream.copyTo(it)
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
        }

        return pipe[0]
    }

    override fun processInput(processId: Long): ParcelFileDescriptor? {
        val process = currentProcesses[processId] ?: return null

        val pipe = ParcelFileDescriptor.createPipe()
        serviceScope.launch {
            AutoCloseInputStream(pipe[0]).use {
                try {
                    it.copyTo(process.outputStream)
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
        }

        return pipe[1]
    }

    override fun destroyProcess(processId: Long) {
        currentProcesses.remove(processId)?.tryDestroy()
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
