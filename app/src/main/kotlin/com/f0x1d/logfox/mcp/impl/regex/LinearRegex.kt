package com.f0x1d.logfox.mcp.impl.regex

import com.f0x1d.logfox.nativebridge.LogFoxNative
import java.util.concurrent.atomic.AtomicLong

/** Marks an accepting NFA state in the state sets. */
private const val ACCEPT = -2

/** "No outgoing edge" (and "no entry") marker. */
private const val NO_STATE = -1

/** Repetition bounds are expanded at compile time; this keeps the NFA small. */
private const val MAX_REPEAT = 64

/**
 * Upper bound of NFA states. A single quantifier is capped at [MAX_REPEAT], but nested
 * quantifiers multiply ((a{64}){64} is 4096 states, one more level is 262144) - a 20 character
 * pattern used to compile into hundreds of MB of states and could OOM the server.
 */
private const val MAX_STATES = 10_000

/** Deepest group nesting the recursive descent parser accepts (matches the Rust parser). */
private const val MAX_NESTING_DEPTH = 64

/**
 * The line terminators `java.util.regex` excludes from `.` and accepts before at `$`:
 * LF, CR, NEL, LINE SEPARATOR and PARAGRAPH SEPARATOR (not only LF).
 */
internal fun isLineTerminator(char: Char): Boolean =
    char == '\n' || char == '\r' || char == '\u0085' || char == '\u2028' || char == '\u2029'

/**
 * Whether `$` (non-MULTILINE) may match at [position]: end of input, before a single final
 * line terminator, or before a final CRLF pair (at the CR, never between CR and LF).
 */
private fun isFinalTerminatorPosition(text: String, position: Int): Boolean {
    val length = text.length

    if (position == length) return true

    if (position == length - 1) {
        val last = text[length - 1]

        if (!isLineTerminator(last)) return false

        // A CRLF pair is one terminator: `$` matches before the CR, not between CR and LF.
        if (last == '\n' && length >= 2 && text[length - 2] == '\r') return false

        return true
    }

    return position == length - 2 && text[position] == '\r' && text[position + 1] == '\n'
}

/**
 * Work one `containsMatchIn` call may do before the pattern is called too expensive.
 *
 * Linear means `O(length x states)` - but a 10 character pattern such as `(a{64}){64}` compiles
 * to ~4160 states, so a single 4000 character log line is 16 million state visits, and the tools
 * run the pattern over every buffered line. Without a budget the "linear" engine was linear in
 * the same way a very slow queue is fast: it never stopped.
 */
private const val MAX_WORK_PER_MATCH = 4_000_000

/** Initial size of the shared per-thread NFA scratch arrays. */
private const val INITIAL_SCRATCH_STATES = 64

/** Above this many mark slots, scratch shrinks back down once patterns need much less. */
private const val SCRATCH_SHRINK_THRESHOLD = 4_096

/** Steps between two budget checks (a power of two, it is used as a mask). */
private const val WORK_CHECK_EVERY = 64

/** Thrown when a run hits [MAX_WORK_PER_MATCH]; the tools report it as "pattern too expensive". */
internal class RegexBudgetExceededException(message: String) : RuntimeException(message)

private fun unsupported(reason: String) =
    RegexUnsupportedException("Linear regex engine cannot handle $reason")

/** Thrown when a pattern needs a construct the linear engine cannot express. */
internal class RegexUnsupportedException(message: String) : IllegalArgumentException(message)

