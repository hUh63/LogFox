package com.f0x1d.logfox.feature.filters.api.model

import android.text.SpannableString
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import com.f0x1d.logfox.feature.logging.api.model.LogLine
import com.f0x1d.logfox.feature.logging.api.model.LogSearchMode
import com.f0x1d.logfox.nativebridge.LogFoxNative
import java.util.concurrent.atomic.AtomicLong

/** Text above this length is only matched on its prefix by user regexes. */
private const val MAX_REGEX_TEXT_CHARS = 8 * 1024

/** Upper bound on the UTF-16 units of one joined literal-search chunk (two strings). */
private const val BATCH_LITERAL_MAX_UNITS = 2_000_000

/**
 * Truncates to [MAX_REGEX_TEXT_CHARS] without splitting a surrogate pair: half an emoji is an
 * invalid UTF-16 sequence that the JVM regex and the native UTF-16 engine treat differently
 * (the hit test and the highlight could then disagree by one character).
 */
private fun String.truncatedForRegex(): String {
    if (length <= MAX_REGEX_TEXT_CHARS) return this
    val end = if (Character.isHighSurrogate(this[MAX_REGEX_TEXT_CHARS - 1])) {
        MAX_REGEX_TEXT_CHARS - 1
    } else {
        MAX_REGEX_TEXT_CHARS
    }
    return substring(0, end)
}

/** Marks one rendered line may carry before the highlight stops (a pathological pattern). */
private const val MAX_HIGHLIGHT_SPANS = 64

/**
 * Lines joined into one native batch scan at most.
 *
 * Same chunk size the MCP batch scanner uses: bounds the joined string (and its UTF-16 copy
 * inside Rust) while cutting the number of JNI round trips by three orders of magnitude.
 */
private const val BATCH_QUERY_LINES = 4096

/**
 * A zero-copy view of the first [length] characters of [source].
 *
 * The regex engine only needs a [CharSequence], so capping the text it sees no longer has to
 * copy it: `take(8 * 1024)` built a fresh 8 KiB string for every long line on every pass. The
 * characters searched are exactly the same, so the result is too.
 */
private class TruncatedCharSequence(
    private val source: CharSequence,
    override val length: Int,
) : CharSequence {
    override fun get(index: Int): Char = source[index]

    override fun subSequence(startIndex: Int, endIndex: Int): CharSequence {
        val end = minOf(endIndex, length)

        return if (startIndex >= end) "" else source.subSequence(startIndex, end)
    }

    override fun toString(): String = source.subSequence(0, length).toString()
}

/**
 * True when [pattern] carries a lazy quantifier (`*?`, `+?`, `??`, `{m,n}?`).
 *
 * The native engine treats the marker as a no-op (its only answer used to be "does it
 * match"), so a lazy pattern would get greedy spans there; those patterns keep the Kotlin
 * regex for the highlight, where the span is what the user typed.
 */
private fun hasLazyQuantifier(pattern: String): Boolean {
    var index = pattern.indexOf('?')

    while (index > 0) {
        val previous = pattern[index - 1]

        if (previous == '*' || previous == '+' || previous == '?' || previous == '}') return true

        index = pattern.indexOf('?', index + 1)
    }

    return false
}

/** [this] cut to at most [limit] characters; the text itself while it is short enough. */
private fun CharSequence.truncatedTo(limit: Int): CharSequence {
    if (length <= limit) return this
    val end = if (Character.isHighSurrogate(this[limit - 1])) limit - 1 else limit
    return TruncatedCharSequence(this, end)
}

/**
 * The quick-search query, compiled once.
 *
 * The list mapper and the reducer each carried their own copy of the "normal / inverted /
 * regex" rule, and they did not agree: the reducer had no [isExpensiveRegex] guard and no
 * 8 KiB cap on the matched text, so a pathological pattern froze the main thread there while
 * the mapper refused to run it - and the export/copy paths (which go through the reducer)
 * saw a different set of lines than the screen.
 *
 * The semantics are the mapper's, which is what the list has always shown:
 *  * NORMAL - literal `contains` on tag or content,
 *  * INVERT - the same, negated,
 *  * REGEX - [Regex.containsMatchIn] over at most [MAX_REGEX_TEXT_CHARS] of tag and content;
 *    a pattern that does not compile, is too long or backtracks exponentially
 *    ([isExpensiveRegex]) falls back to the literal search instead of hiding every line.
 *
 * The hit test itself runs on the Rust linear-time engine ([LogFoxNative]) whenever it compiled
 * the pattern, which removes the exponential-backtracking ceiling (a pattern [isExpensiveRegex]
 * flags now matches correctly instead of being searched as plain text) and is faster per line;
 * the Kotlin [Regex] stays compiled as the highlight engine and as the fallback when the native
 * library is missing, the handle was released or the work budget ran out. The handle lives as
 * long as this object and is freed when the query is evicted from the [cache].
 */
