package com.f0x1d.logfox.feature.export.impl.data

import android.content.Context
import android.net.Uri
import com.f0x1d.logfox.core.di.IODispatcher
import com.f0x1d.logfox.core.io.exportToZip
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStreamReader
import java.io.Writer
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipOutputStream
import javax.inject.Inject

internal class ExportLocalDataSourceImpl @Inject constructor(
    @ApplicationContext private val context: Context,
    @IODispatcher private val ioDispatcher: CoroutineDispatcher,
) : ExportLocalDataSource {

    // openOutputStream() returns null for a deleted/invalid URI. Using ?.use meant nothing
    // was written and no error was raised: the export "succeeded" with an empty file
    private fun openOutputStreamOrThrow(uri: Uri) =
        context.contentResolver.openOutputStream(uri)
            ?: throw FileNotFoundException("Cannot open output stream for $uri")

    private fun openInputStreamOrThrow(uri: Uri) =
        context.contentResolver.openInputStream(uri)
            ?: throw FileNotFoundException("Cannot open input stream for $uri")

    override suspend fun writeContentToUri(uri: Uri, content: String): Unit = withContext(ioDispatcher) {
        openOutputStreamOrThrow(uri).use {
            it.write(content.encodeToByteArray())
        }
    }

    override suspend fun writeLinesToUri(uri: Uri, lines: Sequence<String>): Long = withContext(ioDispatcher) {
        // The counter sits under the writer: what is reported is the byte size on disk, not a
        // second pass over the export and not the character count of a UTF-16 String
        val counter = CountingOutputStream(openOutputStreamOrThrow(uri))

        counter.bufferedWriter().use { writer ->
            writeLines(writer, lines)
        }

        counter.bytesWritten
    }

    override suspend fun writeLinesToGzipUri(uri: Uri, lines: Sequence<String>): Long = withContext(ioDispatcher) {
        // Buffered on both sides: deflating line by line (a log line is ~100 bytes) turned
        // every line into its own deflate block, and a normal gzip member is written on close
        val counter = CountingOutputStream(openOutputStreamOrThrow(uri))
        val raw = BufferedOutputStream(counter, GZIP_BUFFER_SIZE)

        GZIPOutputStream(raw, GZIP_BUFFER_SIZE).bufferedWriter().use { writer ->
            writeLines(writer, lines)
        }

        // The gzip stream finishes the member on close, so every byte is through the counter by now
        counter.bytesWritten
    }

    private suspend fun writeLines(writer: Writer, lines: Sequence<String>) {
        var first = true
        var written = 0

        lines.forEach { line ->
            // Sequence.forEach never suspends, so a cancelled export would still write the
            // whole file. Checking every 4096 lines keeps it cooperative without paying for
            // a context lookup per line
            if (++written and CHECK_ACTIVE_MASK == 0) {
                currentCoroutineContext().ensureActive()
            }

            if (!first) writer.write('\n'.code)

            writer.write(line)

            first = false
        }

        writer.flush()
    }

    override suspend fun writeContentAndFileToUri(uri: Uri, content: String, file: File): Unit = withContext(ioDispatcher) {
        // Fail before touching the destination, otherwise the content is already written
        // and the export leaves a truncated file behind
        if (!file.exists()) throw FileNotFoundException("Missing source file: $file")

        openOutputStreamOrThrow(uri).use { outputStream ->
            outputStream.write(content.encodeToByteArray())
            file.inputStream().use { inputStream ->
                inputStream.copyTo(outputStream)
            }
        }
    }

    override suspend fun copyFileToUri(uri: Uri, file: File): Unit = withContext(ioDispatcher) {
        if (!file.exists()) throw FileNotFoundException("Missing source file: $file")

        openOutputStreamOrThrow(uri).use { outputStream ->
            file.inputStream().use { inputStream ->
                inputStream.copyTo(outputStream)
            }
        }
    }

    override suspend fun writeZipToUri(
        uri: Uri,
        block: ZipOutputStream.() -> Unit,
    ): Unit = withContext(ioDispatcher) {
        openOutputStreamOrThrow(uri).use {
            it.exportToZip(block)
        }
    }

    override suspend fun readContentFromUri(uri: Uri): String? = withContext(ioDispatcher) {
        openInputStreamOrThrow(uri).use { input ->
            // Stream-decode UTF-8 straight into a character-capped StringBuilder. The old
            // ByteArrayOutputStream + toByteArray() + decodeToString() kept up to three full
            // copies of the file in memory at once; this keeps only the decoded characters.
            val result = StringBuilder()
            val buffer = CharArray(CHAR_BUFFER_SIZE)
            var totalChars = 0

            InputStreamReader(input, Charsets.UTF_8).use { reader ->
                while (true) {
                    val read = reader.read(buffer)

                    if (read < 0) break

                    if (totalChars + read > MAX_IMPORT_CHARS) {
                        throw IOException(
                            "File is too large to import (limit is $MAX_IMPORT_CHARS characters)",
                        )
                    }

                    result.append(buffer, 0, read)
                    totalChars += read

                    // A single read is at most 64 KB, so checking per chunk is cheap and still
                    // stops a cancelled import promptly.
                    currentCoroutineContext().ensureActive()
                }
            }

            result.toString()
        }
    }

    private companion object {
        // A capped character buffer avoids materialising a 256 MB import (and its byte/string
        // copies) on Android. 64M characters is far beyond any real backup or filter set.
        const val MAX_IMPORT_CHARS = 64 * 1024 * 1024
        const val CHAR_BUFFER_SIZE = 64 * 1024

        /** Checks for cancellation once every 4096 lines (0xFFF set). */
        const val CHECK_ACTIVE_MASK = 0xFFF

        /** 64 KB buffers around the deflater: log lines are tiny, one block per line is slow. */
        const val GZIP_BUFFER_SIZE = 64 * 1024
    }
}