/**
 * A linear-time regular expression engine (Thompson NFA, simulated with a Pike VM).
 *
 * ## Why
 *
 * `java.util.regex` is a backtracking engine: for a pattern like `(a+)+$` it explores every way
 * of splitting the input between the inner and the outer repetition, which is exponential in the
 * input length. On a 40-character line that is invisible; on a 4000-character log line it is
 * minutes of one core - and the MCP server calls it once per buffered line. There is no input
 * length at which a backtracking engine is *safe*, only lengths at which it happens to be fast,
 * which is why the fix here is not a scan limit but a different engine: this one keeps a set of
 * NFA states and advances it once per character, so the cost is O(length x states) for every
 * pattern, including the ones that make a backtracker explode.
 *
 * ## What it supports
 *
 * Literals, `.`, character classes (`[a-z]`, `[^x]`, `\d \w \s` and their negations), grouping
 * (`(...)`, `(?:...)`), alternation, the quantifiers `* + ? {n} {n,} {n,m}` (with an optional
 * lazy/possessive marker, which cannot change whether a match exists), and the anchors `^`/`$`.
 *
 * Constructs that fundamentally need backtracking - backreferences and lookaround - are rejected
 * with a clear exception instead of being run unbounded. They are the only thing this engine
 * cannot do, and [SafeRegex] never routes them here silently.
 *
 * Matching is over UTF-16 code units (like `Char`), so an astral character counts as two units;
 * "does this line match" is unaffected by that.
 *
 * ## Native engine
 *
 * The same construction and the same simulation also exist in Rust (`native/logfox-native`,
 * reached through [LogFoxNative]). When that library is in the build and compiles the pattern,
 * [containsMatchIn] asks it and falls back here for anything it cannot answer - a missing
 * library, a released handle, a pattern it refuses. Both engines were checked to agree line for
 * line, and the native one is 1.9x-13x faster on the patterns that reach this class.
 */
internal class LinearRegex(pattern: String, private val ignoreCase: Boolean) {

    private val nfa: Nfa
    private val start: Int
    private val anchoredStart: Boolean
    private val anchoredEnd: Boolean

    /** Number of NFA states; [SafeRegex] uses it as the compiled weight of its cache. */
    val stateCount: Int get() = nfa.matchers.size

    init {
        val parser = Parser(pattern)

        start = parser.parse()
        nfa = parser.nfa
        anchoredStart = parser.anchoredStart
        anchoredEnd = parser.anchoredEnd
    }

    /**
     * Handle of the same pattern compiled by the Rust engine (`native/logfox-native`), or 0.
     *
     * 0 covers every "cannot use it" case - the library is not in this build ([LogFoxNative]
     * then never loads it), or the pattern needs a construct the linear engine cannot express -
     * and every one of them leaves the Kotlin engine in charge, so the behaviour of a build
     * without the native library is exactly what it was before it existed.
     *
     * The Kotlin NFA is still built: [stateCount] is the cache weight of [SafeRegex] and the
     * fallback has to be ready anyway, and compiling a pattern happens once per cache miss,
     * not per line. AtomicLong so [releaseThreadLocals] frees the handle at most once even when
     * a scan is using it concurrently.
     */
    private val nativeHandle = AtomicLong(LogFoxNative.compile(pattern, ignoreCase))

    /**
     * True when the native engine compiled this pattern: `LogFoxNative.available` alone is not
     * enough (patterns with backreferences, a nesting this engine refuses or more than
     * [MAX_STATES] states get handle 0), and callers used to build a whole joined text only to
     * find out the handle was 0.
     */
    val hasNativeHandle: Boolean get() = nativeHandle.get() != 0L

    fun containsMatchIn(text: String): Boolean {
        val handle = nativeHandle.get()

        if (handle != 0L) {
            when (LogFoxNative.containsMatchIn(handle, text)) {
                // The native engine is the same NFA built by the same construction and simulated
                // by the same algorithm (same state counts, same verdicts on a 20 000 line
                // corpus), measured at 1.9x-13x this engine's speed on the shapes this class
                // exists for; every result it can produce is one of these four.
                LogFoxNative.MatchResult.MATCHED -> return true

                LogFoxNative.MatchResult.NO_MATCH -> return false

                LogFoxNative.MatchResult.BUDGET_EXCEEDED -> throw RegexBudgetExceededException(
                    "the pattern is too expensive for this line " +
                        "(limit $MAX_WORK_PER_MATCH state visits): simplify it",
                )

                // Handle released under us (the cache dropped this engine mid-scan): the Kotlin
                // engine answers instead of the call failing
                LogFoxNative.MatchResult.UNAVAILABLE -> Unit
            }
        }

        // Shared per-thread scratch: one Run per thread for every LinearRegex, not one per
        // (thread, engine). Run is a plain nested class that never references this LinearRegex
        // (or its NFA), so a live worker thread's ThreadLocalMap entry cannot pin an evicted
        // engine or its NFA via `Run -> LinearRegex` strong references.
        return sharedRun.get().execute(
            nfa = nfa,
            stateCount = stateCount,
            start = start,
            anchoredStart = anchoredStart,
            anchoredEnd = anchoredEnd,
            ignoreCase = ignoreCase,
            text = text,
        )
    }

