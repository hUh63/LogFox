package com.f0x1d.logfox.core.io

import java.io.OutputStream
import java.util.zip.ZipOutputStream

/**
 * A ZipOutputStream whose [finish] can be suppressed.
 *
 * ZipOutputStream.close() always calls finish(), which writes the central directory. When the
 * export block fails, that makes a truncated archive look like a complete one; on failure we
 * skip finish() and only release the underlying stream.
 */
private class FailSafeZipOutputStream(delegate: OutputStream) : ZipOutputStream(delegate) {
    @Volatile
    var failed: Boolean = false

    override fun finish() {
        if (failed) return

        try {
            super.finish()
        } catch (t: Throwable) {
            failed = true
            throw t
        }
    }

    override fun close() {
        try {
            super.close()
        } catch (t: Throwable) {
            failed = true
            // DeflaterOutputStream.close() only reaches out.close() after finish() succeeds.
            runCatching { out.close() }
            throw t
        }
    }
}

fun OutputStream.exportToZip(block: ZipOutputStream.() -> Unit) = use { raw ->
    val zip = FailSafeZipOutputStream(raw)
    var blockFailure: Throwable? = null

    try {
        zip.block()
    } catch (t: Throwable) {
        blockFailure = t
        zip.failed = true
        throw t
    } finally {
        runCatching { zip.close() }.onFailure { closeFailure ->
            if (blockFailure == null) throw closeFailure
            blockFailure.addSuppressed(closeFailure)
        }
    }
}
