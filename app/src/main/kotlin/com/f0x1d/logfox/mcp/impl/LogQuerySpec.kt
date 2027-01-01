package com.f0x1d.logfox.mcp.impl

import com.f0x1d.logfox.feature.logging.api.model.LogLevel
import com.f0x1d.logfox.feature.logging.api.model.LogLine
import com.f0x1d.logfox.mcp.impl.regex.RegexBudgetExceededException
import com.f0x1d.logfox.mcp.impl.regex.SafeRegex
import com.f0x1d.logfox.nativebridge.LogFoxNative
import com.f0x1d.logfox.mcp.impl.tools.firstIndexAfterTime
import com.f0x1d.logfox.mcp.impl.tools.firstIndexAtLeastId
import com.f0x1d.logfox.mcp.impl.tools.firstIndexAtOrAfter
import com.f0x1d.logfox.mcp.impl.tools.resolveSince
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.util.Locale

/**
 * One line predicate shared by every tool that filters logs.
 *
 * `read_logs`, `search_logs`, `log_stats` and `log_timeline` each used to parse
 * `level`/`tag` on their own, with slightly different rules: one compared the letter, another the
 * name, one trimmed the tag and another did not, one ignored case and another did not. That is
 * both duplicated work per request and a source of "the same filter returns different rows
 * depending on which tool I call".
 *
 * Everything is parsed once into this immutable spec and then reduced to a single [matches] call,
 * which is also what a scanning loop wants: no allocation, no string building, no per-line parsing.
 */
internal class LogQuerySpec(
    val level: LogLevel? = null,
    val tag: String? = null,
    val contains: String? = null,
    val regex: SafeRegex? = null,
    /** Lines below this level are rejected ("errors and above" = WARNING/ERROR/FATAL). */
    val minLevel: LogLevel? = null,
    /** Lines older than this epoch-ms are rejected. */
    val fromTime: Long? = null,
    /** Lines newer than this epoch-ms are rejected. */
    val toTime: Long? = null,
    /** Only lines emitted by this exact package (a null package line never matches). */
    val packageName: String? = null,
    /** Only lines with this pid / tid / uid, compared as the text the log line carries. */
    val pid: String? = null,
    val tid: String? = null,
    val uid: String? = null,
) {

    /** True when [matches] can reject a line for a reason other than its level. */
    val hasContentPredicate: Boolean
        get() = tag != null || contains != null || regex != null ||
            packageName != null || pid != null || tid != null || uid != null

    val isEmpty: Boolean
        get() = level == null && !hasContentPredicate && fromTime == null && toTime == null && minLevel == null

    fun matches(line: LogLine): Boolean {
        if (level != null && line.level != level) return false
        if (minLevel != null && line.level.severity() < minLevel.severity()) return false

        // Source filters first: these are exact string comparisons that reject a whole buffer in
        // a few nanoseconds, while `contains`/`regex` below have to look at every character. The
        // answer is the same either way, the work is not.
        if (packageName != null && line.packageName != packageName) return false
        if (pid != null && line.pid != pid) return false
        if (tid != null && line.tid != tid) return false
        if (uid != null && line.uid != uid) return false

        // Time range: lets every filter tool answer "what happened in the last minute" without
        // the client pulling the whole buffer and filtering it itself
        if (fromTime != null && line.dateAndTime < fromTime) return false
        if (toTime != null && line.dateAndTime > toTime) return false

        // contains(ignoreCase = true) does not allocate a lower-cased copy per line, unlike
        // lowercasing the content first - which matters when scanning tens of thousands of rows
        if (tag != null && !line.tag.contains(tag, ignoreCase = true)) return false
        if (contains != null && !line.content.contains(contains, ignoreCase = true)) return false
        if (regex != null && !regex.containsMatchIn(line.content)) return false

        return true
    }

    /**
     * A copy without the regex predicate.
     *
     * Used after a native batch regex scan already selected the candidate lines: the remaining
     * cheap predicates are applied to those candidates, so the regex is not evaluated twice.
     */
    fun withoutRegex(): LogQuerySpec = LogQuerySpec(
        level = level,
        tag = tag,
        contains = contains,
        regex = null,
        minLevel = minLevel,
        fromTime = fromTime,
        toTime = toTime,
        packageName = packageName,
        pid = pid,
        tid = tid,
        uid = uid,
    )

    /** A copy without the `contains` predicate (see [withoutRegex] and [withoutBatched]). */
    fun withoutContains(): LogQuerySpec = LogQuerySpec(
        level = level,
        tag = tag,
        contains = null,
        regex = regex,
        minLevel = minLevel,
        fromTime = fromTime,
        toTime = toTime,
        packageName = packageName,
        pid = pid,
        tid = tid,
        uid = uid,
    )

    /**
     * A copy without the predicate a native batch scan already applied: `regex` when there is
     * one, otherwise `contains`. Used for the candidate rows' remaining predicates.
     */
    fun withoutBatched(): LogQuerySpec = if (regex != null) withoutRegex() else withoutContains()

    /** Human-readable form for the first line of a tool result. */
    fun describe(): String {        if (isEmpty) return "all lines"

        val parts = ArrayList<String>(11)

        level?.let { parts.add("level=${it.letter}") }
        minLevel?.let { parts.add("min_level=${it.letter}") }
        packageName?.let { parts.add("package=$it") }
        pid?.let { parts.add("pid=$it") }
        tid?.let { parts.add("tid=$it") }
        uid?.let { parts.add("uid=$it") }
        tag?.let { parts.add("tag~\"$it\"") }
        contains?.let { parts.add("contains~\"$it\"") }
        regex?.let { parts.add("regex~/${it.source}/") }
        fromTime?.let { parts.add("from=$it") }
        toTime?.let { parts.add("to=$it") }

        return parts.joinToString(", ")
    }
}

