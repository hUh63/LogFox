package com.f0x1d.logfox.feature.export.api.data

import android.net.Uri
import java.io.File
import java.util.zip.ZipOutputStream

interface ExportRepository {
    suspend fun writeContentToUri(uri: Uri, content: String)

    /**
     * Streams [lines] into [uri] one line at a time (LF separated, no trailing newline).
     *
     * Exports used to build the whole document in memory first: a 200 000 line logcat dump
     * meant ~40 MB of String plus the joined copy, and the peak landed right in the middle of
     * a UI-driven export. Streaming keeps the peak at one line and the first bytes hit disk
     * immediately.
     *
     * @return the number of bytes written, so the UI can report the size of what it produced
     *   without re-reading the file (callers that do not care can ignore the result)
     */
    suspend fun writeLinesToUri(uri: Uri, lines: Sequence<String>): Long

    /**
     * Same as [writeLinesToUri], but the document is a single gzip member: the lines are
     * compressed while they are written, never buffered in memory.
     *
     * @return the number of bytes written; this is the compressed size
     */
    suspend fun writeLinesToGzipUri(uri: Uri, lines: Sequence<String>): Long
    suspend fun writeContentAndFileToUri(uri: Uri, content: String, file: File)
    suspend fun copyFileToUri(uri: Uri, file: File)
    suspend fun writeZipToUri(uri: Uri, block: ZipOutputStream.() -> Unit)
    suspend fun readContentFromUri(uri: Uri): String?
}
