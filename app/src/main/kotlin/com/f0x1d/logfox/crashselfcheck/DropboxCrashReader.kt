package com.f0x1d.logfox.crashselfcheck

import com.f0x1d.logfox.feature.terminals.api.domain.GetSelectedTerminalUseCase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import javax.inject.Singleton

/** One entry of the system dropbox crash log, as read through a terminal. */
data class DropboxCrashEntry(
    /** The dropbox tag the entry was read from: `data_app_crash`, `data_app_anr`, ... */
    val kind: String,
    val timestamp: String,
    val process: String?,
    val packageName: String?,
    /** First lines of the body (the exception and the top of the stack), capped. */
    val summary: String,
    /**
     * The entry text itself (header lines, exception, stack trace), capped at
     * [DropboxCrashParser.MAX_BODY_CHARS]. [summary] is what the screen shows; the body is
     * what is imported as the crash's log, where a readable stack trace is the whole point.
     */
    val body: String = "",
)

/** Result of [DropboxCrashReader.read]. */
sealed interface DropboxReadResult {
    data class Success(
        val entries: List<DropboxCrashEntry>,
        /** At least one tag printed more than [DropboxCrashReader.MAX_OUTPUT_CHARS] characters. */
        val truncated: Boolean = false,
        /** Tags that failed; the others were still read. */
        val failures: List<String> = emptyList(),
    ) : DropboxReadResult

    data class Failure(val message: String) : DropboxReadResult
}

/**
 * Reads the crash entries the *system* keeps in its dropbox (`dumpsys dropbox`), not the ones
 * LogFox detected from logcat.
 *
 * Why it is worth reading: an app that crashed while LogFox was not collecting (before the
 * service was started, during a reboot, while the buffer was being cleared) never shows up in
 * the crash list, yet Android kept the crash text for days in its own dropbox. The reader
 * therefore answers "what did this device crash on while I was not looking", which no other
 * screen of the app can.
 *
 * It is deliberately **read-only**: nothing here writes to the crash database.
 * [DropboxCrashImporter] is what turns these entries into crash rows, through the normal crash
 * pipeline; keeping the two apart means reading the dropbox (which can fail, needs a terminal
 * and prints a lot) never has a side effect on the crash list.
 *
 * The command runs through the terminal the user already picked (`Root` / `Shizuku` / `ADB`),
 * exactly like the crash dumps do, so it needs no permission of its own.
 */
@Singleton
class DropboxCrashReader @Inject constructor(
    private val getSelectedTerminalUseCase: GetSelectedTerminalUseCase,
) {

    companion object {
        const val TAG_DATA_APP_CRASH = "data_app_crash"
        const val TAG_DATA_APP_ANR = "data_app_anr"
        const val TAG_SYSTEM_APP_CRASH = "system_app_crash"
        const val TAG_NATIVE_CRASH = "native_crash"

        val DEFAULT_KINDS = listOf(
            TAG_DATA_APP_CRASH,
            TAG_DATA_APP_ANR,
            TAG_SYSTEM_APP_CRASH,
            TAG_NATIVE_CRASH,
        )

        /**
         * `dumpsys dropbox --print <tag>` can print an entry of a few hundred kilobytes. The
         * output is capped before it is parsed: the rest is only stack trace nobody reads here,
         * and holding it would be a multi-megabyte string in a UI-thread-adjacent object.
         */
        const val MAX_OUTPUT_CHARS = 512 * 1024

        /** Per tag. A dead terminal (an ADB link that went away mid-command) answers never. */
        const val READ_TIMEOUT_MS = 20_000L

        /** A device can hold hundreds of entries; the screen is for reading one of them. */
        const val MAX_ENTRIES = 30
    }

    suspend fun read(kinds: List<String> = DEFAULT_KINDS): DropboxReadResult {
        val terminal = getSelectedTerminalUseCase()

        val entries = ArrayList<DropboxCrashEntry>()
        val failures = ArrayList<String>(2)
        var truncated = false

        for (kind in kinds) {
            val result = try {
                withTimeoutOrNull(READ_TIMEOUT_MS) {
                    terminal.executeNow("dumpsys", "dropbox", "--print", kind)
                }
            } catch (throwable: Throwable) {
                if (throwable is CancellationException) throw throwable

                failures.add("$kind: ${throwable.message ?: throwable.javaClass.simpleName}")
                continue
            }

            if (result == null) {
                failures.add("$kind: timed out")
                continue
            }

            if (!result.isSuccessful && result.output.isBlank()) {
                failures.add(
                    "$kind: " + result.errorOutput.trim().ifEmpty { "exit code ${result.exitCode}" },
                )
                continue
            }

            if (result.output.length > MAX_OUTPUT_CHARS) truncated = true

            entries.addAll(DropboxCrashParser.parse(kind, result.output.take(MAX_OUTPUT_CHARS)))
        }

        if (entries.isEmpty() && failures.isNotEmpty()) {
            return DropboxReadResult.Failure(failures.joinToString("; "))
        }

        return DropboxReadResult.Success(
            entries = entries.take(MAX_ENTRIES),
            truncated = truncated,
            failures = failures,
        )
    }
}

