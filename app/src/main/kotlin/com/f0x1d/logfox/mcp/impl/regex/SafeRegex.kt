package com.f0x1d.logfox.mcp.impl.regex

import com.f0x1d.logfox.nativebridge.LogFoxNative

/**
 * A compiled regular expression that cannot run for an unbounded time.
 *
 * Patterns arrive from MCP clients (an LLM typing a search), so they are untrusted input. A
 * backtracking engine such as `java.util.regex` has a category of patterns - nested quantifiers
 * like `(a+)+`, an alternation under a quantifier like `(a|aa)+` - whose run time is exponential
 * in the input length. A log line is allowed to be a few thousand characters, which is more than
 * enough for such a pattern to burn minutes of CPU, and the search tools call the pattern once per
 * buffered line.
 *
 * The usual "fix" (cap the number of scanned lines, truncate the line) does not remove the
 * problem, it only bounds the damage by refusing to work on real data. The actual fix is to make
 * the *engine* linear: a pattern whose shape can backtrack exponentially is compiled with
 * [LinearRegex] instead, which simulates an NFA (one state set per character) and therefore runs in
 * O(length x states) for every input. Fast, non-pathological patterns keep using the JDK engine,
 * which is much faster on ordinary input, so this costs nothing in the common case.
 *
 * The only constructs the linear engine cannot express are backreferences (`\1`) and lookaround
 * (`(?=...)`); those are rejected with a clear message rather than run unbounded, because no
 * engine can evaluate them in guaranteed linear time.
 */
internal class SafeRegex private constructor(
    /** The pattern as written, for messages. */
    val source: String,
    private val fast: Regex?,
    private val linear: LinearRegex?,
    /** Rough compiled size (states for the linear engine), used to bound the cache. */
    val weight: Int,
) {

    fun containsMatchIn(text: String): Boolean =
        fast?.containsMatchIn(text) ?: linear!!.containsMatchIn(text)

    /**
     * True when [scanLineIndices] can scan a batch of lines in one native call.
     *
     * Only the linear engine has a native batch scanner; a fast JDK pattern stays per-line
     * (it runs in-process and is already cheap). When the native library is missing the flag
     * is false too, so callers never waste a join/shuffle on a path that would fall back.
     */
    val supportsBatchScan: Boolean
        get() = linear?.hasNativeHandle == true

    /**
     * Indices of [lines] matched by the pattern, scanned in one native call, or null when the
     * batch path is not usable (fast pattern, native missing, a line contains '\n') and the
     * caller must fall back to per-line [containsMatchIn].
     *
     * @throws RegexBudgetExceededException when a line hits the per-match work budget.
     */
    fun scanLineIndices(lines: List<String>): IntArray? = linear?.scanLines(lines)

    /**
     * Same as [scanLineIndices] over lines already joined with '\n' (see
     * [LinearRegex.scanLinesText]). Null when this is not a linear pattern with a native handle.
     *
     * @throws RegexBudgetExceededException when a line hits the per-match work budget.
     */
    fun scanLineText(text: String): IntArray? = linear?.scanLinesText(text)

    companion object {
        /**
         * Compilation is cached: the same filter is applied to every line, and the tools are
         * polled in loops, so rebuilding the engine per call would be wasteful.
         *
         * The bound is by weight, not only by entry count: a linear NFA can hold thousands of
         * states, so 64 of them could pin tens of MB in a static map for the server's lifetime.
         */
        private const val CACHE_SIZE = 64
        private const val CACHE_MAX_WEIGHT = 20_000

        private val cache = object : LinkedHashMap<String, SafeRegex>(CACHE_SIZE, 0.75f, true) {}
        private var cacheWeight = 0

        /**
         * Bumped by [clearCache] and by [trimCache] when it evicts an entry: a per-thread cached
         * entry from an older generation is ignored and dropped on the next lookup instead of
         * pinning an engine that was cleared or whose native handle was released.
         */
        @Volatile
        private var cacheGeneration = 0

        /**
         * One-entry per-thread cache in front of the global map.
         *
         * Every search tool compiles its pattern on each call and clients poll the same query in
         * a loop: `compile` used to be `@Synchronized` on the companion, so every request (even
         * a cache hit) queued on one monitor - concurrent searches with different patterns
         * serialised on it. The per-thread slot answers the repeated-pattern case with no lock
         * at all; everything else still takes the lock, as before.
         */
        private class LastCompile(
            val key: String,
            val generation: Int,
            compiled: SafeRegex,
        ) {
            // Weak so clearCache() can reclaim the Kotlin NFA even on a thread that never
            // compiles another regex; the generation check already prevents stale reuse.
            val compiled = java.lang.ref.WeakReference(compiled)
        }

        private val lastCompile = ThreadLocal<LastCompile?>()

        /** Drops every cached engine (called when the server stops). */
        @Synchronized
        fun clearCache() {
            // Free native pattern handles; per-thread NFA scratch is shared across engines and
            // holds no reference back to them, so it never pins evicted LinearRegex instances.
            cache.values.forEach { it.linear?.releaseThreadLocals() }
            cache.clear()
            cacheWeight = 0
            cacheGeneration++
        }

        /**
         * @throws IllegalArgumentException when the pattern is invalid, or when it needs a
         * construct that cannot be evaluated in bounded time.
         */
        fun compile(pattern: String, ignoreCase: Boolean = true): SafeRegex {
            // The flags are part of the key: "x" (no ignore case) and "!x" must not collide
            // with "!"-prefixed patterns compiled with ignoreCase (which used to share a key)
            val key = (if (ignoreCase) "i\u0000" else "s\u0000") + pattern

            val last = lastCompile.get()

            if (last != null && last.generation == cacheGeneration && last.key == key) {
                last.compiled.get()?.let { return it }
            }

            val compiled = compileLocked(key, pattern, ignoreCase)

            lastCompile.set(LastCompile(key, cacheGeneration, compiled))

            return compiled
        }

        @Synchronized
        private fun compileLocked(key: String, pattern: String, ignoreCase: Boolean): SafeRegex {
            cache[key]?.let { return it }

            val compiled = when (val verdict = RegexSafety.analyze(pattern)) {
                RegexSafety.Verdict.Safe -> SafeRegex(
                    source = pattern,
                    fast = Regex(
                        pattern,
                        if (ignoreCase) setOf(RegexOption.IGNORE_CASE) else emptySet<RegexOption>(),
                    ),
                    linear = null,
                    weight = maxOf(1, pattern.length),
                )

                is RegexSafety.Verdict.NeedsLinearEngine -> {
                    val linear = LinearRegex(pattern, ignoreCase)

                    SafeRegex(
                        source = pattern,
                        fast = null,
                        linear = linear,
                        weight = linear.stateCount + 1,
                    )
                }

                is RegexSafety.Verdict.Unsupported -> throw IllegalArgumentException(verdict.message)
            }

            cache[key] = compiled
            cacheWeight += compiled.weight
            trimCache()

            return compiled
        }

        private fun trimCache() {
            val iterator = cache.entries.iterator()
            var evicted = false

            while (iterator.hasNext() && (cache.size > CACHE_SIZE || cacheWeight > CACHE_MAX_WEIGHT)) {
                val eldest = iterator.next()
                cacheWeight -= eldest.value.weight
                // Release the evicted engine's native handle (idempotent). Bump the generation
                // below so a thread whose lastCompile still points at this SafeRegex does not
                // keep returning a handle that has just been freed.
                eldest.value.linear?.releaseThreadLocals()
                iterator.remove()
                evicted = true
            }

            if (evicted) cacheGeneration++
        }
    }
}

