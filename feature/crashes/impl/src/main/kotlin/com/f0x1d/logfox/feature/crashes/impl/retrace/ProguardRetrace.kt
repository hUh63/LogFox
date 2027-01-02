package com.f0x1d.logfox.feature.crashes.impl.retrace

import com.f0x1d.logfox.nativebridge.LogFoxNative
import java.io.BufferedReader
import java.io.Closeable
import java.io.File

/**
 * A minimal but faithful implementation of ProGuard/R8 stack trace retracing.
 *
 * Supported mapping format (both old ProGuard and R8 produce it):
 *
 * ```
 * com.example.Foo -> a.b.c:
 *     java.lang.String name -> a
 *     12:34:void doWork(int) -> b
 *     35:35:void doWork(int) -> b
 * ```
 *
 * R8 may additionally emit the obfuscated line range for inlined frames:
 *
 * ```
 *     12:34:void doWork(int):56:58 -> b
 * ```
 *
 * Pure Kotlin on purpose: no Android dependencies, so it can be unit tested on the JVM.
 *
 * **Storage layout**
 *
 * A large app map has millions of methods, so the index is built to be small and
 * cache-friendly rather than pretty:
 *
 * - every method is four ints (`sourceStart`, `sourceEnd`, `obfuscatedStart`,
 *   `obfuscatedEnd`) packed in one `IntArray` per method group, instead of four separate
 *   arrays or three objects per method;
 * - obfuscated class/method names repeat heavily (`a`, `b`, `a0`…), so they are interned
 *   through a per-parse [StringPool]: a million methods with ten thousand distinct names
 *   share those ten thousand strings instead of allocating a million copies;
 * - parsing is a single hand-written scan (no regular expressions) and does not copy or
 *   `trimEnd()` the whole line;
 * - the source is consumed line by line from a [BufferedReader], never as one String.
 */
/** Thrown when the file contains more methods than [ProguardRetrace.MAX_METHODS]. */
class TooManyMethodsException(val limit: Int) :
    IllegalStateException("Mapping file exceeds $limit methods")

/** Thrown when nothing in the file looks like a mapping (no `original -> obf:` line). */
class NotAMappingException : IllegalArgumentException("File is not a ProGuard/R8 mapping")