/** `V`/`VERBOSE`/`verbose` → [LogLevel.VERBOSE]; null for blank input. */
internal fun parseLogLevel(text: String?): LogLevel? {
    val trimmed = text?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val upper = trimmed.uppercase(Locale.ROOT)

    return LogLevel.entries.firstOrNull { it.letter == upper }
        ?: LogLevel.entries.firstOrNull { it.name == upper }
}

/**
 * Explicit severity rank used by `min_level`.
 *
 * `LogLevel.ordinal` looks like the same thing but is an implementation detail: reordering the
 * enum (e.g. moving SILENT next to VERBOSE) would silently invert every `min_level=W` filter and
 * return the opposite rows. The ranks are spelled out so a change to the enum cannot break a
 * filter.
 */
internal fun LogLevel.severity(): Int = when (this) {
    LogLevel.VERBOSE -> 0
    LogLevel.DEBUG -> 1
    LogLevel.INFO -> 2
    LogLevel.WARNING -> 3
    LogLevel.ERROR -> 4
    LogLevel.FATAL -> 5
    LogLevel.SILENT -> 6
}

/**
 * Reads the shared filter arguments from a tool call.
 *
 * [regex] is compiled here on purpose: an invalid pattern must fail the call with a clear message
 * instead of silently returning every line.
 */
internal fun JsonObject.toLogQuerySpec(): LogQuerySpec {
    val pattern = stringOrNull("regex")
        ?.trim()
        ?.takeIf { it.isNotEmpty() }

    val (fromMs, toMs) = parseTimeRange()
    val source = parseSourceFilters()

    return LogQuerySpec(
        // An unparsable level used to be dropped silently, so `level=nonsense` returned every line
        // (the caller reads that as "there are no errors"). Validating here means every tool that
        // builds a spec rejects it the same way - the check used to exist in some tools only.
        level = parseLevelField("level"),
        tag = stringOrNull("tag")?.trim()?.takeIf { it.isNotEmpty() },
        contains = stringOrNull("contains")?.takeIf { it.isNotEmpty() },
        regex = pattern?.let { compileRegexPattern(it) },
        minLevel = parseLevelField("min_level"),
        fromTime = fromMs,
        toTime = toMs,
        packageName = source.packageName,
        pid = source.pid,
        tid = source.tid,
        uid = source.uid,
    )
}

/**
 * One shared regex compilation for every tool.
 *
 * SafeRegex picks a linear engine for the shapes that would make the JDK engine backtrack
 * exponentially, so no line count or line length has to be capped; the pattern itself is capped
 * here because a 100 KB pattern is a request problem, not a matching one.
 */
