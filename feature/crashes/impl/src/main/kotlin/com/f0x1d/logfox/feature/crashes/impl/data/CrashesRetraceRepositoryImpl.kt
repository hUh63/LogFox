package com.f0x1d.logfox.feature.crashes.impl.data

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.f0x1d.logfox.core.di.IODispatcher
import com.f0x1d.logfox.feature.crashes.api.data.CrashesRetraceRepository
import com.f0x1d.logfox.feature.crashes.api.data.MappingImportResult
import com.f0x1d.logfox.feature.crashes.impl.retrace.NotAMappingException
import com.f0x1d.logfox.feature.crashes.impl.retrace.ProguardRetrace
import com.f0x1d.logfox.feature.crashes.impl.retrace.TooManyMethodsException
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.InputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
internal class CrashesRetraceRepositoryImpl @Inject constructor(
    @ApplicationContext private val context: Context,
    @IODispatcher private val ioDispatcher: CoroutineDispatcher,
) : CrashesRetraceRepository {

    private companion object {
        const val MAPPING_FILE_NAME = "proguard-mapping.txt"

        /**
         * Generous on purpose: the file is streamed to disk in 64 KB chunks and parsed line by
         * line, so the only cost of a larger map is the index itself (a few ints per method),
         * not a copy of the text.
         */
        const val MAX_MAPPING_BYTES = 1024L * 1024 * 1024

        const val COPY_BUFFER_BYTES = 64 * 1024
    }

    private val mappingFile = File(context.filesDir, MAPPING_FILE_NAME)

    @Volatile
    private var cached: ProguardRetrace? = null

    /** File stamp of [cached], so an externally replaced mapping is reparsed. */
    @Volatile
    private var cachedStamp: Long = -1L

    /**
     * The stored mapping failed to parse, and at which file stamp.
     *
     * A failure used to leave `cached` null, so every call re-read and re-parsed the whole file
     * (tens of MB, up to the size limit) - and the crash-details flow calls this on every
     * database emission. A corrupt import therefore turned opening one crash into repeated
     * full-file parses. The failure is remembered until the file changes (new import / clear).
     */
    @Volatile
    private var failedStamp: Long = -1L

    @Volatile
    private var failureRemembered = false

    /**
     * Serialises the parsed-mapping cache AND the replacement/deletion of [mappingFile], so a
     * parse never races an atomic move (caching old bytes under a new stamp) and two concurrent
     * callers never parse a multi-MB mapping twice or close each other's freshly cached handle.
     */
    private val cacheLock = Any()

    override fun isMappingAvailable(): Boolean = mappingFile.exists()

    override suspend fun importMapping(uri: Uri): MappingImportResult = withContext(ioDispatcher) {
        val temporaryFile = File(context.filesDir, "$MAPPING_FILE_NAME.tmp")
        temporaryFile.delete()

        // Ask the provider for the size first: copying a 1 GB file to disk only to reject it
        // wastes both time and free space
        val declaredSize = runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)
                ?.use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else -1L } ?: -1L
        }.getOrDefault(-1L)

        if (declaredSize > MAX_MAPPING_BYTES) {
            return@withContext MappingImportResult.Failure(
                reason = MappingImportResult.Reason.TOO_LARGE,
                maxBytes = MAX_MAPPING_BYTES,
            )
        }

        val inputStream = runCatching { context.contentResolver.openInputStream(uri) }
            .getOrNull() ?: return@withContext MappingImportResult.Failure(MappingImportResult.Reason.UNREADABLE)

        // Step 1: stream the file to disk without ever materialising it as a String.
        val copied = runCatching { inputStream.use { input -> copyToFile(input, temporaryFile) } }
            .getOrElse { throwable ->
                Timber.e(throwable, "Failed to read ProGuard mapping")

                if (throwable is TooLargeException) {
                    temporaryFile.delete()
                    return@withContext MappingImportResult.Failure(
                        reason = MappingImportResult.Reason.TOO_LARGE,
                        maxBytes = MAX_MAPPING_BYTES,
                    )
                }

                temporaryFile.delete()
                return@withContext MappingImportResult.Failure(MappingImportResult.Reason.UNREADABLE)
            }

        if (!copied) {
            temporaryFile.delete()
            return@withContext MappingImportResult.Failure(MappingImportResult.Reason.UNREADABLE)
        }

        // Step 2: parse straight from the file into the native index (Kotlin fallback if needed).
        val retrace = runCatching {
            ProguardRetrace.parseFile(temporaryFile)
        }.getOrElse { throwable ->
            temporaryFile.delete()

            Timber.e(throwable, "Failed to parse ProGuard mapping")

            return@withContext when (throwable) {
                is TooManyMethodsException -> MappingImportResult.Failure(
                    reason = MappingImportResult.Reason.TOO_MANY_METHODS,
                    maxMethods = throwable.limit,
                )

                is NotAMappingException -> MappingImportResult.Failure(
                    reason = MappingImportResult.Reason.NOT_A_MAPPING,
                )

                else -> MappingImportResult.Failure(MappingImportResult.Reason.UNREADABLE)
            }
        }

        // Step 3: replace atomically so a crash in between never deletes the old mapping
        // before the new one is in place. On failure the old mapping file is preserved and all
        // caches are invalidated so the next retrace re-reads whatever is actually on disk.
        try {
            try {
                Files.move(
                    temporaryFile.toPath(),
                    mappingFile.toPath(),
                    ATOMIC_MOVE,
                    REPLACE_EXISTING,
                )
            } catch (unsupported: AtomicMoveNotSupportedException) {
                Timber.w(unsupported, "Atomic mapping replace unsupported; falling back")
                Files.move(temporaryFile.toPath(), mappingFile.toPath(), REPLACE_EXISTING)
            }

            synchronized(cacheLock) {
                cached?.close()
                cached = retrace
                cachedStamp = mappingFile.lastModified()
                failureRemembered = false
                failedStamp = -1L
            }

            MappingImportResult.Success
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (throwable: Throwable) {
            Timber.e(throwable, "Failed to store ProGuard mapping")
            temporaryFile.delete()

            synchronized(cacheLock) {
                cached?.close()
                cached = null
                cachedStamp = -1L
                failureRemembered = false
                failedStamp = -1L
            }

            MappingImportResult.Failure(MappingImportResult.Reason.UNREADABLE)
        }
    }

    private class TooLargeException : java.io.IOException("Mapping file is larger than the limit")

    private fun copyToFile(inputStream: InputStream, target: File): Boolean {
        val buffer = ByteArray(COPY_BUFFER_BYTES)
        var total = 0L

        target.outputStream().use { output ->
            while (true) {
                val read = inputStream.read(buffer)

                if (read < 0) break

                total += read

                // Bail out instead of filling the disk with a file that is not a mapping
                if (total > MAX_MAPPING_BYTES) throw TooLargeException()

                output.write(buffer, 0, read)
            }
        }

        return true
    }

    override suspend fun clearMapping() = withContext(ioDispatcher) {
        synchronized(cacheLock) {
            runCatching { mappingFile.delete() }
            cached?.close()
            cached = null
            cachedStamp = -1L
            failureRemembered = false
            failedStamp = -1L
        }
    }

    override fun retrace(text: String): String {
        val retrace = retrace() ?: return text

        return runCatching { retrace.retrace(text) }
            .getOrElse { throwable ->
                Timber.e(throwable, "Failed to retrace stack trace")
                text
            }
    }

    private fun retrace(): ProguardRetrace? = synchronized(cacheLock) {
        cached?.let { if (cachedStamp == mappingFile.lastModified()) return it }

        if (!mappingFile.exists()) return null

        val stamp = mappingFile.lastModified()

        if (failureRemembered && failedStamp == stamp) return null

        val parsed = runCatching {
            // Streamed into the native index: no full-file String, no JVM-heap method table
            ProguardRetrace.parseFile(mappingFile)
        }.getOrElse { throwable ->
            Timber.e(throwable, "Failed to parse stored ProGuard mapping")

            failureRemembered = true
            failedStamp = stamp

            null
        }

        if (parsed != null) {
            cached?.close()
            cached = parsed
            cachedStamp = stamp
        }

        return parsed
    }
}
