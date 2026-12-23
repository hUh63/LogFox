package com.f0x1d.logfox.mcp.impl.regex

import com.f0x1d.logfox.nativebridge.LogFoxNative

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

/**
 * Work one `containsMatchIn` call may do before the pattern is called too expensive.
 *
 * Linear means `O(length x states)` - but a 10 character pattern such as `(a{64}){64}` compiles
 * to ~4160 states, so a single 4000 character log line is 16 million state visits, and the tools
 * run the pattern over every buffered line. Without a budget the "linear" engine was linear in
 * the same way a very slow queue is fast: it never stopped.
 */
private const val MAX_WORK_PER_MATCH = 4_000_000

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
     * One simulation buffer per thread, reused across calls.
     *
     * A fresh Run per `containsMatchIn` allocated three IntArrays sized to the state count -
     * for a few thousand states ~50 KB per scanned log line, i.e. gigabytes of garbage on a
     * 60 000 line buffer. The buffers are pure scratch and reset(cleared) per run.
     */
    private val runs = ThreadLocal.withInitial { Run() }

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
     * not per line.
     */
    private val nativeHandle: Long = LogFoxNative.compile(pattern, ignoreCase)

    fun containsMatchIn(text: String): Boolean {
        if (nativeHandle != 0L) {
            when (LogFoxNative.containsMatchIn(nativeHandle, text)) {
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

        return runs.get().execute(text)
    }

    /**
     * Releases this thread's scratch buffers and the native pattern (called when the compiled
     * regex is dropped).
     */
    fun releaseThreadLocals() {
        runs.remove()
        LogFoxNative.free(nativeHandle)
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
     * One match run: holds the simulation arrays for a single [containsMatchIn] call.
     *
     * This used to build a fresh HashSet<Int> per input character plus two more for every
     * epsilon closure (boxing every state id): several collections per character on the engine
     * that scans up to a hundred thousand lines. The sets are plain IntArrays with generation
     * marks now.
     */
    private inner class Run {

        private val stateCount = nfa.matchers.size

        /** marks[state] == generation means the state already belongs to the set being built. */
        private val marks = IntArray(stateCount)
        private var generation = 0

        private val stack = IntArray(stateCount + 4)
        private val outSeeds = IntArray(stateCount + 1)
        private val startSeeds = intArrayOf(start)

        private var current = StateSet()
        private var next = StateSet()

        /**
         * State visits of this run. Reset per call, so it is a per-match budget: a scan that
         * cannot finish one line is refused instead of burning a core for minutes.
         */
        private var work = 0

        fun execute(text: String): Boolean {
            current.clear()
            next.clear()

            work = 0

            val length = text.length
            var position = 0

            addClosure(current, startSeeds, 1)

            while (true) {
                val acceptAllowed = if (anchoredEnd) {
                    position == length || (position == length - 1 && text[length - 1] == '\n')
                } else {
                    true
                }

                if (acceptAllowed && current.accept) return true

                if (position == length) return false

                if (!anchoredStart && position > 0) {
                    // A new start position begins here: merge its closure into the current set
                    addClosure(current, startSeeds, 1)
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
                    addClosure(current, startSeeds, 1)
                    continue
                }

                next.clear()
                addClosure(next, outSeeds, outCount)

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
        private fun addClosure(target: StateSet, seeds: IntArray, count: Int) {
            generation++

            if (generation == 0) {
                // Generator overflow (not reached in practice): reset all marks
                marks.fill(0)
                generation = 1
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
            if (anyChar) return char != '\n'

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
                index++

                if (pattern.startsWith("?:", index)) {
                    index += 2
                } else if (peek() == '?') {
                    throw unsupported("group modifiers")
                }

                val inner = alternation()

                if (peek() != ')') throw unsupported("unbalanced (")

                index++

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
}