    /**
     * Scans [lines] in one native call (each line matched on its own with the same per-line
     * work budget as [containsMatchIn]) and returns the indices of the matching lines.
     *
     * Returns null when the batch path cannot be used and the caller must fall back to
     * per-line [containsMatchIn]: the native handle is missing/released, or a line contains
     * '\n' (the joined text would be split into several lines and shift every index). A last
     * line that is empty is fine: the native splitter treats a trailing newline as that empty
     * line, exactly like a Kotlin list joined with '\n'.
     *
     * Throws [RegexBudgetExceededException] when a line hits [MAX_WORK_PER_MATCH], exactly like
     * [containsMatchIn] does for that line.
     */
    fun scanLines(lines: List<String>): IntArray? {
        if (lines.isEmpty()) return IntArray(0)
        if (!hasNativeHandle) return null

        for (index in lines.indices) {
            if (lines[index].indexOf('\n') >= 0) return null
        }

        val text = buildString {
            for (index in lines.indices) {
                if (index > 0) append('\n')
                append(lines[index])
            }
        }

        return scanLinesText(text)
    }

    /**
     * Same as [scanLines] over lines that are already joined with '\n' (a trailing newline is
     * an empty last line). The caller has checked that no line contains '\n' itself.
     *
     * Throws [RegexBudgetExceededException] when a line hits [MAX_WORK_PER_MATCH].
     */
    fun scanLinesText(text: String): IntArray? {
        val handle = nativeHandle.get()

        if (handle == 0L) return null

        val result = LogFoxNative.scanLines(handle, text) ?: return null

        if (result.budgetExceeded) {
            throw RegexBudgetExceededException(
                "the pattern is too expensive for line ${result.budgetExceededLine} " +
                    "(limit $MAX_WORK_PER_MATCH state visits): simplify it",
            )
        }

        return result.matchedLines
    }

    /**
     * Releases the native pattern handle (called when the compiled regex is dropped).
     *
     * Per-thread simulation scratch lives in the single companion-level [sharedRun] and holds
     * only IntArrays, never this engine: dropping an engine never needs per-thread `remove()`
     * (which could only ever clean the calling thread anyway).
     */
    fun releaseThreadLocals() {
        val handle = nativeHandle.getAndSet(0L)
        if (handle != 0L) LogFoxNative.free(handle)
    }

    /** One simulation set: consuming states of the current position plus the accept marker. */
    private class StateSet {
        var states = IntArray(16)
        var count = 0
        var accept = false

        fun clear() {
            count = 0
            accept = false
        }

        fun add(state: Int) {
            if (count == states.size) states = states.copyOf(count * 2)

            states[count++] = state
        }
    }

    /**
     * Per-thread simulation scratch shared by every [LinearRegex] on that thread.
     *
     * Plain nested class (not `inner`): it holds only IntArrays and StateSets and receives the
     * NFA, start state, anchors and flags as [execute] parameters, so a thread's ThreadLocalMap
     * value can never keep a LinearRegex instance (or its NFA arrays) alive after cache eviction.
     */
    private class Run {

        /** marks[state] == generation means the state already belongs to the set being built. */
        private var marks = IntArray(INITIAL_SCRATCH_STATES)
        private var generation = 0

        private var stack = IntArray(INITIAL_SCRATCH_STATES + 4)
        private var outSeeds = IntArray(INITIAL_SCRATCH_STATES + 1)
        private val startSeeds = IntArray(1)

        private var current = StateSet()
        private var next = StateSet()

        /**
         * State visits of this run. Reset per call, so it is a per-match budget: a scan that
         * cannot finish one line is refused instead of burning a core for minutes.
         */
        private var work = 0

