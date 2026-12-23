package com.f0x1d.logfox.core.io

import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

fun ZipOutputStream.putZipEntry(name: String, content: ByteArray) {
    val entry = ZipEntry(name)
    putNextEntry(entry)

    write(content, 0, content.size)
    closeEntry()
}

fun ZipOutputStream.putZipEntry(name: String, file: File) {
    // Fail before creating the entry: a deleted source or a directory would otherwise leave a
    // half-written zip at the user's chosen destination. isFile() (not exists()) rejects
    // directories as well; opening the stream before putNextEntry also surfaces IO errors early.
    require(file.isFile) { "Missing file for zip entry $name" }

    file.inputStream().use { input ->
        putNextEntry(ZipEntry(name))
        input.copyTo(this)
        closeEntry()
    }
}
