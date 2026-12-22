package com.f0x1d.logfox.feature.dataviewer.impl.data

import android.content.Context
import android.util.Base64
import com.f0x1d.logfox.core.di.IODispatcher
import com.f0x1d.logfox.feature.dataviewer.api.model.RemoteFile
import com.f0x1d.logfox.feature.dataviewer.api.model.RemoteFiles
import com.f0x1d.logfox.feature.terminals.api.domain.GetSelectedTerminalUseCase
import com.f0x1d.logfox.feature.terminals.api.model.TerminalResult
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import javax.inject.Inject

/**
 * Reads the private directories of another app through the terminal the user selected.
 *
 * Both backends are called the same way, `sh -c <script>`: the root terminal runs the script
 * through the `su` shell, Shizuku's user service runs the three arguments as they are
 * (`Runtime.exec(String[])`, no re-tokenising), so a script containing spaces, quotes or `&&`
 * survives in both.
 */
internal class RemoteFilesDataSourceImpl @Inject constructor(
    @ApplicationContext private val context: Context,
    private val getSelectedTerminalUseCase: GetSelectedTerminalUseCase,
    @IODispatcher private val ioDispatcher: CoroutineDispatcher,
) : RemoteFilesDataSource {

    private companion object {
        const val DATA_DIRECTORY = "/data/data"

        const val DATABASES_DIRECTORY = "databases"

        const val SHARED_PREFERENCES_DIRECTORY = "shared_prefs"

        const val SHELL = "sh"

        const val SHELL_COMMAND_FLAG = "-c"

        const val CACHE_DIRECTORY = "dataviewer/remote"

        const val MAX_FILE_SIZE = 32L * 1024 * 1024

        /**
         * Budget for everything the remote file viewer keeps in the cache.
         *
         * A file was copied into the cache and never removed, so a few databases of the maximum
         * [MAX_FILE_SIZE] filled the cache partition - and the system deletes *the whole* cache
         * directory without asking when it runs low on space. The least recently fetched entry
         * is dropped to stay under the budget.
         */
        const val MAX_CACHE_SIZE = 64L * 1024 * 1024

        /** Sits next to a cached file and records the size:mtime it was copied from. */
        const val STAMP_SUFFIX = ".stamp"

        /**
         * Base64 inflates the payload by 4/3 *and* the encoder breaks its output into lines, so the
         * encoded length of a whole file is 78/76 of that: the plain 4/3 figure rejected a file a
         * megabyte below [MAX_FILE_SIZE].
         */
        const val MAX_BASE64_LENGTH = MAX_FILE_SIZE / 3 * 4 * 78 / 76 + 64

        /** How much of the remote file one `dd` + `base64` round trip carries. */
        const val STREAM_CHUNK_BYTES = 1024 * 1024

        /** The encoded form of one chunk, line breaks included, with room for the padding. */
        const val MAX_BASE64_CHUNK_LENGTH = STREAM_CHUNK_BYTES / 3 * 4 * 78 / 76 + 64

        val PACKAGE_NAME_REGEX = Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+")
    }

    override suspend fun listFiles(packageName: String): RemoteFiles = withContext(ioDispatcher) {
        val name = validPackageName(packageName)

        RemoteFiles(
            packageName = name,
            databases = listDirectory(name, DATABASES_DIRECTORY),
            sharedPreferences = listDirectory(name, SHARED_PREFERENCES_DIRECTORY),
        )
    }

    override suspend fun fetchFile(packageName: String, remotePath: String): File = withContext(ioDispatcher) {
        val name = validPackageName(packageName)

        val target = localFile(name, remotePath)
        target.parentFile?.mkdirs()

        val quotedRemotePath = remotePath.shellQuoted()
        val quotedTargetPath = target.absolutePath.shellQuoted()

        // The same file was already copied here and the remote copy did not change since: the
        // cache is reused instead of pulling a database of several megabytes over the shell again
        val stamp = remoteStamp(quotedRemotePath)

        if (stamp != null && target.exists() && target.length() > 0L && readStamp(target) == stamp) {
            // Touching it is what makes the LRU below keep this entry
            runCatching { target.setLastModified(System.currentTimeMillis()) }

            return@withContext target
        }

        // Preferred path: root copies the file straight into our cache. Shizuku runs as uid
        // 2000 and can read the file but not write into our cache directory at all, so a
        // failed copy is not an error - the file is transferred through stdout below.
        val copied = runCatching {
            execute("cp -f $quotedRemotePath $quotedTargetPath && chmod 644 $quotedTargetPath")
        }.getOrNull()

        if (copied?.isSuccessful == true && target.exists() && target.length() > 0L) {
            if (target.length() > MAX_FILE_SIZE) {
                target.delete()

                throw IllegalStateException("file is larger than 32 MB: $remotePath")
            }

            writeStamp(target, stamp)
            trimCache(target.parentFile)

            return@withContext target
        }

        fetchThroughStdout(quotedRemotePath, remotePath, target)

        writeStamp(target, stamp)
        trimCache(target.parentFile)

        target
    }

    /**
     * The transfer for a terminal that cannot write into our cache: the file is read through the
     * shell's stdout, base64 encoded.
     *
     * One `base64 <file>` command used to put the whole encoded file (4/3 of its size) *and* the
     * decoded bytes on the heap at once - a 32 MB database meant ~43 MB of text, ~32 MB of bytes
     * and the copies `trim()`/`decode()` make on top: over 120 MB of peak in a screen that is
     * otherwise busy. The file is pulled in [STREAM_CHUNK_BYTES] slices instead (`dd` bounds the
     * read on the device) and every slice is decoded and written out before the next one is
     * asked for, so the heap is one slice and the total is still capped at [MAX_FILE_SIZE].
     */
    private suspend fun fetchThroughStdout(quotedRemotePath: String, remotePath: String, target: File) {
        val first = execute(base64Chunk(quotedRemotePath, index = 0))

        val firstBytes = if (first.isSuccessful) decodeBase64Chunk(first.output, remotePath) else null

        // No `dd` on this shell (an old busybox), an empty file, or a file the shell cannot read:
        // the one-shot command is what is left, and it is also the one that reports the error
        val startBytes = firstBytes

        if (startBytes == null || startBytes.isEmpty()) {
            fetchWholeThroughStdout(quotedRemotePath, remotePath, target)

            return
        }

        val initialChunk: ByteArray = startBytes

        var total = 0L

        FileOutputStream(target).use { stream ->
            var bytes: ByteArray = initialChunk
            var index = 0

            while (true) {
                total += bytes.size

                if (total > MAX_FILE_SIZE) throw IllegalStateException("file is larger than 32 MB: $remotePath")

                stream.write(bytes)

                // A short slice is the end of the file: `dd` answers with what is left of it
                if (bytes.size < STREAM_CHUNK_BYTES) break

                index++

                val next = execute(base64Chunk(quotedRemotePath, index))

                if (!next.isSuccessful) throw IllegalStateException(next.errorText())

                bytes = decodeBase64Chunk(next.output, remotePath)

                if (bytes.isEmpty()) break
            }
        }
    }

    /** One slice of the remote file as base64; `dd` is what keeps both sides from holding it whole. */
    private fun base64Chunk(quotedRemotePath: String, index: Int): String =
        "dd if=$quotedRemotePath bs=$STREAM_CHUNK_BYTES skip=$index count=1 2>/dev/null | base64"

    /** The whole file in a single command: the original path, kept for shells without `dd`. */
    private suspend fun fetchWholeThroughStdout(
        quotedRemotePath: String,
        remotePath: String,
        target: File,
    ) {
        val encoded = execute("base64 $quotedRemotePath")

        if (!encoded.isSuccessful) throw IllegalStateException(encoded.errorText())

        val output = encoded.output.trim()

        if (output.length > MAX_BASE64_LENGTH) throw IllegalStateException("file is larger than 32 MB: $remotePath")

        val bytes = runCatching { Base64.decode(output, Base64.DEFAULT) }.getOrElse { throwable ->
            throw IllegalStateException("cannot decode $remotePath: ${throwable.message}")
        }

        if (bytes.size > MAX_FILE_SIZE) throw IllegalStateException("file is larger than 32 MB: $remotePath")

        target.writeBytes(bytes)
    }

    /** Decodes one base64 slice, refusing an answer that is far larger than a slice can be. */
    private fun decodeBase64Chunk(output: String, remotePath: String): ByteArray {
        val text = output.trim()

        if (text.isEmpty()) return ByteArray(0)

        if (text.length > MAX_BASE64_CHUNK_LENGTH) {
            throw IllegalStateException(
                "a chunk of $remotePath is ${text.length} characters, larger than a chunk can be",
            )
        }

        return runCatching { Base64.decode(text, Base64.DEFAULT) }.getOrElse { throwable ->
            throw IllegalStateException("cannot decode $remotePath: ${throwable.message}")
        }
    }

    /** `size:mtime` of the remote file as the shell reports it, `null` when it cannot tell. */
    private suspend fun remoteStamp(quotedRemotePath: String): String? = runCatching {
        val result = execute("stat -c '%s:%Y' $quotedRemotePath")

        result.output.trim().takeIf { result.isSuccessful && it.isNotEmpty() }
    }.getOrNull()

    private fun stampFileOf(target: File): File = File(target.parentFile, target.name + STAMP_SUFFIX)

    private fun readStamp(target: File): String? = runCatching {
        stampFileOf(target).takeIf { file -> file.exists() }?.readText()
    }.getOrNull()

    /** Records what the cached file was copied from; nothing is recorded when it is unknown. */
    private fun writeStamp(target: File, stamp: String?) {
        if (stamp == null) return

        runCatching { stampFileOf(target).writeText(stamp) }
    }

    /**
     * Drops the least recently used entries until the cache is back under [MAX_CACHE_SIZE].
     * [keep] is the entry that has just been written and must not be dropped.
     */
    private fun trimCache(keep: File?) {
        val entries = File(context.cacheDir, CACHE_DIRECTORY).listFiles() ?: return

        var total = entries.sumOf { entry -> sizeOf(entry) }

        if (total <= MAX_CACHE_SIZE) return

        entries.filter { entry -> entry != keep }
            .sortedBy { entry -> entry.lastModified() }
            .forEach { entry ->
                if (total <= MAX_CACHE_SIZE) return@forEach

                val size = sizeOf(entry)
                runCatching { entry.deleteRecursively() }
                total -= size
            }
    }

    private fun sizeOf(file: File): Long {
        if (file.isFile) return file.length()

        return file.listFiles()?.sumOf { child -> sizeOf(child) } ?: 0L
    }

    private fun validPackageName(packageName: String): String {
        val name = packageName.trim()

        // The package name is interpolated into a shell script, everything but a package name
        // would be a command injection
        require(PACKAGE_NAME_REGEX.matches(name)) { "invalid package name: $name" }

        return name
    }

    private suspend fun listDirectory(packageName: String, directory: String): List<RemoteFile> {
        val path = "$DATA_DIRECTORY/$packageName/$directory"

        // The plain shell runs as our own uid and cannot read another app's private directory,
        // `run-as` is the way in for a debuggable app
        val scripts = listOf("ls -1 $path", "run-as $packageName ls -1 $path")
        val errors = mutableListOf<String>()

        scripts.forEach { script ->
            val result = runCatching { execute(script) }.getOrNull() ?: return@forEach

            if (result.isSuccessful) {
                return result.output.lineSequence()
                    .map { line -> line.trim() }
                    .filter { line -> line.isNotEmpty() }
                    .map { fileName -> RemoteFile(name = fileName, path = "$path/$fileName") }
                    .toList()
            }

            errors.add(result.errorText())
        }

        throw IllegalStateException(errors.lastOrNull() ?: "cannot list $path")
    }

    private suspend fun execute(script: String): TerminalResult =
        getSelectedTerminalUseCase().executeNow(SHELL, SHELL_COMMAND_FLAG, script)

    private fun localFile(packageName: String, remotePath: String): File {
        val key = "$packageName:$remotePath"

        val directory = File(
            File(context.cacheDir, CACHE_DIRECTORY),
            (key.hashCode().toLong() and 0xFFFFFFFFL).toString(16),
        )

        return File(directory, remotePath.substringAfterLast('/'))
    }
}

private fun TerminalResult.errorText(): String = errorOutput.trim()
    .ifEmpty { output.trim() }
    .ifEmpty { "exit code $exitCode" }

private fun String.shellQuoted(): String = "'" + replace("'", "'\\''") + "'"
