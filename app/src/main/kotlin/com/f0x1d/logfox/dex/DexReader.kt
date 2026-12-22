package com.f0x1d.logfox.dex

/**
 * Thrown when the bytes of a dex file do not honour the format.
 *
 * The parser catches it per dex entry (and per class inside a dex), so one broken file never
 * takes a whole scan down - the message ends up in the `notes` of the result instead.
 */
internal class DexFormatException(message: String) : Exception(message)

/**
 * Little-endian cursor over the bytes of one dex file.
 *
 * Every read checks the bounds before touching the array: a dex is untrusted input, and
 * `ArrayIndexOutOfBoundsException` from an offset read out of a header is exactly the crash this
 * class exists to prevent. Offsets are `Int` because a dex entry is capped at 16 MB by
 * [DexLimits], well under the 2 GB an `Int` can address.
 */
internal class DexReader(private val bytes: ByteArray, start: Int = 0) {

    var pos: Int = start
        private set

    fun seek(offset: Int) {
        pos = offset
    }

    fun has(count: Int): Boolean = count >= 0 && pos >= 0 && pos <= bytes.size - count

    fun u1(): Int {
        if (pos < 0 || pos >= bytes.size) throw DexFormatException("read past end of buffer at $pos")

        val value = bytes[pos].toInt() and 0xFF

        pos += 1

        return value
    }

    fun u2(): Int {
        if (!has(2)) throw DexFormatException("read past end of buffer at $pos")

        val value = (bytes[pos].toInt() and 0xFF) or
            ((bytes[pos + 1].toInt() and 0xFF) shl 8)

        pos += 2

        return value
    }

    fun u4(): Int {
        if (!has(4)) throw DexFormatException("read past end of buffer at $pos")

        val value = (bytes[pos].toInt() and 0xFF) or
            ((bytes[pos + 1].toInt() and 0xFF) shl 8) or
            ((bytes[pos + 2].toInt() and 0xFF) shl 16) or
            ((bytes[pos + 3].toInt() and 0xFF) shl 24)

        pos += 4

        return value
    }

    /**
     * Unsigned LEB128 of at most five bytes.
     *
     * A compliant dex encodes 32 bits in five bytes; a longer run means the data is not a dex
     * (or is corrupted), and continuing would loop until the buffer ran out.
     */
    fun uleb128(): Int {
        var result = 0
        var shift = 0
        var read = 0

        while (read < 5) {
            val value = u1()

            result = result or ((value and 0x7F) shl shift)

            if ((value and 0x80) == 0) return result

            shift += 7
            read += 1
        }

        throw DexFormatException("leb128 longer than five bytes at $pos")
    }

    /** Signed LEB128 (switch payload keys, debug info), at most five bytes. */
    fun sleb128(): Int {
        var result = 0
        var shift = 0
        var read = 0
        var value = 0

        while (read < 5) {
            value = u1()

            result = result or ((value and 0x7F) shl shift)

            shift += 7
            read += 1

            if ((value and 0x80) == 0) break
        }

        if (shift < 32 && (value and 0x40) != 0) result = result or (-1 shl shift)

        return result
    }

    /**
     * Reads one MUTF-8 string (the payload of a `string_data_item`) at the current position.
     *
     * MUTF-8 is not UTF-8 and that difference is the whole reason this class decodes strings
     * itself instead of calling `String(bytes, charset)`:
     *
     *  - a NUL character is encoded as `C0 80`, so that a lone `00` byte can end the string;
     *  - a character outside the BMP (an emoji) is stored as its two UTF-16 surrogates, three
     *    bytes each, so the two `Char`s have to be appended as they come to form the pair again.
     *
     * Reading the buffer as ISO-8859-1 (one byte = one char, `String(bytes, ISO_8859_1)`) - what
     * the old scanner did - turns every Chinese or emoji string into mojibake that can never
     * match a keyword, which is why Chinese apps looked like they had no strings at all.
     *
     * The string stops at the NUL terminator or after [maxChars] characters, whichever comes
     * first: a single dex string may legally be megabytes long.
     */
    fun mutf8String(maxChars: Int): String {
        val builder = StringBuilder(32)

        while (true) {
            if (pos >= bytes.size) throw DexFormatException("unterminated string at $pos")

            val first = bytes[pos].toInt() and 0xFF

            pos += 1

            if (first == 0) break

            when {
                (first and 0x80) == 0 -> builder.append(first.toChar())
                (first and 0xE0) == 0xC0 -> {
                    if (pos >= bytes.size) throw DexFormatException("truncated 2 byte sequence at $pos")

                    val second = bytes[pos].toInt() and 0xFF

                    pos += 1

                    builder.append((((first and 0x1F) shl 6) or (second and 0x3F)).toChar())
                }
                (first and 0xF0) == 0xE0 -> {
                    if (pos + 1 >= bytes.size) throw DexFormatException("truncated 3 byte sequence at $pos")

                    val second = bytes[pos].toInt() and 0xFF
                    val third = bytes[pos + 1].toInt() and 0xFF

                    pos += 2

                    builder.append(
                        (((first and 0x0F) shl 12) or ((second and 0x3F) shl 6) or (third and 0x3F)).toChar(),
                    )
                }
                // Not a valid lead byte: keep a replacement character and carry on, so one bad
                // byte costs one glyph instead of the rest of the string table
                else -> builder.append('\uFFFD')
            }

            if (builder.length >= maxChars) break
        }

        return builder.toString()
    }
}