class ProguardRetrace private constructor(
    private val classes: HashMap<String, ClassInfo>,
    private val nativeHandle: Long = 0L,
) : Closeable {

    @Volatile
    private var closed = false

    /** True when the Rust index backs this instance (used by parity tests). */
    internal val isNative: Boolean get() = nativeHandle != 0L

    private fun nativeRetrace(text: String): String? =
        if (!closed && nativeHandle != 0L) LogFoxNative.retraceProguard(nativeHandle, text) else null

    override fun close() {
        if (closed) return
        closed = true
        if (nativeHandle != 0L) LogFoxNative.closeProguardMapping(nativeHandle)
    }

    fun retrace(text: String): String {
        nativeRetrace(text)?.let { return it }

        val out = StringBuilder(text.length + 256)
        var start = 0

        while (start <= text.length) {
            val newline = text.indexOf('\n', start)

            if (newline < 0) {
                out.append(retraceLine(text.substring(start)))
                break
            }

            out.append(retraceLine(text.substring(start, newline)))
            out.append('\n')
            start = newline + 1
        }

        return out.toString()
    }

    fun retraceLine(line: String): String {
        nativeRetrace(line)?.let { return it }

        retraceFrame(line)?.let { return it }

        return retraceHeader(line)
    }

    private fun retraceFrame(line: String): String? {
        val match = FRAME_REGEX.matchEntire(line) ?: return null

        val indent = match.groupValues[1]
        val qualified = match.groupValues[2]
        val location = match.groupValues[3]

        val lastDot = qualified.lastIndexOf('.')
        if (lastDot < 0) return null

        val obfuscatedClass = qualified.substring(0, lastDot)
        val obfuscatedMethod = qualified.substring(lastDot + 1)

        val classMapping = classes[obfuscatedClass] ?: return null

        val lineNumber = LINE_NUMBER_REGEX.find(location)?.groupValues?.get(1)?.toIntOrNull()

        val index = classMapping.pickIndex(obfuscatedMethod, lineNumber)
        if (index < 0) return null

        val originalLine = classMapping.originalLineNumber(index, lineNumber)
        val source = buildSource(classMapping, location, originalLine)

        return "${indent}at ${classMapping.originalName}.${classMapping.methodName(index)}($source)"
    }

    private fun buildSource(
        classMapping: ClassInfo,
        location: String,
        originalLine: Int?,
    ): String {
        if (originalLine == null) return location

        val simpleName = classMapping.originalName
            .substringAfterLast('.')
            .substringBefore('$')

        return "$simpleName.java:$originalLine"
    }

    private fun retraceHeader(line: String): String {
        val match = HEADER_REGEX.matchEntire(line) ?: return line

        val prefix = match.groupValues[1]
        val obfuscatedClass = match.groupValues[2]
        val suffix = match.groupValues[3]

        val classMapping = classes[obfuscatedClass] ?: return line

        return "$prefix${classMapping.originalName}$suffix"
    }

    /**
     * One flat, growable table per class instead of a `HashMap<String, MethodGroup>` plus a
     * group object and two arrays per obfuscated name. Most obfuscated names map to exactly
     * one method, so the per-group objects dominated the heap once a class had many of them.
     *
     * Four ints per method: sourceStart, sourceEnd, obfuscatedStart, obfuscatedEnd. Lookups
     * scan the entries linearly - a class has tens of methods, and a stack trace has tens of
     * frames, so this is far cheaper than the objects it replaces.
     */
    private class ClassInfo(val originalName: String) {
        private var size = 0
        private var capacity = INITIAL_CAPACITY

        /** Two strings per method: obfuscated name, then original name. */
        private var names: Array<String?> = arrayOfNulls(capacity * STRINGS_PER_METHOD)

        private var data = IntArray(capacity * INTS_PER_METHOD)

        fun add(method: ParsedMethod) {
            if (size == capacity) grow()

            val nameOffset = size * STRINGS_PER_METHOD
            names[nameOffset] = method.name
            names[nameOffset + 1] = method.originalName

            val offset = size * INTS_PER_METHOD
            data[offset] = method.sourceStart
            data[offset + 1] = method.sourceEnd
            data[offset + 2] = method.obfuscatedStart
            data[offset + 3] = method.obfuscatedEnd

            size++
        }

        private fun grow() {
            capacity *= 2

            names = names.copyOf(capacity * STRINGS_PER_METHOD)
            data = data.copyOf(capacity * INTS_PER_METHOD)
        }

        fun methodName(index: Int): String = names[index * STRINGS_PER_METHOD + 1].orEmpty()

        /**
         * @return the index of the entry to use, or -1 when nothing matches
         */
        fun pickIndex(obfuscatedName: String, lineNumber: Int?): Int {
            if (size == 0) return -1

            if (lineNumber == null) {
                var fallback = -1

                for (index in 0 until size) {
                    if (names[index * STRINGS_PER_METHOD] != obfuscatedName) continue

                    if (data[index * INTS_PER_METHOD + 2] < 0) return index
                    if (fallback < 0) fallback = index
                }

                return fallback
            }

            // Inlined frames carry the obfuscated range, so match that one first.
            for (index in 0 until size) {
                if (names[index * STRINGS_PER_METHOD] != obfuscatedName) continue

                val offset = index * INTS_PER_METHOD
                val start = data[offset + 2]

                if (start >= 0 && lineNumber in start..data[offset + 3]) return index
            }

            // ProGuard does not renumber lines, so the obfuscated line is also a source line.
            for (index in 0 until size) {
                if (names[index * STRINGS_PER_METHOD] != obfuscatedName) continue

                val offset = index * INTS_PER_METHOD

                if (lineNumber in data[offset]..data[offset + 1]) return index
            }

            // Nothing matched: keep the frame untouched instead of guessing an overload.
            return -1
        }

        fun originalLineNumber(index: Int, lineNumber: Int?): Int? {
            if (lineNumber == null) return null

            val offset = index * INTS_PER_METHOD
            val obfuscatedStart = data[offset + 2]
            val obfuscatedEnd = data[offset + 3]

            return if (obfuscatedStart >= 0 && lineNumber in obfuscatedStart..obfuscatedEnd) {
                data[offset] + (lineNumber - obfuscatedStart)
            } else {
                lineNumber
            }
        }

        private companion object {
            const val INITIAL_CAPACITY = 4
            const val INTS_PER_METHOD = 4
            const val STRINGS_PER_METHOD = 2
        }
    }

    private class ParsedMethod(
        /** Obfuscated name, the lookup key inside the class. */
        val name: String,
        /** Original method name shown to the user. */
        val originalName: String,
        val sourceStart: Int,
        val sourceEnd: Int,
        /** -1 when the mapping has no inline range for this entry. */
        val obfuscatedStart: Int,
        val obfuscatedEnd: Int,
    )

    /**
     * Shares one instance of every distinct obfuscated name. Without it every method line
     * allocated its own copy of `a`, `b`, `c`…, which dominates the heap for large maps.
     */
    private class StringPool(initialCapacity: Int = 4096) {
        private val pool = HashMap<String, String>(initialCapacity)

        fun intern(value: String): String {
            val existing = pool[value]
            if (existing != null) return existing

            pool[value] = value
            return value
        }
    }

    companion object {
        val EMPTY = ProguardRetrace(HashMap())

        /**
         * Hard ceiling on the method count, independent of the heap. The effective limit used
         * by [parse] is [adaptiveMaxMethods], which never exceeds this value.
         */
        const val MAX_METHODS = 6_000_000

        /**
         * The index costs roughly 52 bytes per method (four ints, two string references and
         * the per-class table). Keeping it under a third of the available heap avoids an
         * OutOfMemoryError on devices with a small heap while allowing far more methods on
         * large ones. Real maps - even for the biggest apps - are around a million methods.
         */
        fun adaptiveMaxMethods(): Int {
            val heapBytes = Runtime.getRuntime().maxMemory()

            return (heapBytes / 3 / BYTES_PER_METHOD)
                .coerceIn(MIN_METHODS, MAX_METHODS.toLong())
                .toInt()
        }

        private const val BYTES_PER_METHOD = 52L
        private const val MIN_METHODS = 200_000L

        private val FRAME_REGEX = Regex("""^(\s*)at\s+([^\s(]+)\((.*)\)\s*$""")
        private val LINE_NUMBER_REGEX = Regex(""":(\d+)\)?\s*$""")
        private val HEADER_REGEX =
            Regex("""^(\s*(?:Caused by:\s*|Suppressed:\s*)?)([A-Za-z_$][\w$.]*)(:.*)?$""")

        /** Convenience overload for tests and in-memory callers. */
        fun parse(mapping: String): ProguardRetrace = parse(mapping.reader().buffered())

        /**
         * Parses a mapping file line by line without ever holding the whole text in memory.
         *
         * @throws TooManyMethodsException when the file exceeds [MAX_METHODS]
         * @throws NotAMappingException when no class mapping line was found at all
         */
        fun parse(reader: BufferedReader): ProguardRetrace {
            val classes = HashMap<String, ClassInfo>(8192)
            val names = StringPool()

            val maxMethods = adaptiveMaxMethods()

            var current: ClassInfo? = null
            var methods = 0

            reader.forEachLine { raw ->
                // isBlank, not isEmpty: a bare carriage return left by a CRLF file is a
                // blank line, and treating it as a class header would reset the current class
                // and drop every method of the class above it
                if (raw.isBlank()) return@forEachLine

                val first = raw[0]

                // A class header has no indentation
                if (first != ' ' && first != '\t') {
                    current = parseClassHeader(raw, classes, names)
                    return@forEachLine
                }

                val builder = current ?: return@forEachLine
                val method = parseMethod(raw, names) ?: return@forEachLine

                builder.add(method)
                methods++

                if (methods > maxMethods) throw TooManyMethodsException(maxMethods)
            }

            if (classes.isEmpty()) throw NotAMappingException()

            return ProguardRetrace(classes)
        }

        /**
         * Streams [file] straight into the Rust index when the native library is available,
         * keeping the million-method table off the JVM heap. Unsupported content (non-ASCII
         * mappings, bare CR line endings) or an unreadable file falls back to [parse].
         */
        fun parseFile(file: File, maxMethods: Int = adaptiveMaxMethods()): ProguardRetrace {
            if (LogFoxNative.available) {
                when (val handle = LogFoxNative.openProguardMapping(file.absolutePath, maxMethods)) {
                    -1L -> throw NotAMappingException()
                    -2L -> throw TooManyMethodsException(maxMethods)
                    else -> if (handle > 0L) return ProguardRetrace(HashMap(), nativeHandle = handle)
                }
            }

            return file.bufferedReader().use { reader -> parse(reader) }
        }

        /** `com.example.Foo -> a.b.c:` */
        private fun parseClassHeader(
            line: String,
            classes: HashMap<String, ClassInfo>,
            names: StringPool,
        ): ClassInfo? {
            // The line may end with '\r' when the mapping was produced on Windows; trimming
            // the whole line would allocate a copy for every line of the file
            val end = if (line.endsWith('\r')) line.length - 1 else line.length

            if (end == 0 || line[end - 1] != ':') return null

            val arrow = line.lastIndexOf(" -> ", end - 1)
            if (arrow <= 0) return null

            val originalName = line.substring(0, arrow).trim()
            val obfuscatedName = line.substring(arrow + 4, end - 1).trim()

            if (originalName.isEmpty() || obfuscatedName.isEmpty()) return null

            // Original class names are unique in a mapping, so interning them would only
            // add one more hash-map entry per class without sharing anything
            val info = ClassInfo(originalName)
            classes[names.intern(obfuscatedName)] = info

            return info
        }

        /**
         * `    12:34:sig -> b` and `    12:34:sig:56:58 -> b` (inline frame).
         *
         * Field lines (`    java.lang.String name -> a`) have no `NN:NN:` prefix and are
         * skipped by the first numeric check.
         */
        private fun parseMethod(line: String, names: StringPool): ParsedMethod? {
            var index = 0

            while (index < line.length && (line[index] == ' ' || line[index] == '\t')) index++
            if (index >= line.length) return null

            val sourceStart = readInt(line, index) ?: return null
            index = sourceStart.end

            if (index >= line.length || line[index] != ':') return null
            index++

            val sourceEnd = readInt(line, index) ?: return null
            index = sourceEnd.end

            if (index >= line.length || line[index] != ':') return null
            index++

            val signatureStart = index

            val arrow = line.lastIndexOf(" -> ")
            if (arrow < signatureStart) return null

            val obfuscatedName = line.substring(arrow + 4).trim()
            if (obfuscatedName.isEmpty()) return null

            var signatureEnd = arrow
            var obfuscatedLinesStart = -1
            var obfuscatedLinesEnd = -1

            // The optional inline range is the last two colon-separated numbers of the
            // signature. Searching from the end avoids splitting type names that contain ':'.
            val lastColon = line.lastIndexOf(':', arrow - 1)

            if (lastColon > signatureStart) {
                val secondLastColon = line.lastIndexOf(':', lastColon - 1)

                if (secondLastColon > signatureStart) {
                    val start = line.substring(secondLastColon + 1, lastColon).toIntOrNull()
                    val end = line.substring(lastColon + 1, arrow).toIntOrNull()

                    if (start != null && end != null) {
                        obfuscatedLinesStart = minOf(start, end)
                        obfuscatedLinesEnd = maxOf(start, end)
                        signatureEnd = secondLastColon
                    }
                }
            }

            if (signatureEnd <= signatureStart) return null

            // signature looks like `void doWork(int)`: the original name is the last token
            // before the argument list
            val signature = line.substring(signatureStart, signatureEnd).trim()
            val paren = signature.lastIndexOf('(')
            if (paren <= 0) return null

            val beforeParen = signature.substring(0, paren).trim()
            val originalName = beforeParen.substringAfterLast(' ')
            if (originalName.isEmpty()) return null

            return ParsedMethod(
                name = names.intern(obfuscatedName),
                originalName = names.intern(originalName),
                sourceStart = minOf(sourceStart.value, sourceEnd.value),
                sourceEnd = maxOf(sourceStart.value, sourceEnd.value),
                obfuscatedStart = obfuscatedLinesStart,
                obfuscatedEnd = obfuscatedLinesEnd,
            )
        }

        private class IntValue(val value: Int, val end: Int)

        private fun readInt(text: String, from: Int): IntValue? {
            var index = from
            var value = 0

            while (index < text.length && text[index].isDigit()) {
                value = value * 10 + (text[index] - '0')
                index++

                // 10 digits already exceeds any line number a mapping can contain
                if (index - from > 9) return null
            }

            if (index == from) return null

            return IntValue(value, index)
        }
    }
}