/**
 * `dumpsys dropbox --print <tag>` output parser.
 *
 * The format is one header line per entry followed by the entry text:
 *
 * ```
 * 2024-06-01 12:34:56 data_app_crash (text, 2543 bytes)
 * Process: com.example.app
 * PID: 1234
 * Package: com.example.app v1 (1.0)
 * java.lang.RuntimeException: boom
 *   at com.example.app.Main.onCreate(Main.kt:12)
 * ```
 *
 * Everything else in between (flags, build fingerprint, uptime) is skipped on purpose: the entry
 * is shown to a human deciding "was this the crash I was looking for", and the exception head
 * answers that better than the full dump. Pure function, no Android dependency.
 */
object DropboxCrashParser {

    private const val MAX_SUMMARY_LINES = 3
    private const val MAX_SUMMARY_CHARS = 400
    private const val MAX_PACKAGE_CHARS = 120

    /**
     * Cap of the imported crash text. A dropbox entry can be a few hundred kilobytes of build
     * fingerprint and repeated frames; the crash log stored in the database is meant to be read
     * (details screen, diagnosis), and 8 000 characters hold a full stack trace.
     */
    const val MAX_BODY_CHARS = 8_000

    /** `2024-06-01 12:34:56 tag (type, size bytes)` - only the prefix is required. */
    private val headerRegex = Regex("""^(\d{4}-\d{2}-\d{2})[ T](\d{2}:\d{2}:\d{2})\s+(\S+)""")

    /** Lines the dropbox adds around the crash that are not part of the crash itself. */
    private val boilerplatePrefixes = listOf(
        "Process: ",
        "PID: ",
        "Package: ",
        "Flags: ",
        "Build: ",
        "Uptime: ",
        "Load: ",
        "CPU usage",
        "Drop box contents",
        "Dropped:",
        "---",
        "***",
    )

    fun parse(kind: String, output: String): List<DropboxCrashEntry> {
        val entries = ArrayList<DropboxCrashEntry>(2)

        var timestamp: String? = null
        var process: String? = null
        var packageName: String? = null
        val summary = StringBuilder()
        val body = StringBuilder()
        var summaryLines = 0

        fun flush() {
            val currentTimestamp = timestamp ?: return

            entries.add(
                DropboxCrashEntry(
                    kind = kind,
                    timestamp = currentTimestamp,
                    process = process,
                    packageName = packageName,
                    summary = summary.toString().trim(),
                    body = body.toString().trim(),
                ),
            )

            timestamp = null
            process = null
            packageName = null
            summary.setLength(0)
            body.setLength(0)
            summaryLines = 0
        }

        for (rawLine in output.lineSequence()) {
            val line = rawLine.trimEnd()

            val header = headerRegex.find(line)

            if (header != null) {
                flush()

                timestamp = (header.groupValues[1] + " " + header.groupValues[2]).trim()

                continue
            }

            // Before the first header there is only the "Drop box contents: N entries" line
            if (timestamp == null) continue

            if (body.length < MAX_BODY_CHARS) body.append(line).append('\n')

            // `trimEnd()` above means an empty value reads as "Process:" - match the prefix
            // without the trailing space so it does not fall through to the summary
            if (line.startsWith("Process:")) {
                process = line.removePrefix("Process:").trim().take(MAX_PACKAGE_CHARS)
                continue
            }

            if (line.startsWith("Package:")) {
                packageName = line
                    .removePrefix("Package:")
                    .trim()
                    .substringBefore(' ')
                    .take(MAX_PACKAGE_CHARS)
                continue
            }

            if (summaryLines >= MAX_SUMMARY_LINES) continue

            val trimmed = line.trim()

            if (trimmed.isEmpty()) continue
            if (boilerplatePrefixes.any { trimmed.startsWith(it) }) continue

            if (summary.isNotEmpty()) summary.append(" | ")
            summary.append(trimmed)

            summaryLines++
        }

        flush()

        return entries.map { entry ->
            if (entry.summary.length > MAX_SUMMARY_CHARS) {
                entry.copy(summary = entry.summary.take(MAX_SUMMARY_CHARS) + "…")
            } else {
                entry
            }
        }
    }
}