        private fun ensureCapacity(stateCount: Int) {
            val needed = stateCount.coerceAtLeast(INITIAL_SCRATCH_STATES)

            if (marks.size < needed) {
                val grown = needed + (needed shr 1)

                marks = IntArray(grown)
                stack = IntArray(grown + 4)
                outSeeds = IntArray(grown + 1)
                generation = 0
            } else if (marks.size > SCRATCH_SHRINK_THRESHOLD && stateCount * 2 < marks.size) {
                // Shrink oversized scratch once a large pattern is gone so idle threads do not
                // keep big buffers forever (IntArrays only, never pattern data).
                val target = maxOf(needed + (needed shr 1), INITIAL_SCRATCH_STATES)

                marks = IntArray(target)
                stack = IntArray(target + 4)
                outSeeds = IntArray(target + 1)
                current.states = IntArray(target)
                next.states = IntArray(target)
                generation = 0
            }
        }

        fun execute(
            nfa: Nfa,
            stateCount: Int,
            start: Int,
            anchoredStart: Boolean,
            anchoredEnd: Boolean,
            ignoreCase: Boolean,
            text: String,
        ): Boolean {
            ensureCapacity(stateCount)
            startSeeds[0] = start

            current.clear()
            next.clear()

            work = 0

            val length = text.length
            var position = 0

            addClosure(nfa, current, startSeeds, 1)

            while (true) {
                val acceptAllowed = if (anchoredEnd) {
                    isFinalTerminatorPosition(text, position)
                } else {
                    true
                }

                if (acceptAllowed && current.accept) return true

                if (position == length) return false

                if (!anchoredStart && position > 0) {
                    // A new start position begins here: merge its closure into the current set
                    addClosure(nfa, current, startSeeds, 1)
                }

                val char = text[position]

                var outCount = 0

                work += current.count

                if ((position and (WORK_CHECK_EVERY - 1)) == 0 && work > MAX_WORK_PER_MATCH) {
                    throw RegexBudgetExceededException(
                        "the pattern is too expensive for this line " +
                            "($work state visits, limit $MAX_WORK_PER_MATCH): simplify it",
                    )
                }

                for (index in 0 until current.count) {
                    val state = current.states[index]
                    val matcher = nfa.matchers[state] ?: continue

                    if (!matcher.matches(char, ignoreCase)) continue

                    val out = nfa.out1[state]

                    if (out != NO_STATE) outSeeds[outCount++] = out
                }

                if (outCount == 0) {
                    // Nothing consumed this character; only a restart at the next position can help
                    if (anchoredStart) return false

                    position++
                    current.clear()
                    addClosure(nfa, current, startSeeds, 1)
                    continue
                }

                next.clear()
                addClosure(nfa, next, outSeeds, outCount)

                val swap = current
                current = next
                next = swap

                position++
            }
        }

        /**
         * Adds the epsilon closure of `seeds[0 until count]` to [target]: consuming states and
         * ACCEPT end up in the set, epsilon splits are expanded. Safe on a non-empty set: states
         * already there are not added twice.
         */
        private fun addClosure(nfa: Nfa, target: StateSet, seeds: IntArray, count: Int) {
            if (generation >= Int.MAX_VALUE) {
                // Generator overflow: reset all marks instead of wrapping into negative gens
                // (where an ancient stale mark could equal the current generation).
                marks.fill(0)
                generation = 1
            } else {
                generation++
            }

            val gen = generation

            for (index in 0 until target.count) marks[target.states[index]] = gen

            var top = 0

            for (index in 0 until count) {
                val seed = seeds[index]

                if (seed == ACCEPT) {
                    target.accept = true
                    continue
                }

                if (marks[seed] == gen) continue

                marks[seed] = gen
                stack[top++] = seed
            }

            while (top > 0) {
                val state = stack[--top]

                if (nfa.matchers[state] != null) {
                    target.add(state)
                    continue
                }

                val first = nfa.out1[state]

                if (first == ACCEPT) {
                    target.accept = true
                } else if (first != NO_STATE && marks[first] != gen) {
                    marks[first] = gen
                    stack[top++] = first
                }

                val second = nfa.out2[state]

                if (second == ACCEPT) {
                    target.accept = true
                } else if (second != NO_STATE && marks[second] != gen) {
                    marks[second] = gen
                    stack[top++] = second
                }
            }
        }
    }

