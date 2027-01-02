package com.f0x1d.logfox.feature.logging.impl.data

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.SystemClock
import androidx.collection.LruCache
import com.f0x1d.logfox.feature.logging.api.data.LogLineParser
import com.f0x1d.logfox.feature.logging.api.model.LogLevel
import com.f0x1d.logfox.feature.logging.api.model.LogLine
import com.f0x1d.logfox.nativebridge.LogFoxNative
import dagger.hilt.android.qualifiers.ApplicationContext
import timber.log.Timber
import javax.inject.Inject

internal class LogLineParserImpl @Inject constructor(
    @ApplicationContext private val context: Context,
) : LogLineParser {

    private val logRegex = LOG_REGEX.toRegex()

    // Fallback for lines the fixed-width pattern cannot express: uid names shorter than five
    // characters ("adb", "sdcard"), pids above five digits, a missing/ragged fraction, or an
    // empty message. Group order is identical to LOG_REGEX, so the same indices apply.
    private val relaxedLogRegex = RELAXED_LOG_REGEX.toRegex()
    private val uidRegex = UID_REGEX.toRegex()
    private val uidsCache = LruCache<String, String>(CACHE_SIZE)

    /**
     * Uids that resolve to nothing, with the time the miss was recorded.
     *
     * On Android 11+ most third-party uids are not visible to the app unless they are declared,
     * so `getPackagesForUid` returns null for them - and that miss used to be retried for
     * *every log line*, i.e. a binder call plus reflection thousands of times per second for the
     * same handful of uids. A short TTL keeps a freshly installed app from staying unnamed for
     * the rest of the session.
     */
    private val missingUids = LruCache<String, Long>(CACHE_SIZE)

    override fun parse(id: Long, line: String): LogLine? {
        val trimmed = line.trim()

        if (trimmed.isEmpty()) return null

        return try {
            // Fast path for the format this app actually requests (-v uid -v epoch): one
            // linear scan instead of two regular expressions plus a groupValues list per line
            val fast = LogLineFastParser.parse(trimmed)

            if (fast != null) {
                LogLine(
                    id = id,
                    dateAndTime = fast.dateAndTime,
                    uid = fast.uid,
                    pid = fast.pid,
                    tid = fast.tid,
                    packageName = resolvePackageName(fast.uid),
                    level = fast.level,
                    tag = fast.tag,
                    content = fast.content,
                    originalContent = trimmed,
                )
            } else {
                parseWithRegex(id, trimmed)
            }
        } catch (throwable: Throwable) {
            Timber.e(throwable, "Error while parsing log line")

            null
        }
    }

    /**
     * Batch path backed by the Rust `logfox-native` parser: one JNI crossing and one UTF-16
     * copy per [NATIVE_BATCH_LINES] lines instead of a Kotlin scan + two regexes per line.
     * Strict-format lines are sliced out of the original line; anything the native parser
     * rejects falls back to [parse], so unusual formats keep working identically.
     *
     * Single-line collection deliberately keeps [parse]: a JNI round-trip for one short line
     * costs more than the Kotlin hand-written scanner (see the host benchmark in
     * `native/logfox-native/src/logline.rs`), so only multi-line blocks are offloaded.
     */
    override fun parseAll(startId: Long, lines: List<String>): List<LogLine?> {
        if (lines.isEmpty()) return emptyList()

        val result = ArrayList<LogLine?>(lines.size)
        val nativeAvailable = LogFoxNative.available

        var index = 0
        while (index < lines.size) {
            // Chunk by line count AND by total characters. The native entry point refuses a
            // buffer above MAX_UNITS (4 000 000 UTF-16 units) and the caller then parsed the
            // whole chunk in Kotlin: one 100 KB merged-dump line inside a 4096-line chunk
            // tripped that and silently cost the fast path for all 4095 innocent lines.
            val batchStart = index
            var characters = 0
            var end = index
            while (end < lines.size && end - batchStart < NATIVE_BATCH_LINES) {
                val length = lines[end].length + 1 // + the '\n' separator
                if (end > batchStart && characters + length > NATIVE_BATCH_CHARS) break
                characters += length
                end++
            }

            val block = if (nativeAvailable &&
                end - batchStart >= NATIVE_MIN_LINES &&
                characters <= NATIVE_BATCH_CHARS
            ) {
                // One pre-sized StringBuilder instead of joinToString's per-element iterator
                StringBuilder(characters).apply {
                    for (lineIndex in batchStart until end) {
                        if (lineIndex > batchStart) append('\n')
                        append(lines[lineIndex])
                    }
                }.toString()
            } else {
                null
            }
            val parsed = block?.let { LogFoxNative.parseLines(it) }

            if (parsed != null && parsed.size == end - batchStart) {
                for (offset in batchStart until end) {
                    val line = lines[offset]
                    val native = parsed[offset - batchStart]
                    // One unparsable line must drop that line, not abort the whole batch (and
                    // with it the collection flow): the single-line path already catches
                    result.add(
                        native?.let { runCatching { toLogLine(startId + offset, line, it) }.getOrNull() }
                            ?: parse(startId + offset, line),
                    )
                }
            } else {
                for (offset in batchStart until end) {
                    result.add(parse(startId + offset, lines[offset]))
                }
            }

            index = end
        }

        return result
    }

    private fun toLogLine(id: Long, line: String, native: LogFoxNative.ParsedLine): LogLine? {
        val level = NATIVE_LEVELS.getOrNull(native.level) ?: return null
        val uid = native.uid(line)

        return LogLine(
            id = id,
            dateAndTime = native.dateAndTime,
            uid = uid,
            pid = native.pid(line),
            tid = native.tid(line),
            packageName = resolvePackageName(uid),
            level = level,
            tag = native.tag(line),
            content = native.content(line),
            originalContent = line.trim(),
        )
    }

    /**
     * Fallback for formats [LogLineFastParser] does not recognise (older threadtime output,
     * ragged lines). Unchanged semantics: a line that cannot be parsed returns null, because
     * logging it would feed the collector with its own output.
     */
    private fun parseWithRegex(id: Long, trimmed: String): LogLine? {
        val matchResult = logRegex.find(trimmed) ?: relaxedLogRegex.find(trimmed) ?: return null

        val groups = matchResult.groupValues

        val uid = groups[UID_GROUP].trim()

        return LogLine(
            id = id,
            dateAndTime = parseTime(groups[TIME_GROUP]),
            uid = uid,
            pid = groups[PID_GROUP].trim(),
            tid = groups[TID_GROUP].trim(),
            packageName = resolvePackageName(uid),
            level = parseLevel(groups[LEVEL_GROUP]),
            tag = groups[TAG_GROUP].trim(),
            content = groups[CONTENT_GROUP],
            originalContent = groups[ORIGINAL_CONTENT_GROUP],
        )
    }

    private fun resolvePackageName(uid: String): String? {
        uidsCache[uid]?.let { return it }

        val now = SystemClock.elapsedRealtime()

        if (isRecentlyMissing(uid, now)) return null

        val integerUid = resolveIntegerUid(uid)

        if (integerUid == null) {
            missingUids.put(uid, now)

            return null
        }

        return runCatching {
            val packageManager = context.packageManager

            // Multiple packages can share a single Linux uid (android:sharedUserId),
            // e.g. dozens of system apps under "android.uid.system". Picking the first
            // one made logs look like they come from a random sibling package, so
            // prefer the shared user id which is the only meaningful name for a group
            // (F0x1d/LogFox#239)
            val packageName = packageManager
                .getPackagesForUid(integerUid)
                ?.firstOrNull()

            if (packageName == null) {
                missingUids.put(uid, now)

                return@runCatching null
            }

            (sharedUserId(packageManager, packageName) ?: packageName)
                .also { resolved ->
                    uidsCache.put(uid, resolved)
                    missingUids.remove(uid)
                }
        }.getOrNull()
    }

    private fun isRecentlyMissing(uid: String, now: Long): Boolean {
        val missedAt = missingUids[uid] ?: return false

        if (now - missedAt < MISSING_UID_TTL_MS) return true

        missingUids.remove(uid)

        return false
    }

    /**
     * sharedUserId is deprecated and gone from the SDK starting with API 36, so it has
     * to be read reflectively to keep working on devices that still have it
     */
    private fun sharedUserId(packageManager: PackageManager, packageName: String): String? =
        runCatching {
            val applicationInfo = packageManager.getApplicationInfo(packageName, 0)

            ApplicationInfo::class.java
                .getField("sharedUserId")
                .get(applicationInfo) as? String
        }.getOrNull()?.takeIf { it.isNotEmpty() }

    private fun resolveIntegerUid(uid: String): Int? {
        uid.toIntOrNull()?.let { return it }

        WELL_KNOWN_UIDS[uid]?.let { return it }

        // toIntOrNull: a malformed u<digits>_a<digits> with a huge number threw
        // NumberFormatException out of the batch parse and stopped log collection
        return uidRegex.find(uid)?.let { matchResult ->
            val userId = matchResult.groupValues[1].toIntOrNull() ?: return@let null
            val appId = matchResult.groupValues[2].toIntOrNull() ?: return@let null

            if (userId > Int.MAX_VALUE / USER_UID_MULTIPLIER) return@let null

            USER_UID_MULTIPLIER * userId + APP_UID_OFFSET + appId
        }
    }

    private fun parseTime(timeString: String): Long {
        val cleanTime = timeString.trim()
        val dotIndex = cleanTime.indexOf('.')

        // No fractional part at all used to make take(-1) return "" and toLong() throw,
        // dropping the whole line
        if (dotIndex < 0) {
            return cleanTime.toLong() * 1000
        }

        val seconds = cleanTime.take(dotIndex).toLong()

        // ".05" is 50 ms, not 5 ms: pad the fraction to milliseconds before parsing
        val milliseconds = cleanTime.substring(dotIndex + 1)
            .padEnd(3, '0')
            .take(3)
            .toLong()

        return seconds * 1000 + milliseconds
    }

    private fun parseLevel(level: String): LogLevel = when (level) {
        "V" -> LogLevel.VERBOSE
        "D" -> LogLevel.DEBUG
        "I" -> LogLevel.INFO
        "W" -> LogLevel.WARNING
        "E" -> LogLevel.ERROR
        "F" -> LogLevel.FATAL
        "S" -> LogLevel.SILENT

        // `A` (ASSERT, Log.wtf / native __android_log_assert) has no enum entry.
        // Throwing here made the whole line null and discarded it together with its crash
        // context; treat it as the highest severity instead
        else -> LogLevel.FATAL
    }

    private companion object {
        /** Rust batch size: amortises JNI without a huge temporary joined string. */
        const val NATIVE_BATCH_LINES = 4096

        /**
         * Character budget of one native chunk, below the crate's MAX_UNITS (4 000 000): the
         * entry point answers "not available" above it and the whole chunk fell back to Kotlin.
         */
        const val NATIVE_BATCH_CHARS = 3_500_000
        /** Below this many lines the Kotlin scanner is cheaper than one JNI crossing. */
        const val NATIVE_MIN_LINES = 16
        /** Index into this array is the level number returned by the Rust bridge. */
        val NATIVE_LEVELS: Array<LogLevel> = LogLevel.entries.toTypedArray()

        // Format: time, uid, pid, tid, level, tag, message
        const val LOG_REGEX = "(.{14}) (.{5,}?) (.{1,5}) (.{1,5}) (.) (.+?): (.+)"

        // Anchored, whitespace-tolerant variant used only when LOG_REGEX does not match
        const val RELAXED_LOG_REGEX =
            "^(\\d{10}(?:\\.\\d{1,9})?) +(\\S{1,32}) +(\\d{1,10}) +(\\d{1,10}) +([VDIWEFAS]) +(.+?): ?(.*)$"
        // Anchored and digit-only: the old lazy "u(.+?).*a(.+)" split "u10_a5" as user 1 /
        // app 0_a..5 (greedy ".*a" skipped through "a"), resolving a wrong uid (wrong package or
        // none) for every secondary user / work profile on the device
        const val UID_REGEX = "^u(\\d+)_a(\\d+)$"

        const val CACHE_SIZE = 200

        /** How long a "this uid has no package name" answer is trusted before retrying. */
        const val MISSING_UID_TTL_MS = 60_000L
        const val USER_UID_MULTIPLIER = 100_000
        const val APP_UID_OFFSET = 10_000

        // Group indices
        const val ORIGINAL_CONTENT_GROUP = 0
        const val TIME_GROUP = 1
        const val UID_GROUP = 2
        const val PID_GROUP = 3
        const val TID_GROUP = 4
        const val LEVEL_GROUP = 5
        const val TAG_GROUP = 6
        const val CONTENT_GROUP = 7
    }
}