internal fun compileRegexPattern(pattern: String): SafeRegex {
    require(pattern.length <= MAX_REGEX_LENGTH) { "regex is limited to $MAX_REGEX_LENGTH characters" }

    return SafeRegex.compile(pattern, ignoreCase = true)
}

/**
 * `level` / `min_level` from the call: accepts `V`/`VERBOSE`/`verbose` and rejects anything else
 * with a readable message instead of silently returning every line.
 */
internal fun JsonObject.parseLevelField(name: String): LogLevel? {
    val text = stringOrNull(name)

    return parseLogLevel(text).also { parsed -> if (parsed == null) requireKnownLevel(name, text) }
}

/**
 * `from_ms` / `span_ms` / `to_ms`, shared by every filtering tool.
 *
 * `span_ms` is turned into an absolute `from_ms` once, here: reading the clock in each tool made
 * two tools in the same chain disagree about the window by a few milliseconds.
 *
 * The relative bound is quantised to a bucket of at most `span_ms / 32` (and at most 1s): the
 * raw millisecond clock made `LogSnapshotScan`'s cache key change on every call, giving 0% prefix
 * hits and a full window rescan per poll. Quantising the bound itself keeps every tool in the
 * same chain on the exact same window while making the key stable for a whole bucket.
 */
internal fun JsonObject.parseTimeRange(): Pair<Long?, Long?> {
    val fromElement = get("from_ms")?.takeIf { !it.isJsonNull }
    val spanElement = get("span_ms")?.takeIf { !it.isJsonNull }
    val toElement = get("to_ms")?.takeIf { !it.isJsonNull }

    // Validate explicit span_ms even when from_ms is also supplied: an explicit non-positive
    // span_ms is a caller bug and must never be silently ignored.
    val spanMs = spanElement?.let { element ->
        val parsed = parseStrictLongField(element, "span_ms")
        if (parsed <= 0L) {
            throw IllegalArgumentException("span_ms must be positive (got $parsed)")
        }
        parsed
    }

    val fromMs = when {
        fromElement != null -> parseStrictLongField(fromElement, "from_ms")
        spanMs != null -> {
            // A relative window moves with the clock: snap its lower bound down to a stable
            // bucket so repeated polls share one LogSnapshotScan cache key. The error is at
            // most span_ms/32 (<= 3.1%, <= 1s) and applies to the window reported by every
            // tool consistently, never to explicit from_ms calls.
            val bucket = (spanMs / 32).coerceIn(1L, 1_000L)
            (System.currentTimeMillis() - spanMs) / bucket * bucket
        }
        else -> null
    }

    val toMs = toElement?.let { parseStrictLongField(it, "to_ms") }

    if (fromMs != null && toMs != null && fromMs > toMs) {
        throw IllegalArgumentException("from_ms ($fromMs) must not be greater than to_ms ($toMs)")
    }

    return fromMs to toMs
}

/**
 * Strictly parses an explicit non-null `from_ms` / `to_ms` / `span_ms` value.
 *
 * Accepts a JSON integer number or a string of integer digits (with optional sign); rejects
 * booleans, arrays, objects, floats and non-numeric strings with [IllegalArgumentException]
 * instead of silently treating a malformed filter as "no time filter".
 */
private fun parseStrictLongField(element: JsonElement, field: String): Long {
    if (!element.isJsonPrimitive || element.asJsonPrimitive.isBoolean) {
        throw IllegalArgumentException("$field must be an integer epoch-millisecond value")
    }

    val raw = try {
        element.asString
    } catch (e: Exception) {
        throw IllegalArgumentException("$field must be an integer epoch-millisecond value", e)
    }

    return raw.trim().toLongOrNull()
        ?: throw IllegalArgumentException("$field must be an integer or integer string (got '$raw')")
}

/** `package` / `pid` / `tid` / `uid` exactly as the log line carries them. */
internal class SourceFilters(
    val packageName: String?,
    val pid: String?,
    val tid: String?,
    val uid: String?,
)

/**
 * Reads the source filters.
 *
 * `stringOrNull` also accepts a JSON number, so `pid: 1234` works just as well as `"1234"` -
 * the log line stores uid/pid/tid as text but a client that has them as numbers should not have
 * to convert them.
 */