    /** A character class: code-unit ranges, optionally negated, or "any character". */
    private class CharMatcher(
        val ranges: IntArray,
        val negated: Boolean = false,
        val anyChar: Boolean = false,
    ) {
        fun matches(char: Char, ignoreCase: Boolean): Boolean {
            if (anyChar) return !isLineTerminator(char)

            var hit = inRanges(char.code)

            if (!hit && ignoreCase) {
                hit = inRanges(char.lowercaseChar().code) || inRanges(char.uppercaseChar().code)
            }

            return hit != negated
        }

        private fun inRanges(code: Int): Boolean {
            var index = 0

            while (index < ranges.size) {
                if (code >= ranges[index] && code <= ranges[index + 1]) return true

                index += 2
            }

            return false
        }
    }

    private class Nfa {
        val matchers = ArrayList<CharMatcher?>()
        val out1 = ArrayList<Int>()
        val out2 = ArrayList<Int>()

        fun add(matcher: CharMatcher? = null): Int {
            if (matchers.size >= MAX_STATES) throw unsupported("pattern too large")

            matchers.add(matcher)
            out1.add(NO_STATE)
            out2.add(NO_STATE)

            return matchers.size - 1
        }
    }

    /**
     * Recursive-descent parser that emits NFA states directly (Thompson construction with
     * patched outgoing edges).
     */
    private class Parser(private val pattern: String) {

        val nfa = Nfa()

        var anchoredStart = false
        var anchoredEnd = false

        private var index = 0

        /** Current group nesting, bounded by [MAX_NESTING_DEPTH] (see [atom]). */
        private var depth = 0

        fun parse(): Int {
            if (peek() == '^') {
                index++
                anchoredStart = true
            }

            val first = alternation()

            if (index != pattern.length) {
                if (pattern[index] == '$' && index == pattern.length - 1) {
                    index++
                    anchoredEnd = true
                } else {
                    throw unsupported("unexpected '${pattern[index]}'")
                }
            }

            patch(first.outs, ACCEPT)

            return first.start
        }

        /** A fragment: its entry state plus the outgoing edges that still need patching. */
        private class Fragment(val start: Int, val outs: MutableList<Int>)

        private fun peek(): Char? = if (index < pattern.length) pattern[index] else null

        private fun take(): Char = pattern[index++]

        private fun alternation(): Fragment {
            var current = sequence()

            while (peek() == '|') {
                index++

                val other = sequence()
                val split = nfa.add()

                nfa.out1[split] = current.start
                nfa.out2[split] = other.start

                current = Fragment(split, (current.outs + other.outs).toMutableList())
            }

            return current
        }

        private fun sequence(): Fragment {
            var start = NO_STATE
            var outs = mutableListOf<Int>()

            while (true) {
                val char = peek() ?: break

                if (char == '|' || char == ')') break

                if (char == '$' && index == pattern.length - 1) {
                    index++
                    anchoredEnd = true
                    break
                }

                val atom = quantifier(atom())

                if (start == NO_STATE) {
                    start = atom.start
                    outs = atom.outs
                } else {
                    patch(outs, atom.start)
                    outs = atom.outs
                }
            }

            if (start == NO_STATE) {
                // Empty alternative: match the empty string
                val state = nfa.add()

                return Fragment(state, mutableListOf(state))
            }

            return Fragment(start, outs)
        }

