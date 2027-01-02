package com.f0x1d.logfox.sensitive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class SensitiveDetectorTest {

    @Test
    fun `plain prose yields no matches`() {
        assertTrue(SensitiveDetector.detect("the quick brown fox jumps over the lazy dog 12345").isEmpty())
    }

    @Test
    fun `algorithm words need ascii word boundaries`() {
        // "aesX" / "Xaes" are part of larger identifiers, not mentions
        assertTrue(SensitiveDetector.detect("aesX Xaes").isEmpty())

        val kinds = SensitiveDetector.detect("using AES/CBC and notXdes or desX")
            .filter { it.kind == SensitiveKind.ALGORITHM_MENTION }
            .map { it.value }

        assertEquals(listOf("AES", "CBC"), kinds)
    }

    @Test
    fun `sha spellings and mixed case are recognised`() {
        val matches = SensitiveDetector.detect("sha-256 SHA256 SHA-1 and Sha224")
            .filter { it.kind == SensitiveKind.ALGORITHM_MENTION }

        // MAX_ALGORITHM_MENTIONS caps the list at three distinct names
        assertEquals(listOf("sha-256", "SHA256", "SHA-1"), matches.map { it.value })
    }

    @Test
    fun `sha with a bad trailing digit is not matched`() {
        assertTrue(
            SensitiveDetector.detect("SHA2567 SHA-1256")
                .none { it.kind == SensitiveKind.ALGORITHM_MENTION },
        )
    }

    @Test
    fun `same algorithm in two cases counts once under turkish locale`() {
        val previous = Locale.getDefault()

        try {
            Locale.setDefault(Locale("tr", "TR"))

            val mentions = SensitiveDetector.detect("ripemd RIPEMD")
                .filter { it.kind == SensitiveKind.ALGORITHM_MENTION }

            assertEquals(1, mentions.size)
            assertEquals("ripemd", mentions[0].value)
        } finally {
            Locale.setDefault(previous)
        }
    }

    @Test
    fun `jwt header and payload are described and its segments are not reported as base64`() {
        val token = "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9." +
            "eyJzdWIiOiI0MiIsIm5hbWUiOiJKb2huIn0." +
            "c2lnbmF0dXJlMTIz"

        val matches = SensitiveDetector.detect("Authorization: Bearer $token")

        val jwt = matches.filter { it.kind == SensitiveKind.JWT }

        assertEquals(1, jwt.size)
        assertEquals(token, jwt[0].value)
        assertTrue(jwt[0].description.contains("alg=HS256"))
        assertTrue(jwt[0].description.contains("typ=JWT"))
        assertTrue(jwt[0].description.contains("\"sub\":\"42\""))
        assertFalse(matches.any { it.kind == SensitiveKind.BASE64 })
    }

    @Test
    fun `labelled secret extracts the value without the label`() {
        val matches = SensitiveDetector.detect("password=hunter2 token: abcdef")

        val secrets = matches.filter { it.kind == SensitiveKind.LABELED_SECRET }

        assertEquals(listOf("hunter2", "abcdef"), secrets.map { it.value })
        assertEquals("labelled credential (password)", secrets[0].description)
    }

    @Test
    fun `hex digest uuid and base64 are classified`() {
        val digest = "d41d8cd98f00b204e9800998ecf8427e"
        val uuid = "123e4567-e89b-12d3-a456-426614174000"
        val base64 = "Zm9vYmFy".repeat(6)

        assertEquals(
            listOf(SensitiveKind.HEX_MD5),
            SensitiveDetector.detect("hash=$digest").filter { it.kind != SensitiveKind.ALGORITHM_MENTION }
                .map { it.kind },
        )
        assertEquals(
            listOf(SensitiveKind.UUID),
            SensitiveDetector.detect("id=$uuid").map { it.kind },
        )
        val blob = SensitiveDetector.detect("blob $base64")
        assertEquals(listOf(SensitiveKind.BASE64), blob.map { it.kind })
        assertEquals(base64, blob[0].value)
    }

    @Test
    fun `empty values and short lines are ignored`() {
        assertTrue(SensitiveDetector.detect("").isEmpty())
        assertTrue(SensitiveDetector.detect("token=").isEmpty())
        assertTrue(SensitiveDetector.detect("use AES-256").any { it.kind == SensitiveKind.ALGORITHM_MENTION })
    }
}
