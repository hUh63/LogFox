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

        const val CACHE_DIRECTORY = "dataviewer"

        const val MAX_FILE_SIZE = 32L * 1024 * 1024

        /** Base64 inflates the payload by 4/3, the encoded output is rejected before decoding. */
        const val MAX_BASE64_LENGTH = MAX_FILE_SIZE / 3 * 4 + 4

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

            return@withContext target
        }

        val encoded = execute("base64 $quotedRemotePath")

        if (!encoded.isSuccessful) throw IllegalStateException(encoded.errorText())

        val output = encoded.output.trim()
        if (output.length > MAX_BASE64_LENGTH) throw IllegalStateException("file is larger than 32 MB: $remotePath")

        val bytes = runCatching { Base64.decode(output, Base64.DEFAULT) }.getOrElse { throwable ->
            throw IllegalStateException("cannot decode $remotePath: ${throwable.message}")
        }

        if (bytes.size > MAX_FILE_SIZE) throw IllegalStateException("file is larger than 32 MB: $remotePath")

        target.writeBytes(bytes)

        target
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