class CompiledLogQuery private constructor(
    private val mode: LogSearchMode,
    private val query: String?,
    private val caseSensitive: Boolean,
    private val regex: Regex?,
    /** Registry handle of the pattern in the native engine, 0 when there is none. */
    initialNativeHandle: Long,
    /** REGEX mode, but the pattern did not compile: searched as plain text instead. */
    val invalidRegex: Boolean,
    /** REGEX mode, but the pattern is exponential (or too long) and no native engine exists: searched as plain text. */
    val expensiveFallback: Boolean,
) {

    @Volatile
    private var nativeHandle: Long = initialNativeHandle

    /**
     * The pattern uses a lazy quantifier (`*?`, `+?`, `??`, `{m,n}?`), which the native span
     * engine does not honour. Decided once per compiled query: it used to be re-scanned over
     * the whole pattern for every highlighted line, twice (content and tag).
     */
    private val lazyQuantifier: Boolean = query != null && hasLazyQuantifier(query)

    /** Frees the native handle; called when this query leaves the cache. Safe to call twice. */
    @Synchronized
    fun releaseNative() {
        val handle = nativeHandle

        if (handle != 0L) {
            nativeHandle = 0L

            LogFoxNative.free(handle)
        }
    }

    /**
     * One regex hit test: the native linear-time engine first (bounded to [MAX_REGEX_TEXT_CHARS]
     * like the Kotlin engine), the Kotlin [Regex] when it is unavailable or out of budget, and
     * the literal search for an exponential pattern that has no Kotlin engine at all.
     */
    private fun regexContains(text: String): Boolean {
        val handle = nativeHandle

        if (handle != 0L) {
            val bounded = text.truncatedForRegex()

            when (LogFoxNative.containsMatchIn(handle, bounded)) {
                LogFoxNative.MatchResult.MATCHED -> return true
                LogFoxNative.MatchResult.NO_MATCH -> return false
                LogFoxNative.MatchResult.BUDGET_EXCEEDED,
                LogFoxNative.MatchResult.UNAVAILABLE,
                -> {}
            }
        }

        val engine = regex

        if (engine != null) {
            // Bound the text handed to the engine: a single merged dump line can be tens of
            // KB, and backtracking cost grows with the input length
            return engine.containsMatchIn(text.truncatedTo(MAX_REGEX_TEXT_CHARS))
        }

        val pattern = query?.takeIf { it.isNotEmpty() } ?: return false

        // An expensive pattern that had a native handle but whose handle was freed by the
        // bounded cache must not silently turn into a literal search. Re-acquire it through the
        // cache (same key -> same query, or a fresh compile after eviction); only patterns with
        // no native engine at all keep the documented literal fallback.
        if (mode == LogSearchMode.REGEX && !invalidRegex && !expensiveFallback) {
            val fresh = of(mode, query, caseSensitive)

            if (fresh !== this) return fresh.regexContains(text)
        }

        return text.contains(pattern, ignoreCase = !caseSensitive)
    }

    /** True when REGEX mode has an engine to run: the native one, the Kotlin one, or both. */
    private val hasRegexEngine: Boolean
        get() = nativeHandle != 0L || regex != null

    /** True when there is something to search for; without it every line matches. */
    val hasQuery: Boolean get() = !query.isNullOrEmpty()

    /** True when [logLine] passes the query (already accounting for the inverted mode). */
    fun matches(logLine: LogLine): Boolean {
        // An empty string is "no query", exactly like null: `hasQuery` and `highlight` already
        // treated it that way, while this function only checked null. With INVERT or REGEX + an
        // empty query `contains("")` is true for every line and got negated - the list emptied
        // itself as soon as an invert/regex mode was toggled after clearing the search, and
        // copy/export saw zero lines.
        val pattern = query?.takeIf { it.isNotEmpty() } ?: return true

        val matched = if (mode == LogSearchMode.REGEX) {
            regexContains(logLine.tag) || regexContains(logLine.content)
        } else {
            val ignoreCase = !caseSensitive
            logLine.tag.contains(pattern, ignoreCase = ignoreCase) ||
                logLine.content.contains(pattern, ignoreCase = ignoreCase)
        }

        return if (mode == LogSearchMode.INVERT) !matched else matched
    }

    /**
     * Batch verdicts of the REGEX query for [lines]: `1` matched, `0` rejected, `-1` unknown
     * (the caller must fall back to [matches] for that row). null when batch scanning does not
     * apply at all: not REGEX mode, no query, or the native engine is unavailable.
     *
     * [matches] runs two JNI calls per line (tag, then content) - at 100k buffered lines that is
     * 200k round trips and 200k UTF-16 copies on every keystroke in the search box. Joining the
     * tags (and separately the contents) of a chunk into one string and using the engine's
     * line-index scanner answers the same question in one call per field and chunk. Tag and
     * content are never joined together: a match could otherwise start in the tag and end in
     * the content. Lines holding an embedded '\n' (merged stack traces) and lines longer than
     * the per-line cap are left unknown so the per-line path keeps its exact semantics.
     */
    fun batchMatches(lines: List<LogLine>): ByteArray? {
        val pattern = query?.takeIf { it.isNotEmpty() } ?: return null

        // NORMAL / INVERT: the same joined-chunk trick with the native substring scanner
        if (mode != LogSearchMode.REGEX) return batchLiteralMatches(lines, pattern)

        val handle = nativeHandle

        if (handle == 0L) return null

        val verdicts = ByteArray(lines.size) { -1 }

        val tags = StringBuilder()
        val contents = StringBuilder()
        val mapping = IntArray(minOf(lines.size, BATCH_QUERY_LINES))

        var chunkStart = 0

        while (chunkStart < lines.size) {
            val chunkEnd = minOf(chunkStart + BATCH_QUERY_LINES, lines.size)

            tags.setLength(0)
            contents.setLength(0)
            var count = 0

            for (position in chunkStart until chunkEnd) {
                val line = lines[position]
                val tag = line.tag
                val content = line.content

                if (tag.indexOf('\n') >= 0 || content.indexOf('\n') >= 0) continue

                if (tag.length > MAX_REGEX_TEXT_CHARS || content.length > MAX_REGEX_TEXT_CHARS) continue

                if (count > 0) {
                    tags.append('\n')
                    contents.append('\n')
                }

                tags.append(tag)
                contents.append(content)
                mapping[count++] = position
            }

            if (count > 0) {
                val tagScan = LogFoxNative.scanLines(handle, tags.toString()) ?: return null
                val contentScan = LogFoxNative.scanLines(handle, contents.toString()) ?: return null

                // A budget overrun stops the native scan early, so the tail verdict would be
                // "no match" rather than "unknown": hand the whole pass to the per-line engine
                if (tagScan.budgetExceeded || contentScan.budgetExceeded) return null

                for (index in 0 until count) verdicts[mapping[index]] = 0

                for (index in tagScan.matchedLines) {
                    if (index in 0 until count) verdicts[mapping[index]] = 1
                }

                for (index in contentScan.matchedLines) {
                    if (index in 0 until count) verdicts[mapping[index]] = 1
                }
            }

            chunkStart = chunkEnd
        }

        return verdicts
    }

    /**
     * Batch verdicts of the literal (NORMAL / INVERT) query.
     *
     * The default search mode used to skip the batch path entirely: every line paid two Kotlin
     * `String.contains(ignoreCase = true)` walks. The native scanner answers the whole joined
     * chunk at once with the same folding rule (verified in the Rust tests), so a search in the
     * default mode costs one JNI call per field per chunk instead of two per line.
     */
    private fun batchLiteralMatches(lines: List<LogLine>, pattern: String): ByteArray? {
        if (lines.isEmpty() || !LogFoxNative.available) return null

        val verdicts = ByteArray(lines.size) { -1 }
        val tags = StringBuilder()
        val contents = StringBuilder()
        val mapping = IntArray(minOf(lines.size, BATCH_QUERY_LINES))
        val ignoreCase = !caseSensitive
        val inverted = mode == LogSearchMode.INVERT
        val hitValue: Byte = if (inverted) 0 else 1

        var chunkStart = 0

        while (chunkStart < lines.size) {
            tags.setLength(0)
            contents.setLength(0)
            var count = 0
            var units = 0
            var position = chunkStart
            val chunkLimit = minOf(chunkStart + BATCH_QUERY_LINES, lines.size)

            while (position < chunkLimit) {
                val line = lines[position]
                val tag = line.tag
                val content = line.content

                if (tag.indexOf('\n') >= 0 || content.indexOf('\n') >= 0) {
                    position++
                    continue
                }

                if (tag.length > MAX_REGEX_TEXT_CHARS || content.length > MAX_REGEX_TEXT_CHARS) {
                    position++
                    continue
                }

                val lineUnits = tag.length + content.length + 2

                if (count > 0 && units + lineUnits > BATCH_LITERAL_MAX_UNITS) break

                if (count > 0) {
                    tags.append('\n')
                    contents.append('\n')
                }

                tags.append(tag)
                contents.append(content)
                units += lineUnits
                mapping[count++] = position
                position++
            }

            if (count > 0) {
                val tagScan = LogFoxNative.scanContainsLines(tags.toString(), pattern, ignoreCase)
                    ?: return null
                val contentScan = LogFoxNative.scanContainsLines(contents.toString(), pattern, ignoreCase)
                    ?: return null

                for (index in 0 until count) verdicts[mapping[index]] = if (inverted) 1 else 0

                for (index in tagScan) {
                    if (index in 0 until count) verdicts[mapping[index]] = hitValue
                }

                for (index in contentScan) {
                    if (index in 0 until count) verdicts[mapping[index]] = hitValue
                }
            }

            chunkStart = if (position > chunkStart) position else chunkStart + 1
        }

        return verdicts
    }

    /**
     * [displayText] with every occurrence of the query marked with a background span of
     * [color], or [displayText] itself when there is nothing to mark.
     *
     * The occurrences are searched in [tag] and [content] - the very strings [matches] looks at,
     * with the same normal/regex rule and the same [MAX_REGEX_TEXT_CHARS] cap - and are then
     * projected onto the rendered line through [tagStart] / [contentStart] (their offset inside
     * [displayText], or -1 when that part is not rendered). A row is therefore marked exactly
     * where it matched: "highlighted" always means "matched", and a row that passed because of
     * its tag is marked in the tag.
     *
     * Nothing is marked in the inverted mode (a hit means the query is *not* there) and at most
     * [limit] spans are added to one line.
     */
    fun highlight(
        displayText: CharSequence,
        tag: String,
        tagStart: Int,
        content: String,
        contentStart: Int,
        color: Int,
        limit: Int = MAX_HIGHLIGHT_SPANS,
    ): CharSequence {
        val pattern = query ?: return displayText

        // An empty pattern matches everywhere and an inverted hit means "not there": neither has
        // anything to mark
        if (pattern.isEmpty() || mode == LogSearchMode.INVERT) return displayText

        // Never re-span: spans handed in again would stack a second layer on the same text
        if (displayText is Spanned) return displayText

        // Without the native engine AND without the Kotlin one nothing can find the ranges:
        // falling through to HighlightMarks would search for the regex SOURCE as a literal and
        // paint unrelated text; no highlight is honest, a wrong highlight is not.
        if (mode == LogSearchMode.REGEX && regex == null && nativeHandle == 0L) {
            return displayText
        }

        val marks = HighlightMarks(
            target = displayText,
            pattern = pattern,
            regex = regex,
            caseSensitive = caseSensitive,
            color = color,
            limit = limit,
            nativeRanges = if (mode == LogSearchMode.REGEX) {
                { source, max -> nativeHighlightRanges(source, max) }
            } else {
                null
            },
        )

        if (contentStart >= 0 && content.isNotEmpty()) {
            marks.add(content, contentStart)
        }

        if (tagStart >= 0 && tag.isNotEmpty()) {
            marks.add(tag, tagStart)
        }

        return marks.result()
    }

    /**
     * Match spans of [source] from the linear engine, packed as
     * `[count, start0, end0, ...]`, or null to keep the Kotlin regex.
     *
     * The native engine ignores lazy quantifiers (`*?`, `+?`, `??`, `{m,n}?`) - it only ever
     * answered "does it match" - so a pattern that uses one keeps the Kotlin regex for the
     * highlight, where the span means what the user typed. The text is capped at the same
     * [MAX_REGEX_TEXT_CHARS] the hit test uses, so a mark can only appear where a match was
     * found.
     */
    private fun nativeHighlightRanges(source: String, limit: Int): IntArray? {
        val handle = nativeHandle

        if (handle == 0L || limit <= 0 || source.isEmpty()) return null

        if (lazyQuantifier) return null

        return LogFoxNative.findRanges(handle, source.truncatedForRegex(), limit)
    }

    companion object {
        /**
         * How many compiled queries are kept. The list mapper builds one per visibility change,
         * the reducer one per refresh tick for copy/export/selection (visibleLineMatcher()), so
         * without a cache every tick compiled the regex again and ran the structural
         * expensive-pattern scan (which allocates a deque) on the main thread.
         */
        private const val CACHE_SIZE = 16

        private data class CacheKey(
            val mode: LogSearchMode,
            val query: String?,
            val caseSensitive: Boolean,
        )

        private val cache = object : LinkedHashMap<CacheKey, CompiledLogQuery>(CACHE_SIZE, 0.75f, true) {}

        @Synchronized
        fun of(mode: LogSearchMode, query: String?, caseSensitive: Boolean): CompiledLogQuery {
            val normalized = query?.takeIf { it.isNotEmpty() }
            val key = CacheKey(mode, normalized, caseSensitive)

            cache[key]?.let { return it }

            var compiled: Regex? = null
            var handle = 0L
            var invalid = false
            var expensive = false

            if (normalized != null && mode == LogSearchMode.REGEX) {
                // The native linear-time engine handles every pattern shape in bounded time,
                // so it is compiled first; 0 means "unavailable or unsupported pattern".
                if (normalized.length <= MAX_REGEX_LENGTH) {
                    handle = LogFoxNative.compile(normalized, ignoreCase = !caseSensitive)
                }

                // A user-typed pattern runs against every buffered line on every tick. Refuse
                // to compile exponential shapes in the backtracking engine and cap the length;
                // an unused regex cannot be interrupted by cancelling the coroutine. With the
                // native engine in charge such a pattern is matched (not downgraded to text).
                if (isExpensiveRegex(normalized)) {
                    expensive = handle == 0L
                } else {
                    val result = runCatching {
                        Regex(normalized, if (caseSensitive) emptySet() else setOf(RegexOption.IGNORE_CASE))
                    }

                    compiled = result.getOrNull()

                    if (compiled == null) {
                        invalid = true

                        // Never run a pattern the Kotlin parser rejects on the native engine
                        if (handle != 0L) {
                            LogFoxNative.free(handle)
                            handle = 0L
                        }
                    }
                }
            }

            val created = CompiledLogQuery(
                mode = mode,
                query = normalized,
                caseSensitive = caseSensitive,
                regex = compiled,
                initialNativeHandle = handle,
                invalidRegex = invalid,
                expensiveFallback = expensive,
            )

            if (cache.size >= CACHE_SIZE) {
                val oldest = cache.entries.iterator()

                if (oldest.hasNext()) {
                    val entry = oldest.next()
                    entry.value.releaseNative()
                    oldest.remove()
                }
            }

            cache[key] = created

            return created
        }
    }
}

