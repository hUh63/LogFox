package com.f0x1d.logfox.dex

import com.f0x1d.logfox.nativebridge.LogFoxNative
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

/**
 * End-to-end checks of the Rust dex parser through the JNI bridge: a minimal dex is assembled
 * byte by byte, parsed, and compared with what the format says is in it.
 */
class DexNativeTest {

    @Test
    fun `parses header classes and api refs through the native parser`() {
        assumeTrue(LogFoxNative.available)

        val dex = buildDex()
        val scan = DexFileParser.parse(dex, "classes.dex")

        assertEquals("com.Example", scan.classes.single().javaName)
        assertEquals("java.lang.Object", scan.classes.single().superclass)
        assertEquals(1, scan.classes.single().methodCount)
        assertEquals(0, scan.classes.single().fieldCount)
        assertFalse(scan.truncated)
        assertEquals("com.Example", scan.apiRefs.getValue("com.Example#main").single())
    }

    @Test
    fun `reads class members on demand through the native parser`() {
        assumeTrue(LogFoxNative.available)

        val dex = buildDex()
        val scan = DexFileParser.parse(dex, "classes.dex")
        val members = DexFileParser.parseClassMembers(dex, scan.classes.single().classDataOff)

        assertEquals("main", members.methods.single().name)
        assertEquals("com.Example", members.methods.single().owner)
        assertEquals("() -> void", members.methods.single().signature)
        assertTrue(members.fields.isEmpty())
        assertFalse(members.truncated)
    }

    @Test
    fun `scans and searches the string table through the native parser`() {
        assumeTrue(LogFoxNative.available)

        val dex = buildDex()

        val keywordScan = DexFileParser.scanStrings(dex, arrayOf("main", "absent"), 100)

        assertEquals(6, keywordScan.decoded)
        assertEquals("main", keywordScan.hits.single().needle)
        assertEquals(1, keywordScan.hits.single().count)

        val contains = DexFileParser.searchStrings(
            bytes = dex,
            query = "EXAMPLE",
            regex = false,
            maxResults = 10,
            maxLength = 64,
        )

        assertFalse(contains.fallback)
        assertEquals("Lcom/Example;", contains.matches.single().value)
        assertEquals(0, contains.matches.single().index)

        val regex = DexFileParser.searchStrings(
            bytes = dex,
            query = "hello\\s+世.",
            regex = true,
            maxResults = 10,
            maxLength = 64,
        )

        assertFalse(regex.fallback)
        assertEquals("hello 世界", regex.matches.single().value)

        // A backreference is rejected by the linear engine: the caller gets fallback=true
        val unsupported = DexFileParser.searchStrings(
            bytes = dex,
            query = "(a+)\\1",
            regex = true,
            maxResults = 10,
            maxLength = 64,
        )

        assertTrue(unsupported.fallback)
    }

    @Test
    fun `rejects a corrupt header with a format exception`() {
        assumeTrue(LogFoxNative.available)

        val broken = buildDex().also { it[0] = 'x'.code.toByte() }

        var failed = false

        try {
            DexFileParser.parse(broken, "classes.dex")
        } catch (error: DexFormatException) {
            failed = error.message.orEmpty().contains("bad magic")
        }

        assertTrue(failed)
    }

    private fun buildDex(): ByteArray {
        val strings = listOf("Lcom/Example;", "Ljava/lang/Object;", "main", "V", "Ljava/lang/String;", "hello 世界")

        val dex = ByteArrayOutputStream()
        dex.write(ByteArray(DexFileParser.HEADER_SIZE))

        fun u32(value: Int) {
            dex.write(value and 0xFF)
            dex.write((value ushr 8) and 0xFF)
            dex.write((value ushr 16) and 0xFF)
            dex.write((value ushr 24) and 0xFF)
        }

        fun u16(value: Int) {
            dex.write(value and 0xFF)
            dex.write((value ushr 8) and 0xFF)
        }

        fun uleb(value: Int) {
            var remaining = value

            while (true) {
                var byte = remaining and 0x7F
                remaining = remaining ushr 7
                if (remaining != 0) byte = byte or 0x80
                dex.write(byte)
                if (remaining == 0) break
            }
        }

        val stringIdsOff = dex.size()

        repeat(strings.size) { u32(0) }

        val typeIdsOff = dex.size()

        for (index in listOf(0, 1, 4, 3)) u32(index)

        val protoIdsOff = dex.size()

        u32(0)
        u32(3)
        u32(0)

        val fieldIdsOff = dex.size()

        u16(0)
        u16(2)
        u32(2)

        val methodIdsOff = dex.size()

        u16(0)
        u16(0)
        u32(2)

        val classDefsOff = dex.size()

        repeat(8) { u32(0) }

        while (dex.size() % 4 != 0) dex.write(0)

        val codeOff = dex.size()

        u16(1)
        u16(0)
        u16(1)
        u16(0)
        u32(0)
        u32(3)
        u16(0x6e or (1 shl 12))
        u16(0)
        u16(0)

        val classDataOff = dex.size()

        uleb(0)
        uleb(0)
        uleb(1)
        uleb(0)
        uleb(0)
        uleb(1)
        uleb(codeOff)

        val offsets = ArrayList<Int>()

        for (value in strings) {
            offsets.add(dex.size())

            uleb(value.length)

            for (unit in value.encodeToByteArray()) {
                dex.write(unit.toInt() and 0xFF)
            }

            dex.write(0)
        }

        val bytes = dex.toByteArray()

        val endian = 0x12345678

        "dex\n035\u0000".toByteArray(Charsets.US_ASCII).copyInto(bytes, 0)
        writeInt(bytes, 0x20, bytes.size)
        writeInt(bytes, 0x24, DexFileParser.HEADER_SIZE)
        writeInt(bytes, 0x28, endian)
        writeInt(bytes, 0x34, 0)
        writeInt(bytes, 0x38, strings.size)
        writeInt(bytes, 0x3C, stringIdsOff)
        writeInt(bytes, 0x40, 4)
        writeInt(bytes, 0x44, typeIdsOff)
        writeInt(bytes, 0x48, 1)
        writeInt(bytes, 0x4C, protoIdsOff)
        writeInt(bytes, 0x50, 1)
        writeInt(bytes, 0x54, fieldIdsOff)
        writeInt(bytes, 0x58, 1)
        writeInt(bytes, 0x5C, methodIdsOff)
        writeInt(bytes, 0x60, 1)
        writeInt(bytes, 0x64, classDefsOff)

        for ((index, offset) in offsets.withIndex()) writeInt(bytes, stringIdsOff + index * 4, offset)

        writeInt(bytes, classDefsOff, 0)
        writeInt(bytes, classDefsOff + 4, 1)
        writeInt(bytes, classDefsOff + 8, 1)
        writeInt(bytes, classDefsOff + 12, 0)
        writeInt(bytes, classDefsOff + 16, -1)
        writeInt(bytes, classDefsOff + 20, 0)
        writeInt(bytes, classDefsOff + 24, classDataOff)
        writeInt(bytes, classDefsOff + 28, 0)

        return bytes
    }

    private fun writeInt(bytes: ByteArray, offset: Int, value: Int) {
        bytes[offset] = (value and 0xFF).toByte()
        bytes[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        bytes[offset + 2] = ((value ushr 16) and 0xFF).toByte()
        bytes[offset + 3] = ((value ushr 24) and 0xFF).toByte()
    }
}