internal fun JsonObject.parseSourceFilters(): SourceFilters = SourceFilters(
    packageName = stringOrNull("package")?.trim()?.takeIf { it.isNotEmpty() },
    pid = stringOrNull("pid")?.trim()?.takeIf { it.isNotEmpty() },
    tid = stringOrNull("tid")?.trim()?.takeIf { it.isNotEmpty() },
    uid = stringOrNull("uid")?.trim()?.takeIf { it.isNotEmpty() },
)


/** Throws when [text] names a level we do not know; a blank value means "not set". */
private fun requireKnownLevel(field: String, text: String?) {
    val trimmed = text?.trim()?.takeIf { it.isNotEmpty() } ?: return

    throw IllegalArgumentException("Unknown $field: $trimmed (use V/D/I/W/E/F/S or the level name)")
}

/**
 * First index [spec] can possibly match, at or after [start].
 *
 * The buffer is in time order, so `from_ms` is a *range*, not a per-line predicate: a
 * "last 100 errors of the last minute" read used to walk every older line backwards rejecting it
 * one at a time (60k rows for a handful of results). One binary search bounds the walk.
 *
 * Returns [start] unchanged when the spec has no lower time bound, so a caller that walks the
 * buffer itself keeps the exact behaviour it had.
 */
internal fun LogQuerySpec.lowerBound(lines: List<LogLine>, start: Int): Int =
    maxOf(start, fromTime?.let { lines.firstIndexAtOrAfter(it) } ?: 0)

/** One past the last index [spec] can match (`to_ms` upper bound), or `lines.size`. */
internal fun LogQuerySpec.upperBound(lines: List<LogLine>): Int =
    toTime?.let { lines.firstIndexAfterTime(it) } ?: lines.size

/**
 * Smallest window worth a native batch scan. Below it the per-line loop touches a handful of
 * strings and building the joined text would cost more than the JNI calls it saves.
 */
internal const val BATCH_SCAN_MIN_LINES: Int = 32

/**
 * Lines joined into one native call at most. A whole 100k-line window used to be concatenated
 * into one string (plus its UTF-16 copy inside Rust): chunking bounds the native allocation and
 * keeps a single huge window from pushing the copy over the engine's size limit.
 */
internal const val BATCH_SCAN_CHUNK_LINES: Int = 4096

/**
 * Upper bound on the UTF-16 units of one joined chunk.
 *
 * The native engine refuses inputs above its own 4M-unit limit and the whole batch path then
 * falls back to one JNI call per line - silently, because the refusal looks like "batching not
 * applicable". A chunk of 4096 lines of long JSON/base64 lines crosses that limit, so the chunk
 * is cut by length as well.
 */
internal const val BATCH_SCAN_CHUNK_UNITS: Int = 2_000_000

/** End of the next chunk from [start]: bounded by line count and by joined text length. */
private fun batchChunkEnd(lines: List<LogLine>, start: Int, endExclusive: Int): Int {
    val lineCap = minOf(start + BATCH_SCAN_CHUNK_LINES, endExclusive)
    var units = 0
    var end = start

    while (end < lineCap) {
        val length = lines[end].content.length + 1

        if (end > start && units + length > BATCH_SCAN_CHUNK_UNITS) break

        units += length
        end++
    }

    return if (end == start) minOf(start + 1, endExclusive) else end
}

/**
 * Joins the `content` of `lines[start until endExclusive]` with '\n'.
 *
 * A line whose content itself contains a '\n' (a merged stack trace) cannot be told apart from
 * a separator after joining, so it contributes an empty line instead and its relative index is
 * flagged in [multiLine]. The batch scan no longer gives up on the whole window because of one
 * stack trace: the flagged lines are evaluated individually by the caller while the rest of the
 * chunk still goes through one native call.
 */
private fun joinContents(
    lines: List<LogLine>,
    start: Int,
    endExclusive: Int,
    multiLine: BooleanArray,
): String {
    val builder = StringBuilder((endExclusive - start) * 64)

    for (position in start until endExclusive) {
        val relative = position - start
        val content = lines[position].content

        if (relative > 0) builder.append('\n')

        if (content.indexOf('\n') >= 0) {
            multiLine[relative] = true
            continue
        }

        builder.append(content)
    }

    return builder.toString()
}

