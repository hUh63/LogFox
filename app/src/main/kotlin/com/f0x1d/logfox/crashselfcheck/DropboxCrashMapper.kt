package com.f0x1d.logfox.crashselfcheck

import com.f0x1d.logfox.feature.crashes.api.model.CrashType
import com.f0x1d.logfox.feature.crashes.api.model.DropboxSyncFailureReason
import java.text.ParsePosition
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * Pure translation between what the system dropbox prints and what the crash list stores.
 *
 * No Android, no coroutines, no I/O: every rule the import applies to an entry lives here so
 * it can be reasoned about (and checked) without a device. [DropboxCrashImporter] is the part
 * that talks to the terminal and the database.
 */
object DropboxCrashMapper {

    /** The shape the dropbox prints in front of every entry, in device local time. */
    private const val TIMESTAMP_PATTERN = "yyyy-MM-dd HH:mm:ss"

    /**
     * Dropbox tag -> crash type of the crash list.
     *
     * `null` means "not a crash LogFox models": a tag such as `data_app_strictmode` is stored by
     * the platform too, but forcing it into JAVA/ANR/JNI would invent a crash type the details
     * screen and the diagnosis do not know.
     */
    fun crashTypeFor(kind: String): CrashType? = when (kind.trim().lowercase(Locale.ROOT)) {
        "data_app_crash", "system_app_crash" -> CrashType.JAVA
        "data_app_anr", "system_app_anr" -> CrashType.ANR
        "native_crash", "system_app_native_crash" -> CrashType.JNI
        else -> null
    }

    /**
     * `2024-06-01 12:34:56` -> epoch milliseconds in the device timezone, or `null`.
     *
     * Strict on purpose: a lenient [SimpleDateFormat] happily turns a truncated header into
     * some time in the year 1, and a crash row with an impossible date is worse than no row.
     * A trailing fraction (`.123`) is accepted because some platforms print milliseconds; any
     * other trailing text is refused.
     */
    fun timestampToMillis(timestamp: String): Long? {
        val text = timestamp.trim()

        if (text.isEmpty()) return null

        return runCatching {
            val format = TIMESTAMP_FORMAT.get()!!

            val position = ParsePosition(0)
            val parsed = format.parse(text, position) ?: return@runCatching null

            val rest = text.substring(position.index).trim()

            if (rest.isNotEmpty() && !rest.startsWith(".")) return@runCatching null

            parsed.time
        }.getOrNull()
    }

    /**
     * Identity of one entry inside a single import run.
     *
     * Timestamp + tag + package alone is not enough: the dropbox header only has a
     * second-precision time, so two crashes of one app inside the same second (a crash loop, or
     * the same crash printed under `data_app_crash` and `system_app_crash`) would collapse into
     * one. The summary holds the exception head and the first frames, so hashing it keeps those
     * apart while still matching the same entry printed twice.
     */
    fun dedupeKey(entry: DropboxCrashEntry): String =
        entry.timestamp.trim() +
            "|" + entry.kind.trim() +
            "|" + entry.packageName.orEmpty().trim() +
            "|" + entry.summary.trim().hashCode()

    /**
     * The text stored as the crash's log.
     *
     * The body is preferred - it carries the stack trace, which is the reason to import a
     * dropbox entry at all. The fallback only kicks in for an entry whose body was cut away
     * (output truncated exactly at a header), where the summary plus the header is still
     * better than an empty crash log.
     */
    fun crashLogText(entry: DropboxCrashEntry): String {
        val body = entry.body.trim()

        if (body.isNotEmpty()) return body.take(DropboxCrashParser.MAX_BODY_CHARS)

        return buildString {
            append(entry.kind.trim()).append(' ').append(entry.timestamp.trim())

            entry.process?.trim()?.takeIf { it.isNotEmpty() }?.let {
                append('\n').append("Process: ").append(it)
            }

            entry.packageName?.trim()?.takeIf { it.isNotEmpty() }?.let {
                append('\n').append("Package: ").append(it)
            }

            val summary = entry.summary.trim()

            if (summary.isNotEmpty()) append('\n').append(summary)
        }
    }

    /**
     * Why the whole read failed, from the text the reader gave back.
     *
     * The overwhelmingly common case is the unprivileged `Default` terminal: `dumpsys dropbox`
     * answers "Permission Denial: ... requires android.permission.DUMP". Detection is textual
     * because that is all a terminal result offers - which means a false positive is possible,
     * so the caller keeps showing the original message next to the guidance.
     */
    fun failureReason(message: String): DropboxSyncFailureReason {
        val text = message.lowercase(Locale.ROOT)

        if (NO_PERMISSION_HINTS.any { text.contains(it) }) {
            return DropboxSyncFailureReason.NO_PERMISSION
        }

        if (text.contains("timed out") || text.contains("timeout")) {
            return DropboxSyncFailureReason.TIMEOUT
        }

        return DropboxSyncFailureReason.UNKNOWN
    }

    /** Thread-local: called for every dropbox entry, and SimpleDateFormat is not thread-safe. */
    private val TIMESTAMP_FORMAT: ThreadLocal<SimpleDateFormat> = ThreadLocal.withInitial {
        SimpleDateFormat(TIMESTAMP_PATTERN, Locale.US).apply {
            timeZone = TimeZone.getDefault()
            isLenient = false
        }
    }

    private val NO_PERMISSION_HINTS = listOf(
        "permission denial",
        "permission",
        "not allowed",
        "securityexception",
        "operation not permitted",
    )
}
