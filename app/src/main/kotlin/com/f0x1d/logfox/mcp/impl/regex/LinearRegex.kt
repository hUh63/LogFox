package com.f0x1d.logfox.mcp.impl.regex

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
 */
internal class LinearRegex(pattern: String, private val ignoreCase: Boolean) {

    private val nfa: Nfa
    private val start: Int
    private val anchoredStart: Boolean
    private val anchoredEnd: Boolean

    init {
        val parser = Parser(pattern)

        start = parser.parse()
        nfa = parser.nfa
        anchoredStart = parser.anchoredStart
        anchoredEnd = parser.anchoredEnd
    }

    fun containsMatchIn(text: String): Boolean {
        val length = text.length
        val startSeeds = intArrayOf(start)

        var current = closureOf(startSeeds, 1)
        var position = 0

        while (true) {
            val acceptAllowed = if (anchoredEnd) {
                position == length || (position == length - 1 && text[length - 1] == '\n')
            } else {
                true
            }

            if (acceptAllowed && current.contains(ACCEPT)) return true

            if (position == length) return false

            if (!anchoredStart && position > 0) {
                current = mergeClosure(startSeeds, current)
            }

            val char = text[position]
            val next = HashSet<Int>(8)

            for (state in current) {
                if (state == ACCEPT) continue

                val matcher = nfa.matchers[state] ?: continue

                if (!matcher.matches(char, ignoreCase)) continue

                val out = nfa.out1[state]

                if (out != NO_STATE) next.add(out)
            }

            if (next.isEmpty()) {
                // Nothing consumed this character; only a restart at the next position can help
                if (anchoredStart) return false

                position++
                current = closureOf(startSeeds, 1)
                continue
            }

            current = closureOf(next)
            position++
        }
    }

    /**
     * Epsilon closure of [seeds]: consuming states (and [ACCEPT]) end up in the result, splits are
     * expanded. [into] is extended in place when given, which is how a new start position is
     * merged into an existing set.
     */
    private fun closureOf(seeds: IntArray, count: Int, into: HashSet<Int>? = null): HashSet<Int> {
        val result = into ?: HashSet(count * 4 + 8)

        val stack = ArrayList<Int>(count + 8)
        val seen = HashSet<Int>(count * 4 + 8)

        for (index in 0 until count) {
            val seed = seeds[index]

            if (seen.add(seed)) stack.add(seed)
        }

        while (stack.isNotEmpty()) {
            val state = stack.removeAt(stack.size - 1)

            if (state == ACCEPT) {
                result.add(ACCEPT)
                continue
            }

            if (nfa.matchers[state] != null) {
                result.add(state)
                continue
            }

            val first = nfa.out1[state]

            if (first != NO_STATE && seen.add(first)) stack.add(first)

            val second = nfa.out2[state]

            if (second != NO_STATE && seen.add(second)) stack.add(second)
        }

        return result
    }

    private fun mergeClosure(seeds: IntArray, into: HashSet<Int>): HashSet<Int> {
        val result = HashSet<Int>(into.size * 2 + 8)

        result.addAll(into)

        return closureOf(seeds, seeds.size, result)
    }

    private fun closureOf(states: HashSet<Int>): HashSet<Int> {
        val seeds = IntArray(states.size)
        var index = 0

        for (state in states) seeds[index++] = state

        return closureOf(seeds, index)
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
