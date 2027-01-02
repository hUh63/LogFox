package com.f0x1d.logfox.pcap

import com.f0x1d.logfox.nativebridge.LogFoxNative
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayInputStream

/**
 * End-to-end check of the JNI capture analyser: the synthetic capture is parsed by the Rust
 * engine (liblogfox_native built for the host for unit tests) and mapped back through the JSON
 * bridge into [PcapResult].
 */
class PcapNativeTest {

    @Test
    fun `classic pcap dns and http are parsed through the native engine`() {
        assumeTrue("native library not built for this host", LogFoxNative.available)

        val capture = classicPcap(
            listOf(
                1_700_000_000_000L to ethernetIpv4(
                    17,
                    byteArrayOf(10, 0, 0, 2),
                    byteArrayOf(8, 8, 8, 8),
                    udp(40000, 53, dnsQuery(0x1234, "example.com")),
                ),
                1_700_000_001_000L to ethernetIpv4(
                    17,
                    byteArrayOf(8, 8, 8, 8),
                    byteArrayOf(10, 0, 0, 2),
                    udp(53, 40000, dnsResponse(0x1234, "example.com")),
                ),
            ),
        )

        val result = runBlocking {
            PcapAnalyzer().analyze(ByteArrayInputStream(capture), sourceName = "test.pcap")
        }

        assertEquals("pcap", result.summary.format)
        assertEquals("little", result.summary.byteOrder)
        assertEquals(2, result.summary.packets)
        assertEquals(2, result.summary.udpPackets)
        assertEquals(2, result.summary.dnsRecords)
        assertEquals("example.com", result.dns[0].name)
        assertEquals("A", result.dns[0].typeName)
        assertFalse(result.dns[0].isResponse)
        assertTrue(result.dns[1].isResponse)
        assertEquals(listOf("93.184.216.34"), result.dns[1].addresses)
        assertEquals(300, result.dns[1].ttl)
        assertEquals(1_700_000_000_000L, result.summary.firstTimestampMs)
        assertEquals(1_700_000_001_000L, result.summary.lastTimestampMs)
    }

    @Test
    fun `tcp http transaction is reassembled through the native engine`() {
        assumeTrue("native library not built for this host", LogFoxNative.available)

        val client = byteArrayOf(10, 0, 0, 2)
        val server = byteArrayOf(93, 184.toByte(), 216.toByte(), 34)

        val capture = classicPcap(
            listOf(
                10_000L to ethernetIpv4(6, client, server, tcp(40000, 80, 1000, 0x02, ByteArray(0))),
                10_100L to ethernetIpv4(6, server, client, tcp(80, 40000, 5000, 0x12, ByteArray(0))),
                10_200L to ethernetIpv4(
                    6,
                    client,
                    server,
                    tcp(
                        40000,
                        80,
                        1001,
                        0x18,
                        "GET /index.html HTTP/1.1\r\nHost: example.com\r\nUser-Agent: logfox-test\r\n\r\n".toByteArray(),
                    ),
                ),
                10_300L to ethernetIpv4(
                    6,
                    server,
                    client,
                    tcp(
                        80,
                        40000,
                        5001,
                        0x18,
                        "HTTP/1.1 200 OK\r\nContent-Type: text/html\r\nContent-Length: 2\r\n\r\nhi".toByteArray(),
                    ),
                ),
            ),
        )

        val result = runBlocking {
            PcapAnalyzer().analyze(ByteArrayInputStream(capture), sourceName = "http.pcap")
        }

        assertEquals(1, result.summary.tcpStreams)
        assertEquals(1, result.summary.httpTransactions)
        assertEquals(1, result.streams.size)
        assertTrue(result.streams[0].http)

        val transaction = result.http[0]
        assertEquals("GET", transaction.method)
        assertEquals("/index.html", transaction.target)
        assertEquals("example.com", transaction.host)
        assertEquals(200, transaction.statusCode)
        assertEquals("text/html", transaction.contentType)
        assertNotNull(transaction.requestHeaders["user-agent"])
        assertEquals(transaction.requestBytes, result.streams[0].bytes - transaction.responseBytes)
    }

    @Test
    fun `a broken capture throws a readable error`() {
        assumeTrue("native library not built for this host", LogFoxNative.available)

        val failure = runCatching {
            runBlocking {
                PcapAnalyzer().analyze(ByteArrayInputStream("NOPE1234567890".toByteArray()))
            }
        }.exceptionOrNull()

        assertTrue(failure is PcapImportException)
        assertTrue(failure?.message?.contains("unknown magic") == true)
    }

