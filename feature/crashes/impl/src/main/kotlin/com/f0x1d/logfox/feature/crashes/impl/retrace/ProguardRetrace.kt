package com.f0x1d.logfox.feature.crashes.impl.retrace

import java.io.BufferedReader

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
 * Pure Kotlin on purpose: no Android dependencies, so it can be unit tested.
 *
 * **Memory / speed notes**
 *
 * A real mapping for a large app can contain millions of methods. The previous version built
 * one `MethodMapping` object plus two `IntRange` objects per line, and matched four regular
 * expressions per line while parsing. Both are gone:
 *
 * - parsing is a single hand-written scan over each line (no regex),
 * - every method is stored as two int pairs in parallel `IntArray`s, so a method costs
 *   ~4 ints + one string reference instead of three objects,
 * - [parse] consumes a [BufferedReader], so the file never has to be loaded as one String.
 */
class ProguardRetrace private constructor(
    private val classes: HashMap<String, ClassInfo>,
) {

    fun retrace(text: String): String {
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

        val group = classMapping.groups[obfuscatedMethod] ?: return null
        val index = group.pickIndex(lineNumber)
        if (index < 0) return null

        val originalLine = group.originalLineNumber(index, lineNumber)
        val source = buildSource(classMapping, location, originalLine)

        return "${indent}at ${classMapping.originalName}.${group.originalName(index)}($source)"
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

    /** All overloads/inline frames that share one obfuscated method name. */
    private class MethodGroup {
        private var size = 0

        private var originalNames: Array<String?> = arrayOfNulls(2)
        private var sourceStart = IntArray(2)
        private var sourceEnd = IntArray(2)
        private var obfuscatedStart = IntArray(2)
        private var obfuscatedEnd = IntArray(2)

        fun add(name: String, sourceStart: Int, sourceEnd: Int, obfuscatedStart: Int, obfuscatedEnd: Int) {
            if (size == originalNames.size) grow()

            originalNames[size] = name
            this.sourceStart[size] = sourceStart
            this.sourceEnd[size] = sourceEnd
            this.obfuscatedStart[size] = obfuscatedStart
            this.obfuscatedEnd[size] = obfuscatedEnd
            size++
        }

        private fun grow() {
            val newSize = size * 2

            originalNames = originalNames.copyOf(newSize)
            sourceStart = sourceStart.copyOf(newSize)
            sourceEnd = sourceEnd.copyOf(newSize)
            obfuscatedStart = obfuscatedStart.copyOf(newSize)
            obfuscatedEnd = obfuscatedEnd.copyOf(newSize)
        }

        fun originalName(index: Int): String = originalNames[index].orEmpty()

        fun pickIndex(lineNumber: Int?): Int {
            if (size == 0) return -1

            if (lineNumber == null) {
                for (index in 0 until size) {
                    if (obfuscatedStart[index] < 0) return index
                }

                return 0
            }

            // Inlined frames carry the obfuscated range, so match that one first.
            for (index in 0 until size) {
                val start = obfuscatedStart[index]

                if (start >= 0 && lineNumber in start..obfuscatedEnd[index]) return index
            }

            // ProGuard does not renumber lines, so the obfuscated line is also a source line.
            for (index in 0 until size) {
                if (lineNumber in sourceStart[index]..sourceEnd[index]) return index
            }

            // Nothing matched: keep the frame untouched instead of guessing an overload.
            return -1
        }

        fun originalLineNumber(index: Int, lineNumber: Int?): Int? {
            if (lineNumber == null) return null

            val obfuscated = obfuscatedStart[index]
            val source = sourceStart[index]

            return if (obfuscated >= 0 && lineNumber in obfuscated..obfuscatedEnd[index]) {
                source + (lineNumber - obfuscated)
            } else {
                lineNumber
            }
        }
    }

    private class ClassInfo(val originalName: String) {
        val groups = HashMap<String, MethodGroup>(8)

        fun add(method: ParsedMethod) {
            groups.getOrPut(method.name) { MethodGroup() }.add(
                name = method.name,
                sourceStart = method.sourceStart,
                sourceEnd = method.sourceEnd,
                obfuscatedStart = method.obfuscatedStart,
                obfuscatedEnd = method.obfuscatedEnd,
            )
        }
    }

    private class ParsedMethod(
        val name: String,
        val sourceStart: Int,
        val sourceEnd: Int,
        /** -1 when the mapping has no inline range for this entry. */
        val obfuscatedStart: Int,
        val obfuscatedEnd: Int,
    )

    companion object {
        val EMPTY = ProguardRetrace(HashMap())

        /**
         * Hard stop for pathological files: real maps are far below this, and the index would
         * need gigabytes beyond it.
         */
        private const val MAX_METHODS = 4_000_000

        private val FRAME_REGEX = Regex("""^(\s*)at\s+([^\s(]+)\((.*)\)\s*$""")
        private val LINE_NUMBER_REGEX = Regex(""":(\d+)\)?\s*$""")
        private val HEADER_REGEX =
            Regex("""^(\s*(?:Caused by:\s*|Suppressed:\s*)?)([A-Za-z_$][\w$.]*)(:.*)?$""")

        /** Convenience overload for tests and in-memory callers. */
        fun parse(mapping: String): ProguardRetrace = parse(mapping.reader().buffered())

        /**
         * Parses a mapping file line by line without ever holding the whole text in memory.
         */
        fun parse(reader: BufferedReader): ProguardRetrace {
            val classes = HashMap<String, ClassInfo>(4096)

            var current: ClassInfo? = null
            var methods = 0

            reader.forEachLine { raw ->
                val line = raw.trimEnd()

                if (line.isEmpty()) return@forEachLine

                // A class header has no indentation
                if (line[0] != ' ' && line[0] != '\t') {
                    current = parseClassHeader(line, classes)
                    return@forEachLine
                }

                val builder = current ?: return@forEachLine
                val method = parseMethod(line) ?: return@forEachLine

                builder.add(method)
                methods++

                if (methods > MAX_METHODS) {
                    throw IllegalStateException("Mapping file exceeds $MAX_METHODS methods")
                }
            }

            return ProguardRetrace(classes)
        }

        /** `com.example.Foo -> a.b.c:` */
        private fun parseClassHeader(line: String, classes: HashMap<String, ClassInfo>): ClassInfo? {
            if (!line.endsWith(':')) return null

            val arrow = line.lastIndexOf(" -> ")
            if (arrow <= 0) return null

            val originalName = line.substring(0, arrow)
            val obfuscatedName = line.substring(arrow + 4, line.length - 1)

            if (originalName.isEmpty() || obfuscatedName.isEmpty()) return null

            val info = ClassInfo(originalName)
            classes[obfuscatedName] = info

            return info
        }

        /**
         * `    12:34:sig -> b` and `    12:34:sig:56:58 -> b` (inline frame).
         *
         * Field lines (`    java.lang.String name -> a`) have no `NN:NN:` prefix and are
         * skipped by the first numeric check.
         */
        private fun parseMethod(line: String): ParsedMethod? {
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

            val obfuscatedName = line.substring(arrow + 4)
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

            return ParsedMethod(
                name = obfuscatedName,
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