fun LogLine.suits(filters: List<UserFilter>) = listOf(this)
    .filterAndSearch(filters)
    .isNotEmpty()

/**
 * Collects the search highlight of one rendered line.
 *
 * The [SpannableString] is built on the first mark only, so a line without a visible match
 * (or a query that marks nothing) costs nothing but the scan [CompiledLogQuery.matches] already
 * paid for. Every match is searched with the same rule the hit test uses: the regex over the
 * zero-copy [MAX_REGEX_TEXT_CHARS] view, otherwise a literal search that honours
 * [caseSensitive].
 */
private class HighlightMarks(
    private val target: CharSequence,
    private val pattern: String,
    private val regex: Regex?,
    private val caseSensitive: Boolean,
    private val color: Int,
    private val limit: Int,
    /** Spans from the native engine in REGEX mode, or null (literal mode, no native handle). */
    private val nativeRanges: ((source: String, max: Int) -> IntArray?)? = null,
) {
    private var marked: SpannableString? = null

    private var count = 0

    /** Marks every occurrence of the query inside [source], which starts at [offset] in [target]. */
    fun add(source: String, offset: Int) {
        if (count >= limit) return

        val packed = nativeRanges?.invoke(source, limit - count)

        if (packed != null) {
            addNativeRanges(packed, offset)
            return
        }

        if (regex != null) {
            addRegexMatches(source, offset)
        } else if (nativeRanges == null) {
            addLiteralMatches(source, offset)
        }
        // A native-only pattern (no Kotlin regex) that fell back here has no ranges to paint
    }

    fun result(): CharSequence = marked ?: target

    /** Marks packed `[count, start0, end0, ...]` spans from the native engine. */
    private fun addNativeRanges(packed: IntArray, offset: Int) {
        val total = packed[0].coerceIn(0, (packed.size - 1) / 2)
        var index = 0

        while (index < total && count < limit) {
            val start = packed[1 + index * 2]
            val end = packed[2 + index * 2]

            if (end > start) {
                mark(offset + start, offset + end)
            }

            index++
        }
    }

    private fun addRegexMatches(source: String, offset: Int) {
        val engine = regex ?: return
        // Same text the hit test hands to the engine, through the same zero-copy view
        val text = source.truncatedTo(MAX_REGEX_TEXT_CHARS)
        var from = 0

        while (count < limit && from <= text.length) {
            val found = engine.find(text, from) ?: return
            val start = found.range.first
            val end = found.range.last + 1

            // An empty match (e.g. `a*`) has nothing to paint, but it must still advance
            if (end > start) {
                mark(offset + start, offset + end)
                from = end
            } else {
                from = start + 1
            }
        }
    }

    private fun addLiteralMatches(source: String, offset: Int) {
        var from = 0

        while (count < limit) {
            val start = source.indexOf(pattern, from, ignoreCase = !caseSensitive)

            if (start < 0) return

            val end = start + pattern.length

            mark(offset + start, offset + end)

            from = end
        }
    }

    private fun mark(start: Int, end: Int) {
        if (end <= start || count >= limit) return

        // Clamp to the target: an offset that does not fit means the projection was wrong, and a
        // wrong highlight is worse than none
        if (start < 0 || end > target.length) return

        val spans = marked ?: SpannableString(target)

        marked = spans

        spans.setSpan(
            BackgroundColorSpan(color),
            start,
            end,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
        )

        count++
    }
}

