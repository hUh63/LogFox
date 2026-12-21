package com.f0x1d.logfox.mcp.impl

import com.f0x1d.logfox.feature.logging.api.model.LogLevel
import com.f0x1d.logfox.feature.logging.api.model.LogLine
import com.f0x1d.logfox.mcp.impl.regex.SafeRegex
import com.f0x1d.logfox.mcp.impl.tools.resolveSince
import com.google.gson.JsonObject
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
) {

    /** True when [matches] can reject a line for a reason other than its level. */
    val hasContentPredicate: Boolean
        get() = tag != null || contains != null || regex != null

    val isEmpty: Boolean
        get() = level == null && !hasContentPredicate && fromTime == null && toTime == null && minLevel == null

    fun matches(line: LogLine): Boolean {
        if (level != null && line.level != level) return false
        if (minLevel != null && line.level.severity() < minLevel.severity()) return false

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

    /** Human-readable form for the first line of a tool result. */
    fun describe(): String {
        if (isEmpty) return "all lines"

        val parts = ArrayList<String>(7)

        level?.let { parts.add("level=${it.letter}") }
        minLevel?.let { parts.add("min_level=${it.letter}") }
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

    val regex = pattern?.let {
        require(it.length <= MAX_REGEX_LENGTH) { "regex is limited to $MAX_REGEX_LENGTH characters" }
        // SafeRegex picks a linear engine for shapes that would make the JDK engine backtrack
        // exponentially, so no line count or line length has to be capped
        SafeRegex.compile(it, ignoreCase = true)
    }

    val fromMs = get("from_ms")?.let { runCatching { it.asLong }.getOrNull() }
        ?: get("span_ms")?.let { runCatching { it.asLong }.getOrNull() }
            ?.takeIf { it > 0 }
            ?.let { System.currentTimeMillis() - it }
    val toMs = get("to_ms")?.let { runCatching { it.asLong }.getOrNull() }

    // An unparsable level used to be dropped silently, so `level=nonsense` returned every line
    // (the caller reads that as "there are no errors"). Validating here means every tool that
    // builds a spec rejects it the same way - the check used to exist in some tools only.
    val level = parseLogLevel(stringOrNull("level")).also { parsed ->
        if (parsed == null) requireKnownLevel("level", stringOrNull("level"))
    }

    val minLevel = parseLogLevel(stringOrNull("min_level")).also { parsed ->
        if (parsed == null) requireKnownLevel("min_level", stringOrNull("min_level"))
    }

    return LogQuerySpec(
        level = level,
        tag = stringOrNull("tag")?.trim()?.takeIf { it.isNotEmpty() },
        contains = stringOrNull("contains")?.takeIf { it.isNotEmpty() },
        regex = regex,
        minLevel = minLevel,
        fromTime = fromMs,
        toTime = toMs,
    )
}

/** Throws when [text] names a level we do not know; a blank value means "not set". */
private fun requireKnownLevel(field: String, text: String?) {
    val trimmed = text?.trim()?.takeIf { it.isNotEmpty() } ?: return

    throw IllegalArgumentException("Unknown $field: $trimmed (use V/D/I/W/E/F/S or the level name)")
}

/**
 * The newest [count] lines that match [spec], in buffer order.
 *
 * Walked from the tail so the cost is O(count) for the common "give me the last few errors"
 * request instead of a full scan plus a tail slice: at 100k buffered lines that difference is a
 * couple of hundred microseconds per call.
 */
internal fun List<LogLine>.takeLastMatching(count: Int, spec: LogQuerySpec): List<LogLine> {
    if (isEmpty() || count <= 0) return emptyList()

    if (spec.isEmpty) return takeLast(count)

    val result = ArrayList<LogLine>(minOf(count, 64))

    for (index in lastIndex downTo 0) {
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
internal fun List<LogLine>.takeMatchingAfter(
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
internal fun List<LogLine>.takeMatchingFrom(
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

    val result = ArrayList<LogLine>(minOf(count, 64))

    for (position in start until size) {
        val line = this[position]

        if (!spec.matches(line)) continue

        result.add(line)

        if (result.size >= count) break
    }

    return result
}

/** How many lines are newer than [sinceId]. */
internal fun List<LogLine>.countAfter(sinceId: Long): Int {
    val start = resolveSince(sinceId).first

    return (size - start).coerceAtLeast(0)
}

private const val MAX_REGEX_LENGTH = 512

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
