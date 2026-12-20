package com.f0x1d.logfox.feature.filters.api.model

import com.f0x1d.logfox.feature.logging.api.model.LogLine

fun LogLine.suits(filters: List<UserFilter>) = listOf(this)
    .filterAndSearch(filters)
    .isNotEmpty()

/**
 * A filter set compiled once and reused for every log line.
 *
 * [suits] compiled every enabled filter (and allocated two single-element lists) per line;
 * on the recording path that is thousands of short-lived objects per second.
 */
interface LogFilterMatcher {
    fun matches(logLine: LogLine): Boolean
}

private class LogFilterMatcherImpl(
    private val includingFilters: List<CompiledFilter>,
    private val excludingFilters: List<CompiledFilter>,
) : LogFilterMatcher {
    override fun matches(logLine: LogLine): Boolean {
        if (excludingFilters.any { it.lineSuits(logLine) }) return false

        return includingFilters.isEmpty() || includingFilters.any { it.lineSuits(logLine) }
    }
}

/** Compiles [this] once - reuse the result for every line instead of calling [suits]. */
fun List<UserFilter>.compileMatcher(): LogFilterMatcher {
    val compiled = mapNotNull { it.compile() }

    return LogFilterMatcherImpl(
        includingFilters = compiled.filter { it.filter.including },
        excludingFilters = compiled.filter { !it.filter.including },
    )
}

fun List<LogLine>.filterAndSearch(
    filters: List<UserFilter>,
    query: String? = null,
    caseSensitive: Boolean = true,
) = filterByExtendedFilters(filters).let {
    if (query == null) {
        it
    } else {
        it.filter { logLine ->
            logLine.tag.contains(query, ignoreCase = !caseSensitive) ||
                logLine.content.contains(query, ignoreCase = !caseSensitive)
        }
    }
}

private fun List<LogLine>.filterByExtendedFilters(filters: List<UserFilter>): List<LogLine> {
    if (filters.isEmpty()) return this

    // Regexes are compiled once per filtering pass. Compiling inside the predicate meant
    // one Regex (NFA build) per log line per filter, i.e. tens of thousands of compilations
    // per refresh once a regex filter was enabled
    // A filter whose regex does not compile is skipped entirely. Falling back to "matches
    // everything" was fine for including filters, but for excluding ones it matched EVERY
    // line and hid the whole log list.
    val compiledFilters = filters.mapNotNull { it.compile() }

    val includingFilters = compiledFilters.filter { it.filter.including }
    val excludingFilters = compiledFilters.filter { !it.filter.including }

    return filter { logLine ->
        val shouldExclude = excludingFilters.any {
            it.lineSuits(logLine)
        }

        if (shouldExclude) {
            false
        } else {
            includingFilters.run {
                if (isEmpty()) {
                    true
                } else {
                    any {
                        it.lineSuits(logLine)
                    }
                }
            }
        }
    }
}

private class CompiledFilter(
    val filter: UserFilter,
    private val tagMatcher: (String) -> Boolean,
    private val contentMatcher: (String) -> Boolean,
) {
    fun lineSuits(logLine: LogLine) = with(filter) {
        (allowedLevels.isEmpty() || allowedLevels.contains(logLine.level)) &&
            uid.equalsOrTrueIfNull(logLine.uid) &&
            pid.equalsOrTrueIfNull(logLine.pid) &&
            tid.equalsOrTrueIfNull(logLine.tid) &&
            packageName.equalsOrTrueIfNull(logLine.packageName ?: "") &&
            tagMatcher(logLine.tag) &&
            contentMatcher(logLine.content)
    }
}

private fun UserFilter.compile(): CompiledFilter? {
    val tagMatcher = compileMatcher(tag, tagRegex) ?: return null
    val contentMatcher = compileMatcher(content, contentRegex) ?: return null

    return CompiledFilter(
        filter = this,
        tagMatcher = tagMatcher,
        contentMatcher = contentMatcher,
    )
}

private fun String?.equalsOrTrueIfNull(other: String) = if (this == null) true else other == this

/**
 * Exact value matches, unless the "regex" switch of the filter is on: then the value is
 * treated as a regular expression and matched against the whole log tag/content
 * (F0x1d/LogFox#240). An invalid pattern is treated as "this condition is not set": treating
 * it as "matches nothing" emptied the whole list for an including filter with no hint at all,
 * and the edit screen now flags the broken expression anyway.
 */
private fun compileMatcher(pattern: String?, regex: Boolean): ((String) -> Boolean)? {
    if (pattern == null) return { true }

    if (!regex) return { other -> other.contains(pattern) }

    // A nested-quantifier pattern (e.g. (a+)+, (x|xx)+) backtracks exponentially in
    // java.util.regex: one long line (a merged crash dump is tens of KB) can freeze the whole
    // list pass for minutes. Refuse to run it as an expression and search for it literally.
    if (isExpensiveRegex(pattern)) return { other -> other.contains(pattern) }

    // null means "this filter is unusable": the caller drops the whole filter instead of
    // treating a broken pattern as a match (see filterByExtendedFilters)
    val compiled = cachedRegex(pattern) ?: return null

    return { other -> compiled.containsMatchIn(other) }
}

/** Longest pattern still compiled: anything longer is treated as literal text. */
private const val MAX_REGEX_LENGTH = 256

/**
 * A group that contains a quantifier or an alternation and is itself quantified (`(a+)+`,
 * `(x|xx)+`, `(a*)*`) is the classic exponential backtracking shape of `java.util.regex`.
 * Checked structurally, before the engine ever sees the pattern.
 */
private val EXPENSIVE_GROUP_QUANTIFIER =
    Regex("""\((?:[^()\\]|\\.)*(?:[+*|])(?:[^()\\]|\\.)*\)\s*[+*{]""")

/** True for patterns that must not reach the backtracking engine ([Regex]) at all. */
fun isExpensiveRegex(pattern: String): Boolean =
    pattern.length > MAX_REGEX_LENGTH || EXPENSIVE_GROUP_QUANTIFIER.containsMatchIn(pattern)

/**
 * Compilation is cached by pattern: inside a list pass each pattern was compiled once, but the
 * recorder calls [suits] for every single log line, which silently turned into one Regex build
 * per filter per line (thousands per second while recording).
 */
// A lock-free map: suits() runs for every single line while recording, so a synchronized
// LinkedHashMap would serialise the whole pipeline on this cache. When the cap is reached only
// one entry is dropped instead of clearing everything (clearing at 64 used to evict every hot
// pattern at once for any filter set larger than the cap).
private val regexCache = java.util.concurrent.ConcurrentHashMap<String, Regex>()

private const val MAX_CACHED_REGEX = 256

private fun cachedRegex(pattern: String): Regex? {
    regexCache[pattern]?.let { return it }

    val compiled = runCatching { Regex(pattern) }.getOrNull() ?: return null

    if (regexCache.size >= MAX_CACHED_REGEX) {
        regexCache.keys.firstOrNull()?.let { stale -> regexCache.remove(stale) }
    }

    regexCache[pattern] = compiled

    return compiled
}
