package com.f0x1d.logfox.sensitive

import java.io.ByteArrayOutputStream

/**
 * Pure-Kotlin credential / algorithm sniffer: what of a log line is worth showing in the
 * «credentials and algorithms» panel.
 *
 * It is the read-only, richer cousin of the «only credentials» filter
 * (`LogSecretFocus` in the logging presentation module): the filter answers "does this line
 * contain a secret?" with one boolean and no allocation, this answers "what exactly, and what
 * kind is it" with a bounded list of values the user can copy.
 *
 * Detection, most specific first, every hit occupying its character range so a JWT does not also
 * come back as three base64 blobs:
 *
 * 1. **JWT** - three base64url segments starting with `eyJ`. The header and payload are decoded
 *    (never verified) to read `alg` / `typ` and to preview the claims.
 * 2. **Labelled secret** - `password=...`, `token: ...`, `api_key=...` and friends.
 * 3. **Hex digest** - 32..128 hex characters, classified by length into MD5 / SHA-1 / SHA-224 /
 *    SHA-256 / SHA-384 / SHA-512.
 * 4. **Base64 blob** - 40+ base64 characters: a key or a cipher text pasted into a log.
 * 5. **UUID**.
 * 6. **Algorithm mention** - AES / DES / RSA / GCM / CBC / SHA-256 / HMAC ... as a word.
 *
 * Nothing here logs, reads a file or touches the network, and no value is ever written anywhere:
 * the values only live in the process-wide ring buffer of [SensitiveEventStore]. Every value is
 * capped at [MAX_VALUE_CHARS] so a line containing a megabyte of base64 cannot allocate anything
 * near that size.
 */
object SensitiveDetector {

    /** Upper bound of hits one line can contribute - a stack trace full of hashes stays readable. */
    const val MAX_MATCHES_PER_LINE = 6

    /** Cap of a single value. Longer ones are cut and flagged as [SensitiveMatch.truncated]. */
    const val MAX_VALUE_CHARS = 4096

    private const val MIN_LINE_LENGTH = 8

    private const val MAX_ALGORITHM_MENTIONS = 3
    private const val MAX_JWT_PAYLOAD_PREVIEW_CHARS = 160

    /** Same pattern as the «only credentials» filter: a JWT always starts with a `{` header. */
    private val jwtRegex = Regex("""eyJ[A-Za-z0-9_-]{6,}\.[A-Za-z0-9_-]{6,}\.[A-Za-z0-9_-]{6,}""")

    private val labeledSecretRegex = Regex(
        """(?i)(?:password|passwd|pwd|secret|token|apikey|api_key|authorization|private_?key|access_?key)\s*[=:]\s*(\S{4,})""",
    )

    private val hexDigestRegex = Regex("""(?<![0-9a-fA-F])[0-9a-fA-F]{32,128}(?![0-9a-fA-F])""")

    private val base64Regex = Regex("""(?<![A-Za-z0-9+/])[A-Za-z0-9+/]{40,}={0,2}(?![A-Za-z0-9+/=])""")

    private val uuidRegex = Regex(
        """(?<![0-9a-fA-F])[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}(?![0-9a-fA-F])""",
    )

    private val algorithmRegex = Regex(
        """(?i)(?<![A-Za-z0-9])(?:AES|DES|3DES|RSA|RC4|ChaCha20|Blowfish|SM3|SM4|GCM|CBC|ECB|CTR|CFB|OFB""" +
            """|SHA-?1|SHA-?224|SHA-?256|SHA-?384|SHA-?512|MD5|HMAC|PBKDF2|OAEP|PKCS5Padding|ECDSA|ECDH""" +
            """|X25519|RIPEMD)(?![A-Za-z0-9])""",
    )

    private const val BASE64_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

    /** `Authorization: Bearer x` - the word in front of the credential is not the credential. */
    private val HTTP_AUTH_SCHEMES = setOf("bearer", "basic", "digest", "negotiate")