/**
 * Structural analysis of a pattern: does its *shape* make a backtracking engine explore an
 * exponential number of paths?
 *
 * This is about shapes, not about any particular input, so the answer does not depend on how long
 * a line is. A pattern is only ever routed to the linear engine when its shape is known to be
 * dangerous; everything else keeps the fast JDK engine.
 */
internal object RegexSafety {

    sealed interface Verdict {
        data object Safe : Verdict

        /** Exponential shape, expressible by [LinearRegex]. */
        data class NeedsLinearEngine(val reason: String) : Verdict

        /** Needs backtracking to be correct at all (backreference/lookaround). */
        data class Unsupported(val message: String) : Verdict
    }

    fun analyze(pattern: String): Verdict {
        var index = 0

        /** Per open group: how many quantifiers appeared inside it (nested groups included). */
        val groupQuantifiers = ArrayList<Int>()
        val groupHasAlternation = ArrayList<Boolean>()

        var reason: String? = null
        var lastWasQuantifier = false
        var topLevelQuantifiers = 0

        fun markQuantifier() {
            if (groupQuantifiers.isEmpty()) {
                // A single top-level quantifier is harmless, but several wide ones (.*a.*a...)
                // cause polynomial backtracking in the JDK engine and the CPU cannot be
                // interrupted by a coroutine timeout
                topLevelQuantifiers++
            } else {
                groupQuantifiers[groupQuantifiers.size - 1] =
                    groupQuantifiers[groupQuantifiers.size - 1] + 1
            }
        }

        while (index < pattern.length) {
            val char = pattern[index]

            when {
                char == '\\' -> {
                    val next = pattern.getOrNull(index + 1) ?: return Verdict.Unsupported(
                        "the pattern ends with a backslash",
                    )

                    if (next.isDigit() && next != '0') {
                        return Verdict.Unsupported(
                            "backreference \\$next needs a backtracking engine, which cannot run " +
                                "in bounded time; rewrite the pattern without it",
                        )
                    }

                    index += 2
                    lastWasQuantifier = false
                }

                char == '[' -> {
                    index = skipClass(pattern, index)
                    lastWasQuantifier = false
                }

                char == '(' -> {
                    val modifier = pattern.getOrNull(index + 1)

                    if (modifier == '?') {
                        val kind = pattern.getOrNull(index + 2)

                        if (kind == '=' || kind == '!') {
                            return Verdict.Unsupported(
                                "lookaround (${pattern.substring(index, minOf(index + 4, pattern.length))}) " +
                                    "needs a backtracking engine, which cannot run in bounded time",
                            )
                        }

                        if (kind == '<') {
                            // (?<name>...) is a named capturing group, not lookbehind. Lookbehind
                            // is (?<=...) / (?<!...), handled above. Java requires the name to
                            // start with a Latin letter and continue with Latin letters/digits.
                            val close = pattern.indexOf('>', index + 3)

                            if (close < 0) {
                                return Verdict.Unsupported("named group without '>'")
                            }

                            val name = pattern.substring(index + 3, close)

                            if (name.isEmpty() || !name[0].isLatinLetter() ||
                                name.any { !it.isLatinLetter() && it !in '0'..'9' }
                            ) {
                                return Verdict.Unsupported("invalid named group name")
                            }

                            index = close + 1
                        } else if (kind == ':') {
                            index += 3
                        } else {
                            return Verdict.Unsupported("group modifier (?$kind")
                        }
                    } else {
                        index += 1
                    }

                    groupQuantifiers.add(0)
                    groupHasAlternation.add(false)
                    lastWasQuantifier = false
                }

                char == ')' -> {
                    index++
                    val quantified = isQuantifierAt(pattern, index)

                    val innerQuantifiers = popGroupQuantifiers(groupQuantifiers)
                    val hadAlternation = popLast(groupHasAlternation)

                    // Several quantifiers in one group (e.g. (a+b+), (\w+\d+), ((a+)(b+)))
                    // let the backtracker split the same input in many ways. A single quantifier
                    // per group ((\d{4})-(\d{2})) is fine and stays on the fast JDK engine.
                    if (innerQuantifiers >= 2) reason = "multiple quantifiers inside one group"

                    // A quantifier applied to this group: exponential when the group itself can
                    // match variable-length text or alternates
                    if (quantified) {
                        if (innerQuantifiers > 0) reason = "a quantified group that contains a quantifier"
                        else if (hadAlternation) reason = "a quantified group that alternates"
                    }

                    // Propagate the flags to the enclosing group: marking only the innermost
                    // group let one extra pair of parentheses hide the shape ((a+))+ was
                    // reported Safe and handed to the backtracking engine. The quantifier
                    // applied to this group (if any) also belongs to the parent's count.
                    val parent = groupQuantifiers.size - 1

                    if (parent >= 0) {
                        val contributed = innerQuantifiers + if (quantified) 1 else 0

                        if (contributed > 0) groupQuantifiers[parent] += contributed
                        if (hadAlternation) groupHasAlternation[parent] = true
                    }

                    lastWasQuantifier = quantified
                }

                char == '|' -> {
                    if (groupHasAlternation.isEmpty()) {
                        // top-level alternation: harmless unless under a quantifier, and there is
                        // no group to quantify here
                    } else {
                        groupHasAlternation[groupHasAlternation.size - 1] = true
                    }

                    index++
                    lastWasQuantifier = false
                }

                char == '*' || char == '+' || char == '?' -> {
                    // `?` right after a quantifier is a lazy marker, not a second quantifier
                    if (!(char == '?' && lastWasQuantifier)) markQuantifier()

                    index++
                    lastWasQuantifier = true
                }

                char == '{' -> {
                    index = skipBraces(pattern, index)
                    markQuantifier()
                    lastWasQuantifier = true
                }

                else -> {
                    index++
                    lastWasQuantifier = false
                }
            }
        }

        val found = reason
            ?: if (topLevelQuantifiers >= 2) "several top-level quantifiers (polynomial backtracking)" else null

        return if (found != null) Verdict.NeedsLinearEngine(found) else Verdict.Safe
    }