/**
 * Absolute ascending indices of the lines in `[start, endExclusive)` that [spec] matches,
 * evaluated through the native batch regex engine when [spec] carries a linear regex.
 *
 * The native engine scans the whole window in one JNI call (one `String` copy instead of N)
 * and the remaining predicates are then applied only to the candidate lines. A filter with only
 * `contains` (no regex) takes the same path through the native substring scanner. Returns null
 * when the batch path does not apply - no regex and no `contains`, a fast JDK pattern, the
 * native library is missing, a window smaller than [BATCH_SCAN_MIN_LINES], or a chunk that
 * hits the regex work budget - and the caller keeps its per-line loop, so behaviour is
 * identical either way. A line carrying an embedded '\n' no longer sends the whole window
 * down that loop: it is evaluated individually while the rest of its chunk is still batched.
 */
internal fun LogQuerySpec.batchMatchIndices(
    lines: List<LogLine>,
    start: Int,
    endExclusive: Int,
    limit: Int = Int.MAX_VALUE,
): IntArray? {
    val count = endExclusive - start
    if (count < BATCH_SCAN_MIN_LINES || limit <= 0) return null

    val compiled = regex

    if (compiled != null) {
        if (!compiled.supportsBatchScan) return null

        return batchIndices(lines, start, endExclusive, limit, withoutRegex(), { line ->
            matches(line)
        }) { text ->
            compiled.scanLineText(text)
        }
    }

    // `contains` without a regex: String.contains runs once per line in Kotlin; the native
    // scanner answers the whole chunk in one call with the same Java folding rule.
    val needle = contains
    if (needle.isNullOrEmpty() || !LogFoxNative.available) return null

    return batchIndices(lines, start, endExclusive, limit, withoutContains(), { line ->
        matches(line)
    }) { text ->
        LogFoxNative.scanContainsLines(text, needle, ignoreCase = true)
    }
}

/**
 * Runs `scan` over chunks of [lines] and keeps the indices that also pass [rest].
 *
 * `scan` returns the relative indices matched in the joined chunk text, throws
 * [RegexBudgetExceededException] when a line hits the regex work budget, or returns null when
 * the chunk cannot be scanned natively. Both latter cases fall back to the caller's per-line
 * loop: a budget exception from a batch scan aborted the whole request even when the per-line
 * loop would have stopped at `limit` before reaching the pathological line.
 */
private inline fun batchIndices(
    lines: List<LogLine>,
    start: Int,
    endExclusive: Int,
    limit: Int,
    rest: LogQuerySpec,
    lineFallback: (LogLine) -> Boolean,
    scan: (String) -> IntArray?,
): IntArray? {
    val capacity = minOf(endExclusive - start, limit)
    if (capacity <= 0) return IntArray(0)

    // A count_all scan used to allocate IntArray(windowSize) up front even when only a handful
    // of lines matched (400 KB per call on a 100k buffer). Start small and double on demand,
    // still stopping at `capacity`.
    var result = IntArray(minOf(capacity, 1024))
    var found = 0
    var chunkStart = start

    while (chunkStart < endExclusive && found < capacity) {
        val chunkEnd = batchChunkEnd(lines, chunkStart, endExclusive)
        val chunkSize = chunkEnd - chunkStart
        val multiLine = BooleanArray(chunkSize)
        val text = joinContents(lines, chunkStart, chunkEnd, multiLine)

        val relative = try {
            scan(text)
        } catch (budget: RegexBudgetExceededException) {
            return null
        } ?: return null

        // Mark which offsets the native scan matched, then walk the chunk once in order so a
        // flagged (multi-line) line is evaluated in place instead of splitting the result into
        // two unsorted passes
        val matched = BooleanArray(chunkSize)

        for (offset in relative) {
            if (offset in 0 until chunkSize) matched[offset] = true
        }

        for (offset in 0 until chunkSize) {
            if (found >= capacity) break

            val index = chunkStart + offset
            val passes = if (multiLine[offset]) {
                lineFallback(lines[index])
            } else {
                matched[offset]
            }

            if (!passes) continue
            if (!rest.matches(lines[index])) continue

            if (found == result.size) {
                result = result.copyOf(minOf(capacity, result.size * 2))
            }
            result[found++] = index
        }

        chunkStart = chunkEnd
    }

    return if (found == result.size) result else result.copyOf(found)
}