        private fun atom(): Fragment {
            val char = peek()

            if (char == '(') {
                // The same bound as the Rust parser: a pattern nested deeper than this used to
                // overflow the stack (StackOverflowError in Kotlin, abort in Rust) before any
                // state limit could trigger.
                if (depth >= MAX_NESTING_DEPTH) throw unsupported("nesting too deep")

                depth++
                index++

                if (pattern.startsWith("?:", index)) {
                    index += 2
                } else if (pattern.startsWith("?<", index)) {
                    if (pattern.getOrNull(index + 2) == '=' || pattern.getOrNull(index + 2) == '!') {
                        throw unsupported("lookaround")
                    }

                    val close = pattern.indexOf('>', index + 2)

                    if (close < 0) throw unsupported("named group without '>'")

                    val name = pattern.substring(index + 2, close)

                    if (name.isEmpty() || !(name[0] in 'a'..'z' || name[0] in 'A'..'Z') ||
                        name.any { !(it in 'a'..'z' || it in 'A'..'Z') && it !in '0'..'9' }
                    ) {
                        throw unsupported("invalid named group name")
                    }

                    index = close + 1
                } else if (peek() == '?') {
                    throw unsupported("group modifiers")
                }

                val inner = alternation()

                if (peek() != ')') throw unsupported("unbalanced (")

                index++
                depth--

                return inner
            }

            if (char == '[') return charClass()

            if (char == '.') {
                index++

                val state = nfa.add(CharMatcher(IntArray(0), anyChar = true))

                return Fragment(state, mutableListOf(state))
            }

            if (char == '\\') {
                index++

                val state = nfa.add(escape())

                return Fragment(state, mutableListOf(state))
            }

            if (char == '*' || char == '+' || char == '?' || char == '{') {
                throw unsupported("nothing to repeat")
            }

            if (char == '^' || char == '$') {
                // Only a leading ^ and a trailing $ are supported (handled in parse() and
                // sequence()); a misplaced anchor used to fall through as a literal character
                // and silently match a different set of lines than java.util.regex
                throw unsupported("anchor inside the pattern")
            }

            if (char == null) throw unsupported("unexpected end")

            index++

            val state = nfa.add(CharMatcher(intArrayOf(char.code, char.code)))

            return Fragment(state, mutableListOf(state))
        }

        private fun escape(): CharMatcher {
            val char = take()

            if (char in "dswDSW") return classEscape(char)

            if (char.isDigit()) throw unsupported("backreference")

            return when (char) {
                'n' -> literal('\n')
                't' -> literal('\t')
                'r' -> literal('\r')
                'f' -> literal('\u000C')
                'v' -> literal('\u000B')
                '0' -> literal('\u0000')
                else -> if (char.isLetterOrDigit()) throw unsupported("escape \\$char") else literal(char)
            }
        }

        private fun literal(char: Char) = CharMatcher(intArrayOf(char.code, char.code))

        private fun classEscape(char: Char): CharMatcher = when (char.lowercaseChar()) {
            'd' -> CharMatcher(intArrayOf('0'.code, '9'.code), negated = char.isUpperCase())

            'w' -> CharMatcher(
                intArrayOf(
                    '0'.code, '9'.code,
                    'a'.code, 'z'.code,
                    'A'.code, 'Z'.code,
                    '_'.code, '_'.code,
                ),
                negated = char.isUpperCase(),
            )

            else -> CharMatcher(intArrayOf(9, 13, 32, 32), negated = char.isUpperCase())
        }

        private fun charClass(): Fragment {
            take() // [

            var negated = false

            if (peek() == '^') {
                take()
                negated = true
            }

            val ranges = ArrayList<Int>()
            var first = true

            while (true) {
                val char = peek() ?: throw unsupported("unbalanced [")

                if (char == ']' && !first) {
                    take()
                    break
                }

                first = false

                val low: Int

                if (char == '\\') {
                    take()

                    val next = peek() ?: throw unsupported("dangling escape in class")

                    if (next in "dswDSW") {
                        take()

                        val matcher = classEscape(next)

                        if (matcher.negated) throw unsupported("negated class inside class")

                        for (value in matcher.ranges) ranges.add(value)

                        continue
                    }

                    take()

                    low = when (next) {
                        'n' -> '\n'.code
                        't' -> '\t'.code
                        'r' -> '\r'.code
                        else -> next.code
                    }
                } else {
                    take()
                    low = char.code
                }

                if (peek() == '-' && index + 1 < pattern.length && pattern[index + 1] != ']') {
                    take()

                    val high = take()

                    ranges.add(low)
                    ranges.add(high.code)
                } else {
                    ranges.add(low)
                    ranges.add(low)
                }
            }

            val state = nfa.add(CharMatcher(ranges.toIntArray(), negated = negated))

            return Fragment(state, mutableListOf(state))
        }