    private fun Char.isLatinLetter(): Boolean = this in 'a'..'z' || this in 'A'..'Z'

    /** `MutableList.removeLastOrNull` is shadowed by the API 35 `List` method on some builds. */
    private fun popLast(values: ArrayList<Boolean>): Boolean =
        if (values.isEmpty()) false else values.removeAt(values.size - 1)

    private fun popGroupQuantifiers(values: ArrayList<Int>): Int =
        if (values.isEmpty()) 0 else values.removeAt(values.size - 1)

    private fun isQuantifierAt(pattern: String, index: Int): Boolean {
        val char = pattern.getOrNull(index) ?: return false

        return char == '*' || char == '+' || char == '?' || char == '{'
    }

    /** Skips a `[...]` class and returns the index right after it. */
    private fun skipClass(pattern: String, start: Int): Int {
        var index = start + 1
        var first = true

        while (index < pattern.length) {
            val char = pattern[index]

            if (char == '\\') {
                index += 2
                first = false
                continue
            }

            if (char == ']' && !first) return index + 1

            first = false
            index++
        }

        return pattern.length
    }

    /** Skips a `{...}` bound and returns the index right after it. */
    private fun skipBraces(pattern: String, start: Int): Int {
        val close = pattern.indexOf('}', start)

        return if (close < 0) pattern.length else close + 1
    }
}
