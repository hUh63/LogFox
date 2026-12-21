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

            val job = scope.launch {
                try {
                    importBlocking(sourceName = sourceName, fileSize = fileSize, open = open)
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (throwable: Throwable) {
                    Timber.w(throwable, "pcap import failed")

                    errorFlow.value = throwable.message ?: throwable.javaClass.simpleName
                }
            }

            importJob = job

            return job
        }
    }

    fun cancelImport() {
        synchronized(lock) { importJob?.cancel() }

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

        return importBlocking(sourceName = file.name, fileSize = file.length()) {
            FileInputStream(file)
        }
    }

    /** Runs one import and publishes it. Suspends until it is done. */
    suspend fun importBlocking(
        sourceName: String?,
        fileSize: Long?,
        open: () -> InputStream?,
    ): PcapResult {
        errorFlow.value = null
        progressFlow.value = PcapProgress(bytesRead = 0, packets = 0, fileSize = fileSize)

        try {
            val input = withContext(Dispatchers.IO) { open() }
                ?: throw PcapImportException("the file could not be opened")

            val result = input.use { stream ->
                analyzer.analyze(
                    input = stream,
                    sourceName = sourceName,
                    fileSize = fileSize,
                    onProgress = { progress -> progressFlow.value = progress },
                )
            }

            resultFlow.value = result

            return result
        } finally {
            progressFlow.value = null
        }
    }

    fun clear() {
        synchronized(lock) { importJob?.cancel() }

        resultFlow.value = null
        progressFlow.value = null
        errorFlow.value = null
    }
}