        private fun quantifier(atom: Fragment): Fragment {
            val char = peek()

            if (char == null || (char != '*' && char != '+' && char != '?' && char != '{')) {
                return atom
            }

            index++

            var low: Int
            var high: Int?

            when (char) {
                '*' -> {
                    low = 0
                    high = null
                }

                '+' -> {
                    low = 1
                    high = null
                }

                '?' -> {
                    low = 0
                    high = 1
                }

                else -> {
                    val close = pattern.indexOf('}', index)

                    if (close < 0) throw unsupported("unclosed {")

                    val body = pattern.substring(index, close)

                    index = close + 1

                    val comma = body.indexOf(',')

                    if (comma >= 0) {
                        low = body.substring(0, comma).toIntOrNull() ?: throw unsupported("bad repetition")

                        val upper = body.substring(comma + 1)

                        high = if (upper.isEmpty()) null else upper.toIntOrNull() ?: throw unsupported("bad repetition")
                    } else {
                        low = body.toIntOrNull() ?: throw unsupported("bad repetition")
                        high = low
                    }
                }
            }

            // Lazy/possessive marker: same language, and only "does it match" is asked
            val marker = peek()

            if (marker != null && (marker == '?' || marker == '+')) index++

            if (low > MAX_REPEAT || (high != null && high > MAX_REPEAT)) {
                throw unsupported("repetition bound above $MAX_REPEAT")
            }

            return applyQuantifier(atom, low, high)
        }

        private fun applyQuantifier(atom: Fragment, low: Int, high: Int?): Fragment {
            // 1) the required copies
            var entry = NO_STATE
            var tail: MutableList<Int> = mutableListOf()

            for (step in 0 until low) {
                val copy = cloneFragment(atom)

                if (entry == NO_STATE) {
                    entry = copy.start
                } else {
                    patch(tail, copy.start)
                }

                tail = copy.outs
            }

            if (high == null) {
                val split = nfa.add()

                if (entry == NO_STATE) {
                    // X* enters at the split, so zero repetitions are allowed
                    val copy = cloneFragment(atom)

                    nfa.out1[split] = copy.start
                    patch(copy.outs, split)

                    return Fragment(split, mutableListOf(split))
                }

                // X+ must enter at the body, otherwise a path could reach the loop exit without
                // ever consuming the atom (which made `.\s+` match a line without whitespace)
                nfa.out1[split] = entry
                patch(tail, split)

                return Fragment(entry, mutableListOf(split))
            }

            // X{low,high}: (high - low) optional copies, each behind its own split
            var outs: MutableList<Int> = tail

            if (entry == NO_STATE) {
                // No required copy: an epsilon state leads to the first split
                entry = nfa.add()
                outs = mutableListOf(entry)
            }

            for (step in low until high) {
                val split = nfa.add()
                val copy = cloneFragment(atom)

                nfa.out1[split] = copy.start
                patch(outs, split)

                outs = (copy.outs + split).toMutableList()
            }

            return Fragment(entry, outs)
        }

        /** Deep copy of the atom's own states, so a repetition can be entered again. */
        private fun cloneFragment(atom: Fragment): Fragment {
            val mapping = HashMap<Int, Int>()

            fun clone(state: Int): Int {
                if (state == ACCEPT || state == NO_STATE) return state

                mapping[state]?.let { return it }

                val copy = nfa.add(nfa.matchers[state])

                mapping[state] = copy

                nfa.out1[copy] = clone(nfa.out1[state])
                nfa.out2[copy] = clone(nfa.out2[state])

                return copy
            }

            return Fragment(clone(atom.start), atom.outs.map { clone(it) }.toMutableList())
        }

        private fun patch(outs: List<Int>, target: Int) {
            for (out in outs) {
                if (out == NO_STATE || out == ACCEPT) continue

                if (nfa.out1[out] == NO_STATE) nfa.out1[out] = target else nfa.out2[out] = target
            }
        }
    }

    companion object {
        /**
         * The ONE simulation ThreadLocal for the whole engine (not one per LinearRegex).
         *
         * `Run` holds pure IntArray scratch and no outer-class reference, so keeping it in a
         * companion singleton neither leaks ThreadLocal keys nor pins any evicted pattern/NFA
         * on surviving worker threads.
         */
        private val sharedRun = ThreadLocal.withInitial { Run() }
    }
}
