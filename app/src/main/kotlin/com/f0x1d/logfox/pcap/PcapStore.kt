package com.f0x1d.logfox.pcap

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The last imported capture, kept in memory.
 *
 * One capture at a time on purpose: the result of an import is a few thousand rows that are only
 * ever looked at by the screen that produced them and by the MCP tool, and keeping the last one
 * is what makes `pcap(summary)` / `pcap(dns)` work without the file being readable again (on
 * Android 11+ a path under `/sdcard` usually is not).
 *
 * The import itself runs on the store's own scope, not on the caller's: rotating the screen must
 * not kill a 60 MB import, and the screen only follows [progress] and [result].
 */
@Singleton
class PcapStore @Inject constructor(
    private val analyzer: PcapAnalyzer,
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val lock = Any()

    private var importJob: Job? = null

    /**
     * Which import is allowed to publish.
     *
     * Cancelling the job of the import that was running does not stop it at once: the parse only
     * notices the cancellation at its next `ensureActive`, and the file read in between can take
     * a while. Two imports started in quick succession therefore both wrote to [progressFlow],
     * [errorFlow] and [resultFlow], and the *older* one - which is still unwinding - could
     * overwrite the progress (or the result, or the error) of the newer one, leaving the screen
     * showing a capture that was replaced. Every import gets a generation number and only the one
     * that still holds the newest number may publish anything.
     */
    private val generation = AtomicLong(0L)

    private val resultFlow = MutableStateFlow<PcapResult?>(null)

    /** The last successful import, or `null` before an import / after [clear]. */
    val result: StateFlow<PcapResult?> = resultFlow.asStateFlow()

    private val progressFlow = MutableStateFlow<PcapProgress?>(null)

    /** Progress of the running import, `null` when nothing is running. */
    val progress: StateFlow<PcapProgress?> = progressFlow.asStateFlow()

    private val errorFlow = MutableStateFlow<String?>(null)

    /** Why the last import failed, `null` when it did not. */
    val error: StateFlow<String?> = errorFlow.asStateFlow()

    fun current(): PcapResult? = resultFlow.value

    /**
     * Starts an import in the background, replacing the one that is still running.
     *
     * [open] is called on the IO dispatcher and may return `null` when the source is gone (a
     * revoked document, a file that was deleted between the picker and the read).
     */
    fun startImport(sourceName: String?, fileSize: Long?, open: () -> InputStream?): Job {
        synchronized(lock) {
            importJob?.cancel()

            val token = generation.incrementAndGet()

            val job = scope.launch {
                try {
                    importBlocking(
                        sourceName = sourceName,
                        fileSize = fileSize,
                        open = open,
                        token = token,
                    )
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (throwable: Throwable) {
                    Timber.w(throwable, "pcap import failed")

                    if (isCurrent(token)) {
                        errorFlow.value = throwable.message ?: throwable.javaClass.simpleName
                    }
                }
            }

            importJob = job

            return job
        }
    }

    fun cancelImport() {
        synchronized(lock) {
            // The cancelled job must not publish the progress step it is still working on
            generation.incrementAndGet()
            importJob?.cancel()
        }

        progressFlow.value = null
    }

    /**
     * Imports one file from the device's own file system.
     *
     * Nothing is added to the manifest for this: a path under `/sdcard` is simply not readable by
     * the app process on Android 11+, and the failure is reported as it is instead of pretending
     * the file is missing. The screen (SAF) is the way in for those files.
     */
    suspend fun importPath(path: String): PcapResult {
        val file = File(path)

        if (!file.exists()) throw PcapImportException("no such file: $path")
        if (file.isDirectory) throw PcapImportException("not a file: $path")

        // A direct import replaces the background one: it takes the newest generation, so a job
        // that is still unwinding cannot publish over it
        val token = synchronized(lock) {
            importJob?.cancel()
            importJob = null

            generation.incrementAndGet()
        }

        return importBlocking(
            sourceName = file.name,
            fileSize = file.length(),
            open = { FileInputStream(file) },
            token = token,
        )
    }

    /** Runs one import and publishes it. Suspends until it is done. */
    suspend fun importBlocking(
        sourceName: String?,
        fileSize: Long?,
        open: () -> InputStream?,
        token: Long = UNTRACKED_GENERATION,
    ): PcapResult {
        if (isCurrent(token)) {
            errorFlow.value = null
            progressFlow.value = PcapProgress(bytesRead = 0, packets = 0, fileSize = fileSize)
        }

        try {
            val input = withContext(Dispatchers.IO) { open() }
                ?: throw PcapImportException("the file could not be opened")

            val result = input.use { stream ->
                analyzer.analyze(
                    input = stream,
                    sourceName = sourceName,
                    fileSize = fileSize,
                    onProgress = { progress ->
                        if (isCurrent(token)) progressFlow.value = progress
                    },
                )
            }

            if (isCurrent(token)) resultFlow.value = result

            return result
        } finally {
            if (isCurrent(token)) progressFlow.value = null
        }
    }

    fun clear() {
        synchronized(lock) {
            generation.incrementAndGet()
            importJob?.cancel()
        }

        resultFlow.value = null
        progressFlow.value = null
        errorFlow.value = null
    }

    /** True when [token] is still the newest import, i.e. when it may write into the flows. */
    private fun isCurrent(token: Long): Boolean =
        token == UNTRACKED_GENERATION || generation.get() == token

    private companion object {
        /** A caller that publishes unconditionally (no import was started in front of it). */
        const val UNTRACKED_GENERATION = -1L
    }
}