    private fun classicPcap(packets: List<Pair<Long, ByteArray>>): ByteArray {
        val out = java.io.ByteArrayOutputStream(64)

        fun writeU32(value: Long) {
            out.write((value and 0xFF).toInt())
            out.write(((value ushr 8) and 0xFF).toInt())
            out.write(((value ushr 16) and 0xFF).toInt())
            out.write(((value ushr 24) and 0xFF).toInt())
        }

        // little-endian microsecond magic on the wire: D4 C3 B2 A1
        out.write(byteArrayOf(0xD4.toByte(), 0xC3.toByte(), 0xB2.toByte(), 0xA1.toByte()))
        out.write(byteArrayOf(0, 2, 0, 4))
        out.write(ByteArray(8))
        writeU32(65535)
        writeU32(1)

        packets.forEach { (timestampMs, packet) ->
            writeU32(timestampMs / 1000)
            writeU32((timestampMs % 1000) * 1000)
            writeU32(packet.size.toLong())
            writeU32(packet.size.toLong())
            out.write(packet)
        }

        return out.toByteArray()
    }

    private fun ethernetIpv4(protocol: Int, src: ByteArray, dst: ByteArray, payload: ByteArray): ByteArray {
        val out = java.io.ByteArrayOutputStream(payload.size + 34)
        out.write(byteArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11))
        out.write(byteArrayOf(0x08, 0x00))
        out.write(0x45)
        out.write(0)
        val total = 20 + payload.size
        out.write((total ushr 8) and 0xFF)
        out.write(total and 0xFF)
        out.write(byteArrayOf(0, 0, 0, 0))
        out.write(64)
        out.write(protocol)
        out.write(byteArrayOf(0, 0))
        out.write(src)
        out.write(dst)
        out.write(payload)
        return out.toByteArray()
    }

    private fun udp(sport: Int, dport: Int, payload: ByteArray): ByteArray {
        val out = java.io.ByteArrayOutputStream(payload.size + 8)
        fun u16(value: Int) {
            out.write((value ushr 8) and 0xFF)
            out.write(value and 0xFF)
        }
        u16(sport)
        u16(dport)
        u16(8 + payload.size)
        u16(0)
        out.write(payload)
        return out.toByteArray()
    }

    private fun tcp(sport: Int, dport: Int, seq: Long, flags: Int, payload: ByteArray): ByteArray {
        val out = java.io.ByteArrayOutputStream(payload.size + 20)
        fun u16(value: Int) {
            out.write((value ushr 8) and 0xFF)
            out.write(value and 0xFF)
        }
        fun u32(value: Long) {
            out.write(((value ushr 24) and 0xFF).toInt())
            out.write(((value ushr 16) and 0xFF).toInt())
            out.write(((value ushr 8) and 0xFF).toInt())
            out.write((value and 0xFF).toInt())
        }
        u16(sport)
        u16(dport)
        u32(seq)
        u32(0)
        out.write(0x50)
        out.write(flags)
        u16(65535)
        u16(0)
        u16(0)
        out.write(payload)
        return out.toByteArray()
    }

    private fun dnsName(name: String): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        name.split('.').forEach { label ->
            out.write(label.length)
            out.write(label.toByteArray())
        }
        out.write(0)
        return out.toByteArray()
    }

    private fun dnsQuery(id: Int, name: String): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        out.write((id ushr 8) and 0xFF)
        out.write(id and 0xFF)
        out.write(byteArrayOf(0x01, 0x00))
        out.write(byteArrayOf(0, 1, 0, 0, 0, 0, 0, 0))
        out.write(dnsName(name))
        out.write(byteArrayOf(0, 1, 0, 1))
        return out.toByteArray()
    }

    private fun dnsResponse(id: Int, name: String): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        out.write((id ushr 8) and 0xFF)
        out.write(id and 0xFF)
        out.write(byteArrayOf(0x81.toByte(), 0x80.toByte()))
        out.write(byteArrayOf(0, 1, 0, 1, 0, 0, 0, 0))
        out.write(dnsName(name))
        out.write(byteArrayOf(0, 1, 0, 1))
        out.write(byteArrayOf(0xC0.toByte(), 0x0C))
        out.write(byteArrayOf(0, 1, 0, 1))
        out.write(byteArrayOf(0, 0, 0x01, 0x2C.toByte()))
        out.write(byteArrayOf(0, 4))
        out.write(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))
        return out.toByteArray()
    }
}