    /** Never throws: a malformed line simply yields fewer hits. */
    fun detect(content: String): List<SensitiveMatch> {
        if (content.length < MIN_LINE_LENGTH) return emptyList()

        val matches = ArrayList<SensitiveMatch>(4)
        val occupied = ArrayList<IntRange>(4)

        fun add(kind: SensitiveKind, value: String, description: String, range: IntRange) {
            if (matches.size >= MAX_MATCHES_PER_LINE || value.isEmpty()) return

            // The most specific kind wins the characters it covers
            if (occupied.any { taken -> taken.first <= range.last && range.first <= taken.last }) return

            occupied.add(range)

            val truncated = value.length > MAX_VALUE_CHARS

            matches.add(
                SensitiveMatch(
                    kind = kind,
                    value = if (truncated) value.take(MAX_VALUE_CHARS) else value,
                    description = description,
                    truncated = truncated,
                ),
            )
        }

        // 1. JWT - the most specific thing a log line can carry
        if (content.contains("eyJ")) {
            for (match in jwtRegex.findAll(content)) {
                if (matches.size >= MAX_MATCHES_PER_LINE) break

                add(SensitiveKind.JWT, match.value, describeJwt(match.value), match.range)
            }
        }

        // 2. A labelled credential ("token=...", "password: ...")
        if (content.indexOf('=') >= 0 || content.indexOf(':') >= 0) {
            for (match in labeledSecretRegex.findAll(content)) {
                if (matches.size >= MAX_MATCHES_PER_LINE) break

                val value = match.groups[1] ?: continue

                // `Authorization: Bearer <token>`: "Bearer" is the scheme, not the credential.
                // The token behind it is picked up by the JWT or base64 pass, and reporting the
                // scheme word would only add a row that tells nobody anything
                if (value.value.lowercase() in HTTP_AUTH_SCHEMES) continue

                add(
                    kind = SensitiveKind.LABELED_SECRET,
                    value = value.value,
                    description = "labelled credential (${match.value.takeWhile { it != '=' && it != ':' }.trim()})",
                    range = value.range,
                )
            }
        }

        // 3. Hex digests, classified by length
        if (content.length >= 32) {
            for (match in hexDigestRegex.findAll(content)) {
                if (matches.size >= MAX_MATCHES_PER_LINE) break

                val value = match.value

                add(
                    kind = hexKind(value.length),
                    value = value,
                    description = "hex digest, ${value.length} chars",
                    range = match.range,
                )
            }
        }

        // 4. Long base64 blobs; a hex digest above is also valid base64, so both orders matter
        if (content.length >= 40) {
            for (match in base64Regex.findAll(content)) {
                if (matches.size >= MAX_MATCHES_PER_LINE) break

                val value = match.value

                add(
                    kind = SensitiveKind.BASE64,
                    value = value,
                    description = "base64 blob, ${value.length} chars",
                    range = match.range,
                )
            }
        }

        // 5. UUIDs
        if (content.length >= 36) {
            for (match in uuidRegex.findAll(content)) {
                if (matches.size >= MAX_MATCHES_PER_LINE) break

                add(SensitiveKind.UUID, match.value, "UUID", match.range)
            }
        }

        // 6. Cipher / digest names mentioned as a word
        var algorithmMentions = 0
        val seenAlgorithms = HashSet<String>(4)

        for (match in algorithmRegex.findAll(content)) {
            if (matches.size >= MAX_MATCHES_PER_LINE || algorithmMentions >= MAX_ALGORITHM_MENTIONS) break

            val token = match.value

            if (!seenAlgorithms.add(token.uppercase())) continue

            algorithmMentions++

            add(
                kind = SensitiveKind.ALGORITHM_MENTION,
                value = token,
                description = "algorithm name",
                range = match.range,
            )
        }

        return matches
    }

    private fun hexKind(length: Int): SensitiveKind = when (length) {
        32 -> SensitiveKind.HEX_MD5
        40 -> SensitiveKind.HEX_SHA1
        56 -> SensitiveKind.HEX_SHA224
        64 -> SensitiveKind.HEX_SHA256
        96 -> SensitiveKind.HEX_SHA384
        128 -> SensitiveKind.HEX_SHA512
        else -> SensitiveKind.HEX_OTHER
    }

    /**
     * `JWT alg=HS256 typ=JWT · payload: {"sub":"42",...}` - decoded, never verified: the panel
     * shows what a token claims, not that the claim is true.
     */
    private fun describeJwt(token: String): String {
        val parts = token.split('.')
        if (parts.size < 2) return "JWT"

        val header = decodeBase64(parts[0], urlSafe = true)
        val payload = decodeBase64(parts[1], urlSafe = true)

        return buildString {
            append("JWT")

            header?.let { json ->
                jsonStringField(json, "alg")?.let { append(" alg=").append(it) }
                jsonStringField(json, "typ")?.let { append(" typ=").append(it) }
            }

            // A claims set is a JSON object. Anything else decoded from the middle segment is
            // not shown: the preview would be binary noise, not a claim
            payload?.takeIf { it.trimStart().startsWith("{") }?.let { json ->
                val preview = json
                    .substring(0, minOf(json.length, MAX_JWT_PAYLOAD_PREVIEW_CHARS))
                    .map { character -> if (character.code < 0x20) ' ' else character }
                    .joinToString("")

                append(" · payload: ").append(preview)

                if (json.length > MAX_JWT_PAYLOAD_PREVIEW_CHARS) append("…")
            }
        }
    }

    private fun jsonStringField(json: String, name: String): String? {
        // Built by concatenation: a raw string ending in a quote would be ambiguous to lex
        val pattern = "\"" + Regex.escape(name) + "\"\\s*:\\s*\"([^\"]*)\""

        return Regex(pattern).find(json)?.groupValues?.get(1)?.takeIf { it.isNotEmpty() }
    }

    /**
     * Decodes base64 (url-safe or standard) into UTF-8 text.
     *
     * Hand-written on purpose: `java.util.Base64` needs API 26 and minSdk here is 24, and
     * `android.util.Base64` would make this object untestable on the JVM. Malformed input
     * returns null instead of throwing.
     */
    private fun decodeBase64(input: String, urlSafe: Boolean): String? {
        if (input.isEmpty()) return null

        val output = ByteArrayOutputStream(input.length / 4 * 3 + 3)
        var buffer = 0
        var bits = 0

        for (char in input) {
            val value = when (char) {
                '=' -> continue
                '-' -> if (urlSafe) 62 else return null
                '_' -> if (urlSafe) 63 else return null
                '+' -> if (urlSafe) return null else 62
                '/' -> if (urlSafe) return null else 63
                else -> BASE64_ALPHABET.indexOf(char)
            }

            if (value < 0) return null

            buffer = (buffer shl 6) or value
            bits += 6

            if (bits >= 8) {
                bits -= 8
                output.write((buffer shr bits) and 0xFF)
            }
        }

        return runCatching { String(output.toByteArray(), Charsets.UTF_8) }.getOrNull()
    }
}