/**
 * The newest [count] lines that match [spec], in buffer order.
 *
 * Walked from the tail so the cost is O(count) for the common "give me the last few errors"
 * request instead of a full scan plus a tail slice: at 100k buffered lines that difference is a
 * couple of hundred microseconds per call.
 */
internal suspend fun List<LogLine>.takeLastMatching(count: Int, spec: LogQuerySpec): List<LogLine> {
    if (isEmpty() || count <= 0) return emptyList()

    if (spec.isEmpty) return takeLast(count)

    // The buffer is in time order, so `from_ms`/`to_ms` are a *range*, not a per-line predicate:
    // a "last 100 errors of the last minute" read used to walk every older line backwards one at
    // a time (60k rejected rows for a handful of results). Two binary searches bound the walk.
    val lower = spec.lowerBound(this, 0)
    val upperExclusive = spec.upperBound(this)

    if (lower >= upperExclusive) return emptyList()

    val result = ArrayList<LogLine>(minOf(count, 64))
    var visited = 0

    for (index in upperExclusive - 1 downTo lower) {
        if ((visited++ and 0x3FF) == 0) currentCoroutineContext().ensureActive()

        val line = this[index]

        if (!spec.matches(line)) continue

        result.add(line)

        if (result.size >= count) break
    }

    // Collected newest-first; restore the order the buffer (and every other tool) uses
    result.reverse()

    return result
}

/**
 * The first [count] lines newer than [sinceId] that match [spec], in buffer order.
 *
 * Delivered from the start of the unseen window on purpose: a caller that fell behind must see
 * every line it missed, in order. Returning the tail silently skipped the middle whenever more
 * than [count] lines arrived between two polls, which made polling clients lose logs.
 */
internal suspend fun List<LogLine>.takeMatchingAfter(
    sinceId: Long,
    count: Int,
    spec: LogQuerySpec,
): List<LogLine> = takeMatchingFrom(resolveSince(sinceId).first, count, spec)

/**
 * The first [count] lines from [start] that match [spec], in buffer order.
 *
 * Split out of [takeMatchingAfter] so a caller that already resolved its `since_id` cursor (and
 * knows whether it was stale) does not have to look it up twice.
 */
internal suspend fun List<LogLine>.takeMatchingFrom(
    start: Int,
    count: Int,
    spec: LogQuerySpec,
): List<LogLine> {
    if (start >= size || count <= 0) return emptyList()

    if (spec.isEmpty) {
        // From the *start* of the unseen window, exactly like the filtered branch below: taking
        // the tail skipped everything in the middle when more than `count` lines arrived between
        // two polls, and the client (which feeds `last_id` back as `since_id`) could never
        // recover the skipped lines
        return subList(start, minOf(start + count, size))
    }

    // Same range narrowing as [takeLastMatching], in the other direction: a polled read with a
    // time filter starts at the first line inside the window instead of walking the ones before
    // it one by one.
    val lower = spec.lowerBound(this, start)
    val upperExclusive = spec.upperBound(this)

    if (lower >= upperExclusive) return emptyList()

    // Forward scan over a large window: when the filter has a linear regex the native engine
    // scans every content in one JNI call, instead of one call per line. Null means "not
    // applicable" (fast JDK pattern, missing library, small window) and the loop below runs.
    val batch = spec.batchMatchIndices(this, lower, upperExclusive, limit = count)
    if (batch != null) {
        val result = ArrayList<LogLine>(batch.size)
        for (index in batch) result.add(this[index])
        return result
    }

    val result = ArrayList<LogLine>(minOf(count, 64))

    for (position in lower until upperExclusive) {
        if ((position and 0x3FF) == 0) currentCoroutineContext().ensureActive()

        val line = this[position]

        if (!spec.matches(line)) continue

        result.add(line)

        if (result.size >= count) break
    }

    return result
}

