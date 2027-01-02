package com.f0x1d.logfox.mcp

import com.f0x1d.logfox.nativebridge.LogFoxNative
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Checks the Rust single-pass APK keyword scanner through the JNI bridge, including the
 * reused-buffer `length` prefix (trailing capacity must never be scanned) and the exact
 * ASCII case-folding semantics of the Kotlin BMH fallback.
 */
class ApkKeywordNativeTest {

    @Test
    fun `finds keywords case insensitively in the valid buffer prefix only`() {
        assumeTrue(LogFoxNative.available)

        val keywords = arrayOf("frida", "okhttp", "sha-256", "absent", "overlap", "lap")
        val payload = "\u00ff\u0080FrIdA\u001bShA-256 OverLAP".toByteArray(Charsets.ISO_8859_1)
        // Reused read buffer: capacity larger than the valid bytes, with a keyword in the tail.
        val buffer = ByteArray(payload.size + 64)
        payload.copyInto(buffer)
        "okhttp".toByteArray(Charsets.ISO_8859_1).copyInto(buffer, payload.size)

        assertArrayEquals(
            intArrayOf(0, 2, 4, 5),
            LogFoxNative.apkKeywordScan(buffer, payload.size, keywords),
        )
        assertArrayEquals(
            intArrayOf(0, 2, 4, 5),
            LogFoxNative.apkKeywordScan(buffer, payload.size, keywords),
        )
    }

    @Test
    fun `returns empty array for no matches and rejects invalid length`() {
        assumeTrue(LogFoxNative.available)

        val keywords = arrayOf("frida", "xposed")
        val clean = ByteArray(4096) { (it % 251).toByte() }

        assertEquals(0, LogFoxNative.apkKeywordScan(clean, clean.size, keywords)?.size)
        assertEquals(null, LogFoxNative.apkKeywordScan(clean, clean.size + 1, keywords))
        assertEquals(null, LogFoxNative.apkKeywordScan(clean, -1, keywords))
    }
}
