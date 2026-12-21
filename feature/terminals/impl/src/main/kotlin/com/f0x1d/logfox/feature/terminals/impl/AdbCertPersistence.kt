package com.f0x1d.logfox.feature.terminals.impl

import android.content.Context
import timber.log.Timber
import java.io.File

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
 */
internal object AdbCertPersistence {

    private const val BACKUP_DIR = "adb_certs"
    private const val BACKUP_FILE = "kadb_private_key.pem"

    private fun backupFile(context: Context): File = File(File(context.filesDir, BACKUP_DIR), BACKUP_FILE)

    /**
     * Mirrors [keyStore] into the backup directory. A no-op while kadb has not created the key
     * yet (the very first connection) and when the backup is already up to date.
     */
    fun backup(context: Context, keyStore: File) {
        try {
            if (!keyStore.isFile || keyStore.length() <= 0L) return

            val backup = backupFile(context)

            if (backup.isFile &&
                backup.length() == keyStore.length() &&
                backup.lastModified() >= keyStore.lastModified()
            ) {
                return
            }

            backup.parentFile?.let { dir -> if (!dir.exists()) dir.mkdirs() }

            keyStore.copyTo(backup, overwrite = true)
            restrictToOwner(backup)
        } catch (throwable: Throwable) {
            Timber.w(throwable, "Unable to back up the ADB host key")
        }
    }

    /**
     * Restores the backup when [keyStore] is missing or empty.
     *
     * @return true when a backup was copied back, so the caller can log it.
     */
    fun restoreIfMissing(context: Context, keyStore: File): Boolean {
        try {
            if (keyStore.isFile && keyStore.length() > 0L) return false

            val backup = backupFile(context)

            if (!backup.isFile || backup.length() <= 0L) return false

            keyStore.parentFile?.let { dir -> if (!dir.exists()) dir.mkdirs() }

            backup.copyTo(keyStore, overwrite = true)
            restrictToOwner(keyStore)

            return true
        } catch (throwable: Throwable) {
            Timber.w(throwable, "Unable to restore the ADB host key backup")

            return false
        }
    }

    /** Owner read/write only - the pem is an unencrypted private key. */
    private fun restrictToOwner(file: File) {
        runCatching {
            file.setReadable(false, false)
            file.setWritable(false, false)
            file.setExecutable(false, false)
            file.setReadable(true, true)
            file.setWritable(true, true)
        }
    }
}