/**
 * Up to [count] matching lines strictly older than [beforeId], in buffer order.
 *
 * This is the backwards companion of [takeMatchingFrom] for `read_logs(before_id=...)`:
 * start at the binary-searched position of [beforeId] and walk back until [count] matches are
 * found, then restore chronological order. Time bounds in [spec] are checked per line by
 * [LogQuerySpec.matches], so the page never crosses the requested window.
 */
internal suspend fun List<LogLine>.takeLastMatchingBefore(
    beforeId: Long,
    count: Int,
    spec: LogQuerySpec,
): List<LogLine> {
    if (count <= 0) return emptyList()

    val endExclusive = firstIndexAtLeastId(beforeId)

    if (endExclusive <= 0) return emptyList()

    val result = ArrayList<LogLine>(minOf(count, endExclusive))
    var position = endExclusive - 1
    var inspected = 0

    while (position >= 0 && result.size < count) {
        if ((inspected++ and 0xFF) == 0) currentCoroutineContext().ensureActive()

        val line = this[position]

        if (spec.matches(line)) result.add(line)

        position--
    }

    result.reverse()

    return result
}

/** How many lines are newer than [sinceId]. */
internal fun List<LogLine>.countAfter(sinceId: Long): Int {
    val start = resolveSince(sinceId).first

    return (size - start).coerceAtLeast(0)
}

private const val MAX_REGEX_LENGTH = 512

/**
 * Escaped-UTF-8 budget for log text formatted by `read_logs` / `search_logs` before it reaches
 * [McpHttpServer]: 400 KB leaves ~112 KB under HTTP's 512 KB `MAX_CONTENT_BYTES` for the JSON-RPC
 * envelope, truncation notice and `structuredContent`, so HTTP never has to cut tool text again.
 */
internal const val LOG_TEXT_FORMAT_BUDGET_BYTES: Int = 400 * 1024

/** Adds the shared `from_ms` / `to_ms` / `span_ms` properties to a tool input schema. */
internal fun JsonObject.addTimeRangeSchema() {
    val properties = get("properties") as? JsonObject ?: return

    properties.add(
        "from_ms",
        JsonObject().apply {
            addProperty("type", "integer")
            addProperty("description", "Only lines with timestamp >= this epoch-millisecond value")
        },
    )
    properties.add(
        "to_ms",
        JsonObject().apply {
            addProperty("type", "integer")
            addProperty("description", "Only lines with timestamp <= this epoch-millisecond value")
        },
    )
    properties.add(
        "min_level",
        JsonObject().apply {
            addProperty("type", "string")
            addProperty(
                "description",
                "Only lines at or above this level: V/D/I/W/E/F (e.g. min_level=E = errors and fatal)",
            )
        },
    )
    if (!properties.has("span_ms")) properties.add(
        "span_ms",
        JsonObject().apply {
            addProperty("type", "integer")
            addProperty("description", "Only lines from the last N milliseconds (e.g. 60000 = last minute): from_ms = now - span_ms")
        },
    )
}

/**
 * Adds the shared source filters (`package` / `pid` / `tid` / `uid`) to a tool input schema.
 *
 * Every filtering tool reads them through [parseSourceFilters], so a schema that lists them and a
 * schema that does not still behave the same - the listing is what makes them discoverable
 * ("only my app's lines" is the first thing a log reader wants to narrow down).
 */
internal fun JsonObject.addSourceFilterSchema() {
    val properties = get("properties") as? JsonObject ?: return

    if (!properties.has("package")) properties.add(
        "package",
        JsonObject().apply {
            addProperty("type", "string")
            addProperty(
                "description",
                "Only lines emitted by this exact package name (as shown in the log line; " +
                    "use log_stats top_packages to find it)",
            )
        },
    )

    for ((name, what) in SOURCE_IDS) {
        if (properties.has(name)) continue

        properties.add(
            name,
            JsonObject().apply {
                // The log line carries uid/pid/tid as text, but a client that has them as a
                // number should not have to stringify them
                add(
                    "oneOf",
                    JsonArray().apply {
                        add(JsonObject().apply { addProperty("type", "integer") })
                        add(JsonObject().apply { addProperty("type", "string") })
                    },
                )
                addProperty("description", "Only lines with this $what")
            },
        )
    }
}

private val SOURCE_IDS = listOf(
    "pid" to "process id",
    "tid" to "thread id",
    "uid" to "user id",
)