/**
 * A filter set compiled once and reused for every log line.
 *
 * [suits] compiled every enabled filter (and allocated two single-element lists) per line;
 * on the recording path that is thousands of short-lived objects per second.
 */
interface LogFilterMatcher {
    fun matches(logLine: LogLine): Boolean

    /**
     * Batch verdicts of the whole filter chain for [lines]: `1` passed, `0` rejected, `-1`
     * unknown (caller must fall back to [matches] for that row). null when no native regex
     * filter is present or the batch scan cannot run, i.e. there is no JNI work to save.
     *
     * One joined `'\n'`-separated scan per native regex field per 4096-line chunk replaces up
     * to two `nativeMatches` calls per filter per line.
     */
    fun batchMatches(lines: List<LogLine>): ByteArray? = null
}

private class LogFilterMatcherImpl(
    private val includingFilters: List<CompiledFilter>,
    private val excludingFilters: List<CompiledFilter>,
) : LogFilterMatcher {
    override fun matches(logLine: LogLine): Boolean {
        if (excludingFilters.any { it.lineSuits(logLine) }) return false

        return includingFilters.isEmpty() || includingFilters.any { it.lineSuits(logLine) }
    }

    override fun batchMatches(lines: List<LogLine>): ByteArray? {
        if (lines.isEmpty()) return null

        // Assign one batch slot to every distinct native regex field. Shared FieldMatcher
        // instances (the same pattern on tag and content) reuse their slot.
        val fields = ArrayList<FieldMatcher>()

        for (filter in includingFilters + excludingFilters) {
            for (field in listOf(filter.tagMatcher, filter.contentMatcher)) {
                if (field.nativeHandle != 0L && field.batchIndex < 0) {
                    field.batchIndex = fields.size
                    fields.add(field)
                }
            }
        }

        if (fields.isEmpty()) return null

        val fieldCount = fields.size
        val verdicts = ByteArray(lines.size) { -1 }
        val builders = Array(fieldCount) { StringBuilder() }
        val mapping = IntArray(minOf(lines.size, BATCH_QUERY_LINES))
        val fieldVerdicts = IntArray(minOf(lines.size, BATCH_QUERY_LINES) * fieldCount)

        var chunkStart = 0

        while (chunkStart < lines.size) {
            val chunkEnd = minOf(chunkStart + BATCH_QUERY_LINES, lines.size)
            var count = 0

            for (position in chunkStart until chunkEnd) {
                val line = lines[position]
                val tag = line.tag
                val content = line.content

                if (tag.indexOf('\n') >= 0 || content.indexOf('\n') >= 0) continue
                if (tag.length > MAX_REGEX_TEXT_CHARS || content.length > MAX_REGEX_TEXT_CHARS) continue

                if (count > 0) {
                    for (builder in builders) builder.append('\n')
                }

                for (field in fields) {
                    builderFor(builders, field).append(if (field.isTag) tag else content)
                }

                mapping[count++] = position
            }

            if (count > 0) {
                // All eligible rows start with "unknown" for every field; a budget overrun
                // must abort the whole batch rather than treat the tail as "no match".
                java.util.Arrays.fill(fieldVerdicts, 0, count * fieldCount, 0)

                for (field in fields) {
                    val index = field.batchIndex
                    val scan = LogFoxNative.scanLines(field.nativeHandle, builders[index].toString())
                        ?: return null

                    if (scan.budgetExceeded) return null

                    for (matched in scan.matchedLines) {
                        if (matched in 0 until count) fieldVerdicts[matched * fieldCount + index] = 1
                    }
                }

                for (row in 0 until count) {
                    val line = lines[mapping[row]]
                    val offset = row * fieldCount

                    val excluded = excludingFilters.any { it.lineSuits(line, fieldVerdicts, offset) }
                    val included = includingFilters.isEmpty() ||
                        includingFilters.any { it.lineSuits(line, fieldVerdicts, offset) }

                    verdicts[mapping[row]] = if (!excluded && included) 1 else 0
                }
            }

            chunkStart = chunkEnd
        }

        return verdicts
    }

    private fun builderFor(builders: Array<StringBuilder>, field: FieldMatcher): StringBuilder =
        builders[field.batchIndex]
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

/**
 * One tag/content field matcher of a [UserFilter]. Carries its native handle (when the field
 * is a regex) so a whole filter chain can be evaluated with one native scan per field per
 * chunk instead of two JNI calls per filter per line.
 *
 * [handleRef] is an [AtomicLong] so that an expensive pattern whose handle was evicted from the
 * bounded cache can recover once and reuse the fresh handle on every later line instead of
 * re-entering [filterNativeHandle] on each line.
 */
private class FieldMatcher(
    val isTag: Boolean,
    private val pattern: String?,
    regex: Boolean,
    handle: Long,
    fallback: Regex?,
    expensive: Boolean,
) {
    private val handleRef = AtomicLong(handle)
    private val literal: String? = if (regex || pattern == null) null else pattern
    private val expensiveLiteral: String? = if (regex && expensive && handle == 0L) pattern else null
    private val regexFallback: Regex? = if (regex && handle != 0L) fallback else
        if (regex && !expensive && handle == 0L) cachedRegex(pattern ?: "") else null

    /** An invalid regex with no native engine makes the whole filter unusable. */
    val unusable: Boolean = regex && handle == 0L && !expensive && regexFallback == null

    /** Slot in the current batch pass, or -1 when this field has no native handle. */
    var batchIndex: Int = -1

    val nativeHandle: Long get() = handleRef.get()

    fun matches(other: String, verdict: Int = -1): Boolean {
        when (verdict) {
            1 -> return true
            0 -> return false
        }

        literal?.let { return other.contains(it) }
        expensiveLiteral?.let { return other.contains(it) }

        val handle = handleRef.get()

        if (handle != 0L) {
            when (LogFoxNative.containsMatchIn(handle, other)) {
                LogFoxNative.MatchResult.MATCHED -> return true
                LogFoxNative.MatchResult.NO_MATCH -> return false
                LogFoxNative.MatchResult.BUDGET_EXCEEDED ->
                    return regexFallback?.containsMatchIn(other) ?: other.contains(pattern ?: "")
                LogFoxNative.MatchResult.UNAVAILABLE -> {
                    if (regexFallback != null) return regexFallback.containsMatchIn(other)

                    // The only way here for an expensive pattern is that its handle was
                    // evicted from the bounded cache (or the native registry released it).
                    // Recompile once through the same cache and update the captured handle
                    // so the remaining lines of this pass do not repeat the lookup + failed JNI.
                    val fresh = if (LogFoxNative.available) filterNativeHandle(pattern ?: "") else 0L

                    if (fresh == 0L || fresh == handle) return other.contains(pattern ?: "")

                    handleRef.compareAndSet(handle, fresh)

                    return when (LogFoxNative.containsMatchIn(fresh, other)) {
                        LogFoxNative.MatchResult.MATCHED -> true
                        LogFoxNative.MatchResult.NO_MATCH -> false
                        LogFoxNative.MatchResult.BUDGET_EXCEEDED,
                        LogFoxNative.MatchResult.UNAVAILABLE,
                        -> other.contains(pattern ?: "")
                    }
                }
            }
        }

        return regexFallback?.containsMatchIn(other) ?: other.contains(pattern ?: "")
    }
}

private class CompiledFilter(
    val filter: UserFilter,
    val tagMatcher: FieldMatcher,
    val contentMatcher: FieldMatcher,
) {
    fun lineSuits(
        logLine: LogLine,
        verdicts: IntArray? = null,
        offset: Int = 0,
    ) = with(filter) {
        (allowedLevels.isEmpty() || allowedLevels.contains(logLine.level)) &&
            uid.equalsOrTrueIfNull(logLine.uid) &&
            pid.equalsOrTrueIfNull(logLine.pid) &&
            tid.equalsOrTrueIfNull(logLine.tid) &&
            packageName.equalsOrTrueIfNull(logLine.packageName ?: "") &&
            tagMatcher.matches(
                logLine.tag,
                verdictAt(verdicts, offset, tagMatcher.batchIndex),
            ) &&
            contentMatcher.matches(
                logLine.content,
                verdictAt(verdicts, offset, contentMatcher.batchIndex),
            )
    }

    private fun verdictAt(verdicts: IntArray?, offset: Int, index: Int): Int =
        if (verdicts != null && index >= 0) verdicts[offset + index] else -1
}

private fun UserFilter.compile(): CompiledFilter? {
    val tagMatcher = compileMatcher(tag, tagRegex, isTag = true)
    val contentMatcher = compileMatcher(content, contentRegex, isTag = false)

    if (tagMatcher.unusable || contentMatcher.unusable) return null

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
private fun compileMatcher(pattern: String?, regex: Boolean, isTag: Boolean): FieldMatcher {
    if (pattern == null || !regex) {
        return FieldMatcher(
            isTag = isTag,
            pattern = pattern,
            regex = false,
            handle = 0L,
            fallback = null,
            expensive = false,
        )
    }

    // Native linear-time engine first: user filter regexes ran java.util.regex on every line
    // (and exponential shapes were downgraded to plain text). A compiled handle gives the same
    // match set in bounded time; 0 means unavailable / unsupported, keep the Kotlin engine.
    val expensive = isExpensiveRegex(pattern)
    val nativeHandle = filterNativeHandle(pattern)

    if (nativeHandle != 0L) {
        return FieldMatcher(
            isTag = isTag,
            pattern = pattern,
            regex = true,
            handle = nativeHandle,
            fallback = if (expensive) null else cachedRegex(pattern),
            expensive = expensive,
        )
    }

    // A nested-quantifier pattern (e.g. (a+)+, (x|xx)+) backtracks exponentially in
    // java.util.regex: one long line (a merged crash dump is tens of KB) can freeze the whole
    // list pass for minutes. Without the native engine refuse to run it as an expression and
    // search for it literally.
    if (expensive) {
        return FieldMatcher(
            isTag = isTag,
            pattern = pattern,
            regex = true,
            handle = 0L,
            fallback = null,
            expensive = true,
        )
    }

    // null means "this filter is unusable": the caller drops the whole filter instead of
    // treating a broken pattern as a match (see filterByExtendedFilters).
    return FieldMatcher(
        isTag = isTag,
        pattern = pattern,
        regex = true,
        handle = 0L,
        fallback = cachedRegex(pattern),
        expensive = false,
    )
}

/**
 * Compiled filter regex handles, bounded like the Kotlin regex cache. An evicted handle is
 * released; a matcher still holding it gets UNAVAILABLE from the bridge and falls back to its
 * Kotlin regex, so eviction can never produce a wrong answer.
 */
private const val MAX_CACHED_FILTER_HANDLES = 64

private val filterHandleCache = object : LinkedHashMap<String, Long>(MAX_CACHED_FILTER_HANDLES, 0.75f, true) {}

@Synchronized
private fun filterNativeHandle(pattern: String): Long {
    filterHandleCache[pattern]?.let { return it }

    if (!LogFoxNative.available || pattern.length > MAX_REGEX_LENGTH) return 0L

    val handle = LogFoxNative.compile(pattern, ignoreCase = false)

    if (handle == 0L) return 0L

    if (filterHandleCache.size >= MAX_CACHED_FILTER_HANDLES) {
        val iterator = filterHandleCache.entries.iterator()

        if (iterator.hasNext()) {
            val oldest = iterator.next()
            iterator.remove()
            LogFoxNative.free(oldest.value)
        }
    }

    filterHandleCache[pattern] = handle

    return handle
}

/** Longest pattern still compiled: anything longer is treated as literal text. */
private const val MAX_REGEX_LENGTH = 256

/**
 * A group that contains an unbounded quantifier (`?`, `+`, `*`, `{m,}`, `{m,n}`) or an
 * alternation (`|`) and is itself quantified (`(a+)+`, `(a?)*`, `(a{2,}){3,5}`,
 * `(x|xx)+`, `(a+)?`) is the classic exponential-backtracking shape of `java.util.regex`.
 * Character classes are skipped: `[a+]+` has only literal characters inside the class.
 *
 * Checked structurally, before the engine ever sees the pattern, so common bounded patterns
 * like `(\d{4})-(\d{2})` or `(?:android|com\.example)\.permission` stay usable.
 */
fun isExpensiveRegex(pattern: String): Boolean {
    if (pattern.length > MAX_REGEX_LENGTH) return true

    // One flag per open group: whether it already contains an unbounded quantifier or bar
    val groupRisky = java.util.ArrayDeque<Boolean>()
    var index = 0

    while (index < pattern.length) {
        when (pattern[index]) {
            '\\' -> index += 2

            '[' -> {
                // A ']' immediately after '[' or '[^' is a literal member of the class
                index++
                if (index < pattern.length && pattern[index] == '^') index++
                if (index < pattern.length && pattern[index] == ']') index++
                while (index < pattern.length && pattern[index] != ']') {
                    index += if (pattern[index] == '\\') 2 else 1
                }
                index++
            }

            '(' -> {
                groupRisky.push(false)
                index++
            }

            '|' -> {
                markGroupRisky(groupRisky)
                index++
            }

            ')' -> {
                val innerRisky = if (groupRisky.isEmpty()) false else groupRisky.pop()
                val outerQuantifier = quantifierLengthAt(pattern, index + 1, requireComma = false)

                if (innerRisky && outerQuantifier > 0) return true

                // A quantified group nested inside another group makes that group risky too
                if (!groupRisky.isEmpty() && (innerRisky || outerQuantifier > 0)) {
                    markGroupRisky(groupRisky)
                }

                index += 1 + outerQuantifier
            }

            '?', '*', '+' -> {
                markGroupRisky(groupRisky)
                index++
            }

            '{' -> {
                val length = quantifierLengthAt(pattern, index, requireComma = true)
                if (length > 0) {
                    markGroupRisky(groupRisky)
                    index += length
                } else {
                    index++
                }
            }

            else -> index++
        }
    }

    return false
}

private fun markGroupRisky(groupRisky: java.util.ArrayDeque<Boolean>) {
    if (!groupRisky.isEmpty()) {
        groupRisky.pop()
        groupRisky.push(true)
    }
}

/** Length of the quantifier at [index], or 0 when there is none. */
private fun quantifierLengthAt(pattern: String, index: Int, requireComma: Boolean): Int {
    if (index >= pattern.length) return 0

    return when (pattern[index]) {
        '?', '*', '+' -> 1
        '{' -> {
            var pos = index + 1
            while (pos < pattern.length && pattern[pos] in '0'..'9') pos++
            if (pos == index + 1) return 0

            var hasComma = false
            if (pos < pattern.length && pattern[pos] == ',') {
                hasComma = true
                pos++
                while (pos < pattern.length && pattern[pos] in '0'..'9') pos++
            }

            if (requireComma && !hasComma) return 0
            if (pos < pattern.length && pattern[pos] == '}') pos - index + 1 else 0
        }
        else -> 0
    }
}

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
