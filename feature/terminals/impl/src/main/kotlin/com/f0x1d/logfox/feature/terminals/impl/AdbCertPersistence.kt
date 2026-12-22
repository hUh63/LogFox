package com.f0x1d.logfox.feature.terminals.impl

import android.content.Context
import timber.log.Timber
import java.io.File
import java.io.FileInputStream

/**
 * Backup of the kadb host key.
 *
 * kadb keeps its RSA host key in `filesDir/adb/kadb_private_key.pem` (configured in
 * [AdbConnectionManager] so the «Allow USB debugging?» authorisation survives a restart). That
 * one file is the whole authorisation: a wipe of the app cache, a manual cleanup or an
 * interrupted write leaves a fresh process with a brand new key, and the phone then shows the
 * authorization dialog - or, worse, silently refuses the connection while the saved port looks
 * perfectly valid.
 *
 * The key is therefore mirrored to `filesDir/adb_certs/` after every successful pair/connect and
 * put back before `KadbCert.configure` when the primary path is gone. Only the file is copied -
 * no certificate content is ever read, parsed or logged, which is what kadb's API allows: the
 * store exposes the PEM through okio and nothing else.
 *
 * Both files are restricted to the owner (`600`), the same mode a host key has on a desktop.
 *
 * Two things make the copy safe to interrupt: it is written to a temporary file next to the
 * target, checked to be a complete pem (a half-written key is worse than none - it makes the
 * phone pop the authorization dialog for a key that can never work) and only then renamed over
 * it, and the permissions are set on the temporary file *before* the rename, so the final path
 * never exists in a readable-by-others state. Everything runs under one lock: the backup comes
 * from the connect path and the restore from the start-up check, on different threads.
 */
internal object AdbCertPersistence {

    private const val BACKUP_DIR = "adb_certs"
    private const val BACKUP_FILE = "kadb_private_key.pem"

    private const val TEMP_SUFFIX = ".tmp"

    /** An RSA host key is well over a kilobyte; anything shorter is not a key. */
    private const val MIN_PEM_BYTES = 256L

    /** How much of the end of the file is looked at for the pem footer. */
    private const val TAIL_BYTES = 64

    private const val PEM_FOOTER_MARKER = "-----END"

    /**
     * One lock for the object: the mirror runs while a connection is being made and the restore
     * while the process starts, and a copy or a rename running at the same time as the other is
     * what leaves a truncated key behind.
     */
    private val lock = Any()

    private fun backupFile(context: Context): File = File(File(context.filesDir, BACKUP_DIR), BACKUP_FILE)

    /**
     * Mirrors [keyStore] into the backup directory. A no-op while kadb has not created the key
     * yet (the very first connection) and when the backup is already up to date.
     */
    fun backup(context: Context, keyStore: File) {
        synchronized(lock) { backupLocked(context, keyStore) }
    }

    /**
     * Restores the backup when [keyStore] is missing or empty.
     *
     * @return true when a backup was copied back, so the caller can log it.
     */
    fun restoreIfMissing(context: Context, keyStore: File): Boolean =
        synchronized(lock) { restoreIfMissingLocked(context, keyStore) }

    private fun backupLocked(context: Context, keyStore: File) {
        try {
            if (!keyStore.isFile || keyStore.length() <= 0L) return

            val backup = backupFile(context)

            // Already up to date - and complete: a truncated backup of the same length (an
            // interrupted write of an earlier build) must not be taken for a good one
            if (backup.isFile &&
                backup.length() == keyStore.length() &&
                backup.lastModified() >= keyStore.lastModified() &&
                isCompletePem(backup)
            ) {
                return
            }

            if (!copyAtomically(from = keyStore, to = backup)) {
                Timber.w("The ADB host key backup was not written: the copy was not a complete pem")
            }
        } catch (throwable: Throwable) {
            Timber.w(throwable, "Unable to back up the ADB host key")
        }
    }

    private fun restoreIfMissingLocked(context: Context, keyStore: File): Boolean {
        try {
            if (keyStore.isFile && keyStore.length() > 0L) return false

            val backup = backupFile(context)

            if (!backup.isFile || backup.length() <= 0L) return false

            // Restoring a truncated key is worse than restoring none: kadb would keep a key the
            // phone never authorised
            if (!isCompletePem(backup)) {
                Timber.w("The ADB host key backup is not a complete pem, it is not restored")

                return false
            }

            return copyAtomically(from = backup, to = keyStore)
        } catch (throwable: Throwable) {
            Timber.w(throwable, "Unable to restore the ADB host key backup")

            return false
        }
    }

    /**
     * Copies [from] into a temporary file beside [to], checks it and swaps it in with one rename.
     *
     * The rename is what makes the operation all-or-nothing: a reader either sees the previous
     * file or the complete new one, never a half-copied key. Runs with [lock] held.
     */
    private fun copyAtomically(from: File, to: File): Boolean {
        val directory = to.parentFile ?: return false

        if (!directory.exists() && !directory.mkdirs() && !directory.exists()) return false

        val temp = File(directory, to.name + TEMP_SUFFIX)

        // A leftover of an interrupted earlier run: it is ours and it is not a key
        temp.delete()

        try {
            from.copyTo(target = temp, overwrite = true)
        } catch (throwable: Throwable) {
            Timber.w(throwable, "Unable to copy the ADB host key")

            temp.delete()

            return false
        }

        if (!isCompletePem(temp)) {
            temp.delete()

            return false
        }

        // Permissions before the rename: the final path never exists with a wider mode
        restrictToOwner(temp)

        if (!temp.renameTo(to)) {
            temp.delete()

            return false
        }

        return true
    }

    /**
     * True when [file] looks like a whole private key pem: long enough and ending with a pem
     * footer.
     *
     * Only the tail is read - the file is a key of a kilobyte or two and this runs on every
     * backup and restore.
     */
    private fun isCompletePem(file: File): Boolean {
        val length = file.length()

        if (length < MIN_PEM_BYTES) return false

        val tailSize = minOf(length, TAIL_BYTES.toLong()).toInt()
        val tail = ByteArray(tailSize)

        try {
            FileInputStream(file).use { input ->
                input.channel.position(length - tailSize)

                var read = 0

                while (read < tailSize) {
                    val step = input.read(tail, read, tailSize - read)

                    if (step <= 0) break

                    read += step
                }

                if (read < tailSize) return false
            }
        } catch (throwable: Throwable) {
            Timber.w(throwable, "Unable to read the ADB host key")

            return false
        }

        val text = String(tail, Charsets.US_ASCII).trimEnd()

        return text.contains(PEM_FOOTER_MARKER) && text.endsWith("-----")
    }

    /** Owner read/write only - the pem is an unencrypted private key. */
    private fun restrictToOwner(file: File) {
        runCatching {
            // Owner only, in one go: the file never has to be made readable by anyone else first
            file.setReadable(true, true)
            file.setWritable(true, true)
            file.setExecutable(false, false)
        }
    }
}
