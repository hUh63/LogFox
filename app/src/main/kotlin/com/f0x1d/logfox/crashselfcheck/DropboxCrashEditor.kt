package com.f0x1d.logfox.crashselfcheck

import android.util.Base64
import com.f0x1d.logfox.feature.terminals.api.domain.GetSelectedTerminalUseCase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import javax.inject.Singleton

/** One file of `/data/system/dropbox`, as listed by [DropboxCrashEditor.listFiles]. */
data class DropboxFileEntry(
    val name: String,
    val tag: String,
    val timestamp: Long,
)

/** Result of an edit operation on the system dropbox. */
sealed interface DropboxEditResult {
    data class Success(val message: String = "") : DropboxEditResult

    data class Failure(val message: String) : DropboxEditResult
}

/**
 * Create / overwrite / delete / restore entries of the *system* dropbox
 * (`/data/system/dropbox/<tag>@<epochMillis>.txt`), for the crash self-check screen.
 *
 * Only root can do this: a shell (Shizuku, wireless ADB, uid 2000) can read the dropbox through
 * `dumpsys dropbox --print` but SELinux does not let it write under `/data/system`. Rather than
 * pretending, [isRoot] answers that up front and the screen tells the user when root is needed.
 *
 * Every destructive step keeps a `.lfbak` copy next to the original, so [restore] can put the
 * exact bytes back. The file is written through a temporary file + `mv` (atomic rename), then
 * `chown system:system`, `chmod 600` and `restorecon` restore the ownership, mode and SELinux
 * label the system service expects - without those the entry would disappear or be unreadable.
 */
