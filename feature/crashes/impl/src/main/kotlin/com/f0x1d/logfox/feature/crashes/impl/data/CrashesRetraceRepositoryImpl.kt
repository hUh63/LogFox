package com.f0x1d.logfox.feature.crashes.impl.data

import android.content.Context
import android.net.Uri
import com.f0x1d.logfox.core.di.IODispatcher
import com.f0x1d.logfox.feature.crashes.api.data.CrashesRetraceRepository
import com.f0x1d.logfox.feature.crashes.impl.retrace.ProguardRetrace
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.InputStream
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
        const val MAX_MAPPING_BYTES = 512L * 1024 * 1024

        const val COPY_BUFFER_BYTES = 64 * 1024
    }

    private val mappingFile = File(context.filesDir, MAPPING_FILE_NAME)

    @Volatile
    private var cached: ProguardRetrace? = null

    override fun isMappingAvailable(): Boolean = mappingFile.exists()

    override suspend fun importMapping(uri: Uri): Boolean = withContext(ioDispatcher) {
        val temporaryFile = File(context.filesDir, "$MAPPING_FILE_NAME.tmp")

        runCatching {
            temporaryFile.delete()

            val inputStream = context.contentResolver.openInputStream(uri)
                ?: return@runCatching false

            // Step 1: stream the file to disk without ever materialising it as a String.
            // The old version buffered the whole text in a ByteArrayOutputStream, decoded it
            // (3-4x the file size) and only then parsed it.
            val copied = inputStream.use { input -> copyToFile(input, temporaryFile) }

            if (!copied) {
                temporaryFile.delete()
                return@runCatching false
            }

            // Step 2: parse straight from the file, one line at a time.
            val retrace = temporaryFile.bufferedReader().use { reader -> ProguardRetrace.parse(reader) }

            // Step 3: replace atomically so a crash in between never leaves a half file.
            mappingFile.delete()

            if (!temporaryFile.renameTo(mappingFile)) {
                temporaryFile.copyTo(mappingFile, overwrite = true)
                temporaryFile.delete()
            }

            cached = retrace

            true
        }.getOrElse { throwable ->
            Timber.e(throwable, "Failed to import ProGuard mapping")
            runCatching { temporaryFile.delete() }
            false
        }
    }

    private fun copyToFile(inputStream: InputStream, target: File): Boolean {
        val buffer = ByteArray(COPY_BUFFER_BYTES)
        var total = 0L

        target.outputStream().use { output ->
            while (true) {
                val read = inputStream.read(buffer)

                if (read < 0) break

                total += read

                // Bail out instead of filling the disk with a file that is not a mapping
                if (total > MAX_MAPPING_BYTES) return false

                output.write(buffer, 0, read)
            }
        }

        return true
    }

    override suspend fun clearMapping() = withContext(ioDispatcher) {
        runCatching { mappingFile.delete() }
        cached = null
    }

    override fun retrace(text: String): String {
        val retrace = retrace() ?: return text

        return runCatching { retrace.retrace(text) }
            .getOrElse { throwable ->
                Timber.e(throwable, "Failed to retrace stack trace")
                text
            }
    }

    private fun retrace(): ProguardRetrace? {
        cached?.let { return it }

        if (!mappingFile.exists()) return null

        val parsed = runCatching {
            // Streamed: a mapping of tens of MB no longer needs to fit in a String first
            mappingFile.bufferedReader().use { reader -> ProguardRetrace.parse(reader) }
        }.getOrElse { throwable ->
            Timber.e(throwable, "Failed to parse stored ProGuard mapping")
            null
        }

        cached = parsed

        return parsed
    }
}
