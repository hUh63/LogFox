package com.f0x1d.logfox.feature.export.impl.data

import java.io.FilterOutputStream
import java.io.OutputStream

/**
 * Counts the bytes that pass through it.
 *
 * The export result reports the size of what was written ("exported 12 345 lines (1.2 MB)").
 * Counting the characters of the payload would be wrong for UTF-8 (a CJK log line is up to
 * three times larger on disk) and re-reading the finished file just to measure it turns a
 * streamed export into a second full pass - the sink counts while it writes instead.
 *
 * `write(byte[], int, int)` is overridden to hand the whole array to the delegate: the
 * inherited `FilterOutputStream` implementation calls `write(int)` once per byte.
 */
internal class CountingOutputStream(
    delegate: OutputStream,
) : FilterOutputStream(delegate) {

    var bytesWritten: Long = 0L
        private set

    override fun write(b: Int) {
        out.write(b)
        bytesWritten += 1
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        out.write(b, off, len)
        bytesWritten += len
    }
}