@Singleton
class DropboxCrashEditor @Inject constructor(
    private val getSelectedTerminalUseCase: GetSelectedTerminalUseCase,
) {

    companion object {
        const val DIR = "/data/system/dropbox"
        const val BACKUP_SUFFIX = ".lfbak"
        const val COMMAND_TIMEOUT_MS = 20_000L
        const val MAX_LISTED = 60
        const val MAX_READ_CHARS = 32 * 1024

        private val TAG_REGEX = Regex("""[A-Za-z0-9_.-]+""")
        private val NAME_REGEX = Regex("""[A-Za-z0-9_.@-]+""")
    }

    private data class CommandOutput(
        val ok: Boolean,
        val output: String,
        val error: String,
    )

    /** True when the selected terminal runs as uid 0 (root). */
    suspend fun isRoot(): Boolean {
        val result = run("id", "-u") ?: return false

        return result.ok && result.output.trim() == "0"
    }

    /** Files currently in the dropbox directory, newest first. */
    suspend fun listFiles(): List<DropboxFileEntry> {
        val result = run("ls", "-1", DIR) ?: return emptyList()

        if (!result.ok) return emptyList()

        return result.output.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.endsWith(BACKUP_SUFFIX) && NAME_REGEX.matches(it) }
            .map { name -> toEntry(name) }
            .sortedByDescending { it.timestamp }
            .take(MAX_LISTED)
    }

    /** First [MAX_READ_CHARS] of an entry, for prefilling the edit dialog. */
    suspend fun readBody(name: String): String {
        if (!NAME_REGEX.matches(name)) return ""

        val result = run("head", "-c", MAX_READ_CHARS.toString(), "$DIR/$name") ?: return ""

        return if (result.ok) result.output else ""
    }

    /** Creates `<tag>@<epochMillis>.txt` with [body]; refuses to overwrite an existing entry. */
    suspend fun create(tag: String, epochMillis: Long, body: String): DropboxEditResult {
        if (!TAG_REGEX.matches(tag)) return DropboxEditResult.Failure("invalid tag")

        val name = "$tag@$epochMillis.txt"

        if (listFiles().any { it.name == name }) {
            return DropboxEditResult.Failure("entry already exists")
        }

        return writeEntry(name, body)
    }

    /** Replaces the body of an existing entry, keeping a `.lfbak` copy of the original. */
    suspend fun overwrite(name: String, body: String): DropboxEditResult {
        if (!NAME_REGEX.matches(name)) return DropboxEditResult.Failure("invalid name")

        backup(name)?.let { return it }

        return writeEntry(name, body)
    }

    /** Deletes an entry after keeping a `.lfbak` copy. */
    suspend fun delete(name: String): DropboxEditResult {
        if (!NAME_REGEX.matches(name)) return DropboxEditResult.Failure("invalid name")

        backup(name)?.let { return it }

        val result = run("rm", "-f", "$DIR/$name")

        return if (result?.ok == true) {
            DropboxEditResult.Success(name)
        } else {
            DropboxEditResult.Failure(result?.error?.take(200).orEmpty().ifEmpty { "rm failed" })
        }
    }

    /** Puts the `.lfbak` copy back over the entry. */
    suspend fun restore(name: String): DropboxEditResult {
        if (!NAME_REGEX.matches(name)) return DropboxEditResult.Failure("invalid name")

        val result = run("sh", "-c", "cp -f '$DIR/$name$BACKUP_SUFFIX' '$DIR/$name'; chown system:system '$DIR/$name'; chmod 600 '$DIR/$name'; restorecon '$DIR/$name' 2>/dev/null || true")

        return if (result?.ok == true) {
            DropboxEditResult.Success(name)
        } else {
            DropboxEditResult.Failure(result?.error?.take(200).orEmpty().ifEmpty { "restore failed" })
        }
    }

    /** Whether a backup exists for [name]. */
    suspend fun hasBackup(name: String): Boolean {
        if (!NAME_REGEX.matches(name)) return false

        val result = run("test", "-f", "$DIR/$name$BACKUP_SUFFIX") ?: return false

        return result.ok
    }

    private suspend fun backup(name: String): DropboxEditResult? {
        // cp -n: never overwrite an older backup with a newer (already edited) body
        val result = run("sh", "-c", "test -e '$DIR/$name$BACKUP_SUFFIX' || cp -f '$DIR/$name' '$DIR/$name$BACKUP_SUFFIX'")

        return if (result?.ok == true) {
            null
        } else {
            DropboxEditResult.Failure("backup failed: ${result?.error?.take(120).orEmpty()}")
        }
    }

    private suspend fun writeEntry(name: String, body: String): DropboxEditResult {
        val target = "$DIR/$name"
        val temp = "$DIR/.lftmp.$name"
        val encoded = Base64.encodeToString(body.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)

        // The payload travels base64-encoded: no quote, newline or `$` can break the script, and
        // the rename is atomic so the system service never sees a half-written entry
        val script = "set -e; printf '%s' '$encoded' | base64 -d > '$temp'; chown system:system '$temp'; " +
            "chmod 600 '$temp'; restorecon '$temp' 2>/dev/null || true; mv -f '$temp' '$target'"

        val result = run("sh", "-c", script)

        return if (result?.ok == true) {
            DropboxEditResult.Success(name)
        } else {
            run("rm", "-f", temp)
            DropboxEditResult.Failure(result?.error?.take(200).orEmpty().ifEmpty { "write failed" })
        }
    }

    private fun toEntry(name: String): DropboxFileEntry {
        val at = name.lastIndexOf('@')

        if (at <= 0) return DropboxFileEntry(name = name, tag = name, timestamp = 0L)

        val tag = name.substring(0, at)
        val rest = name.substring(at + 1).substringBefore('.')
        val timestamp = rest.toLongOrNull() ?: 0L

        return DropboxFileEntry(name = name, tag = tag, timestamp = timestamp)
    }

    private suspend fun run(vararg command: String): CommandOutput? = try {
        withTimeoutOrNull(COMMAND_TIMEOUT_MS) {
            val result = getSelectedTerminalUseCase().executeNow(*command)

            CommandOutput(
                ok = result.isSuccessful,
                output = result.output,
                error = result.errorOutput,
            )
        }
    } catch (throwable: Throwable) {
        if (throwable is CancellationException) throw throwable

        null
    }
}
