package com.f0x1d.logfox.sensitive

import java.io.ByteArrayOutputStream
import java.util.Locale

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

    /**
     * How much of a JWT segment is decoded to read its header and preview its claims.
     *
     * A claims set is shown as [MAX_JWT_PAYLOAD_PREVIEW_CHARS] characters, so decoding more of the
     * token than that is decoding bytes nobody looks at - and a megabyte-long token used to be
     * decoded in full, twice.
     */
    private const val MAX_JWT_DECODE_CHARS = 1024

    /** Shortest run of hex digits the digest pass can match, and of base64 characters the blob pass. */
    private const val HEX_MIN_RUN = 32
    private const val BASE64_MIN_RUN = 40

    /** Shapes a line can carry, as found by the single pass in [shapesOf]. */
    private const val SHAPE_SEPARATOR = 1

    private const val SHAPE_DASH = 2
    private const val SHAPE_HEX_RUN = 4
    private const val SHAPE_BASE64_RUN = 8

    /** Every shape bit: the pass can stop once all of them are set. */
    private const val SHAPE_ALL = SHAPE_SEPARATOR or SHAPE_DASH or SHAPE_HEX_RUN or SHAPE_BASE64_RUN

    /**
     * Same pattern as the «only credentials» filter: a JWT always starts with a `{` header.
     *
     * Possessive quantifiers: the `.` separator is not in `[A-Za-z0-9_-]`, so a greedy segment
     * can never give a character back to make the next `\.` match - the possessive form matches
     * exactly the same tokens while refusing O(N^2) backtracking on long `eyJ...` lines with no
     * dots (which used to freeze the Default dispatcher).
     */
    private val jwtRegex = Regex("""eyJ[A-Za-z0-9_-]{6,}+\.[A-Za-z0-9_-]{6,}+\.[A-Za-z0-9_-]{6,}+""")

    private val labeledSecretRegex = Regex(
        """(?i)(?:password|passwd|pwd|secret|token|apikey|api_key|authorization|private_?key|access_?key)\s*[=:]\s*(\S{4,})""",
    )

    private val hexDigestRegex = Regex("""(?<![0-9a-fA-F])[0-9a-fA-F]{32,128}(?![0-9a-fA-F])""")

    private val base64Regex = Regex("""(?<![A-Za-z0-9+/])[A-Za-z0-9+/]{40,}={0,2}(?![A-Za-z0-9+/=])""")

    private val uuidRegex = Regex(
        """(?<![0-9a-fA-F])[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}(?![0-9a-fA-F])""",
    )

    /**
     * Cipher / digest names mentioned as whole words.
     *
     * Matched by a hand-written scanner instead of a regex: this pass ran on every log line of
     * the process (the store is always collecting) and a regex `findAll` over ordinary prose
     * was the fixed cost of the detector. The patterns are plain ASCII words with an alnum
     * look-around, so the scan is a few character comparisons and allocates nothing on a miss.
     */
    private val ALGORITHM_WORDS: Array<String> = arrayOf(
        "AES", "DES", "3DES", "RSA", "RC4", "ChaCha20", "Blowfish", "SM3", "SM4",
        "GCM", "CBC", "ECB", "CTR", "CFB", "OFB",
        "MD5", "HMAC", "PBKDF2", "OAEP", "PKCS5Padding", "ECDSA", "ECDH", "X25519", "RIPEMD",
    )

    /** `SHA-?1|SHA-?224|SHA-?256|SHA-?384|SHA-?512`, tried in this order like the regex did. */
    private val ALGORITHM_SHA_SUFFIXES: Array<String> = arrayOf("1", "224", "256", "384", "512")

    private const val BASE64_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

    /** `Authorization: Bearer x` - the word in front of the credential is not the credential. */
    private val HTTP_AUTH_SCHEMES = setOf("bearer", "basic", "digest", "negotiate")

    /** Never throws: a malformed line simply yields fewer hits. */
    fun detect(content: String): List<SensitiveMatch> {
        if (content.length < MIN_LINE_LENGTH) return emptyList()

        // One pass over the characters says which of the regex passes below can match at all.
        // The detector sees every line of the live log (the «credentials and algorithms» panel is
        // fed from the same buffer the log screen renders), and running five regexes over every
        // line was the fixed cost of that panel being open, for lines that hold nothing.
        val shapes = shapesOf(content)

        val matches = ArrayList<SensitiveMatch>(4)
        val occupied = ArrayList<IntRange>(4)

        fun add(
            kind: SensitiveKind,
            value: String,
            description: String,
            range: IntRange,
            truncated: Boolean = value.length > MAX_VALUE_CHARS,
        ) {
            if (matches.size >= MAX_MATCHES_PER_LINE || value.isEmpty()) return

            // The most specific kind wins the characters it covers
            if (occupied.any { taken -> taken.first <= range.last && range.first <= taken.last }) return

            occupied.add(range)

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

                // The value is cut *before* it is decoded and described: describing the whole
                // token first meant a 300 KB token allocated its decoded header and payload (and
                // a description string) that were then thrown away by the cut in `add`
                val token = match.value
                val cut = token.length > MAX_VALUE_CHARS
                val value = if (cut) token.take(MAX_VALUE_CHARS) else token

                add(SensitiveKind.JWT, value, describeJwt(value), match.range, truncated = cut)
            }
        }

        // 2. A labelled credential ("token=...", "password: ...")
        if ((shapes and SHAPE_SEPARATOR) != 0) {
            for (match in labeledSecretRegex.findAll(content)) {
                if (matches.size >= MAX_MATCHES_PER_LINE) break

                val value = match.groups[1] ?: continue

                // `Authorization: Bearer <token>`: "Bearer" is the scheme, not the credential.
                // The token behind it is picked up by the JWT or base64 pass, and reporting the
                // scheme word would only add a row that tells nobody anything
                if (value.value.lowercase(Locale.ROOT) in HTTP_AUTH_SCHEMES) continue

                add(
                    kind = SensitiveKind.LABELED_SECRET,
                    value = value.value,
                    description = "labelled credential (${match.value.takeWhile { it != '=' && it != ':' }.trim()})",
                    range = value.range,
                )
            }
        }

        // 3. Hex digests, classified by length
        if ((shapes and SHAPE_HEX_RUN) != 0) {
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
        if ((shapes and SHAPE_BASE64_RUN) != 0) {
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
        if ((shapes and SHAPE_DASH) != 0 && content.length >= 36) {
            for (match in uuidRegex.findAll(content)) {
                if (matches.size >= MAX_MATCHES_PER_LINE) break

                add(SensitiveKind.UUID, match.value, "UUID", match.range)
            }
        }

        // 6. Cipher / digest names mentioned as a word
        var algorithmMentions = 0
        val seenAlgorithms = HashSet<String>(4)

        for (range in findAlgorithmMentions(content)) {
            if (matches.size >= MAX_MATCHES_PER_LINE || algorithmMentions >= MAX_ALGORITHM_MENTIONS) break

            val token = content.substring(range.first, range.last + 1)

            // Locale.ROOT: under a Turkish locale "ripemd".uppercase() is "RİPEMD" and the
            // same word written in two cases was counted as two different algorithms
            if (!seenAlgorithms.add(token.uppercase(Locale.ROOT))) continue

            algorithmMentions++

            add(
                kind = SensitiveKind.ALGORITHM_MENTION,
                value = token,
                description = "algorithm name",
                range = range,
            )
        }

        return matches
    }

    /**
     * Ranges of the cipher / digest words of [content], left to right, without overlaps.
     *
     * Exact same matches as the regex
     * `(?i)(?<![A-Za-z0-9])(?:AES|DES|3DES|...|RIPEMD)(?![A-Za-z0-9])`:
     * a word must not touch another ASCII letter/digit on either side, alternatives are tried in
     * the same order (so `3DES` wins over `DES` at the same start, `SHA-256` over `SHA` prefixes)
     * and a rejected alternative falls through to the next one at the same position.
     */
    private fun findAlgorithmMentions(content: String): List<IntRange> {
        val length = content.length
        var result: ArrayList<IntRange>? = null
        var index = 0

        while (index < length) {
            if (index > 0 && isAsciiAlphanumeric(content[index - 1])) {
                index++
                continue
            }

            val end = matchAlgorithmAt(content, index)

            if (end > index) {
                (result ?: ArrayList<IntRange>(4).also { result = it }).add(index until end)
                index = end
            } else {
                index++
            }
        }

        return result ?: emptyList()
    }

    private fun matchAlgorithmAt(content: String, start: Int): Int {
        for (word in ALGORITHM_WORDS) {
            val end = matchAsciiIgnoreCase(content, start, word)

            if (end >= 0 && isWordBoundary(content, end)) return end
        }

        // SHA family: "SHA-1" and "SHA1" both match; the longest specific spelling that ends on
        // a word boundary wins in the regex order (1, 224, 256, 384, 512)
        val sha = matchAsciiIgnoreCase(content, start, "SHA")

        if (sha >= 0) {
            val digitsStart = if (sha < content.length && content[sha] == '-') sha + 1 else sha

            for (suffix in ALGORITHM_SHA_SUFFIXES) {
                val end = matchAsciiIgnoreCase(content, digitsStart, suffix)

                if (end >= 0 && isWordBoundary(content, end)) return end
            }
        }

        return -1
    }

    private fun matchAsciiIgnoreCase(content: String, start: Int, word: String): Int {
        val end = start + word.length

        if (end > content.length) return -1

        for (offset in word.indices) {
            if (asciiLower(content[start + offset]) != asciiLower(word[offset])) return -1
        }

        return end
    }

    private fun isWordBoundary(content: String, index: Int): Boolean =
        index >= content.length || !isAsciiAlphanumeric(content[index])

    private fun isAsciiAlphanumeric(char: Char): Boolean =
        char in 'A'..'Z' || char in 'a'..'z' || char in '0'..'9'

    private fun asciiLower(char: Char): Char =
        if (char in 'A'..'Z') char + ('a' - 'A') else char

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
     * The shapes of a line, as a mask, in one pass over its characters.
     *
     * Every bit is a *necessary* condition of one of the regex passes - the runs are counted the
     * same way the patterns describe them, and only the digit run the pass needs is flagged, so a
     * set bit never means "no hit" (it may mean "scan and find nothing", which is the case that
     * matters to keep the check cheap). A line of plain text therefore runs one `indexOf` on top
     * of the algorithm pass instead of five regexes.
     */
    private fun shapesOf(content: String): Int {
        var shapes = 0
        var hexRun = 0
        var base64Run = 0

        for (index in content.indices) {
            val char = content[index]

            if (char == '=' || char == ':') shapes = shapes or SHAPE_SEPARATOR
            if (char == '-') shapes = shapes or SHAPE_DASH

            val isHex = char in '0'..'9' || char in 'a'..'f' || char in 'A'..'F'
            val isBase64 = isHex ||
                char in 'g'..'z' ||
                char in 'G'..'Z' ||
                char == '+' ||
                char == '/'

            hexRun = if (isHex) hexRun + 1 else 0
            base64Run = if (isBase64) base64Run + 1 else 0

            if (hexRun == HEX_MIN_RUN) shapes = shapes or SHAPE_HEX_RUN
            if (base64Run == BASE64_MIN_RUN) shapes = shapes or SHAPE_BASE64_RUN

            // Every shape the passes need is already present: the rest of the line cannot change
            // the answer (a long base64 blob used to be walked to its last character for nothing)
            if (shapes == SHAPE_ALL) break
        }

        return shapes
    }

    /**
     * `JWT alg=HS256 typ=JWT · payload: {"sub":"42",...}` - decoded, never verified: the panel
     * shows what a token claims, not that the claim is true.
     */
    private fun describeJwt(token: String): String {
        val parts = token.split('.')
        if (parts.size < 2) return "JWT"

        // Bounded: the preview below shows [MAX_JWT_PAYLOAD_PREVIEW_CHARS] characters, so decoding
        // more of a (possibly truncated) token than that only burns memory
        val header = decodeBase64(parts[0].take(MAX_JWT_DECODE_CHARS), urlSafe = true)
        val payload = decodeBase64(parts[1].take(MAX_JWT_DECODE_CHARS), urlSafe = true)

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

    /**
     * The regexes of the two header fields a JWT preview shows, built once.
     *
     * This runs for every token of every line, and compiling the pattern per call was the most
     * expensive thing the detector did (a `Regex` is a parsed pattern tree, not a string compare).
     */
    private val jsonFieldRegexes = mapOf(
        "alg" to Regex("\"alg\"\\s*:\\s*\"([^\"]*)\""),
        "typ" to Regex("\"typ\"\\s*:\\s*\"([^\"]*)\""),
    )

    private fun jsonStringField(json: String, name: String): String? {
        // Built by concatenation for a field that is not one of the two known ones: a raw string
        // ending in a quote would be ambiguous to lex
        val regex = jsonFieldRegexes[name]
            ?: Regex("\"" + Regex.escape(name) + "\"\\s*:\\s*\"([^\"]*)\"")

        return regex.find(json)?.groupValues?.get(1)?.takeIf { it.isNotEmpty() }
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
