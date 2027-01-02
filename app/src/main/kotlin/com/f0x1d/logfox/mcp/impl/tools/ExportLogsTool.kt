package com.f0x1d.logfox.mcp.impl.tools

import android.content.Context
import com.f0x1d.logfox.feature.crashes.api.diagnosis.DeviceSnapshot
import com.f0x1d.logfox.feature.logging.api.domain.GetLogsSnapshotUseCase
import com.f0x1d.logfox.feature.logging.api.export.ExportLogsCsv
import com.f0x1d.logfox.feature.logging.api.export.ExportLogsJson
import com.f0x1d.logfox.feature.logging.api.export.ExportLogsMeta
import com.f0x1d.logfox.feature.logging.api.model.ExportLogsFormat
import com.f0x1d.logfox.feature.logging.api.model.LogLine
import com.f0x1d.logfox.mcp.api.McpTool
import com.f0x1d.logfox.mcp.api.ToolResult
import com.f0x1d.logfox.mcp.api.model.McpLogLine
import com.f0x1d.logfox.mcp.impl.LogQuerySpec
import com.f0x1d.logfox.mcp.impl.booleanOrNull
import com.f0x1d.logfox.mcp.impl.intOrNull
import com.f0x1d.logfox.mcp.impl.strictLongOrNull
import com.f0x1d.logfox.mcp.impl.lowerBound
import com.f0x1d.logfox.mcp.impl.stringOrNull
import com.f0x1d.logfox.mcp.impl.addSourceFilterSchema
import com.f0x1d.logfox.mcp.impl.toLogQuerySpec
import com.f0x1d.logfox.mcp.impl.upperBound
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.BufferedWriter
import java.io.File
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * `export_logs` tool: writes the filtered logs to a file under `files/exports/` and answers
 * with a tiny summary instead of shipping megabytes of text through the model context.
 *
 * The agent can later read the file with `get_stored_logs(path="exports/<name>")` or hand the
 * path to the user. Everything runs on the IO dispatcher and checks for cancellation every
 * 256 lines, so cancelling the request stops the export.
 */
class ExportLogsTool(
    private val context: Context,
    private val getLogsSnapshotUseCase: GetLogsSnapshotUseCase,
) : McpTool {

    override val name: String = "export_logs"

    override val description: String =
        "Export the (filtered) log buffer to a file under files/exports/ and return its path, " +
            "size and line count. Use this instead of read_logs for large results: the answer " +
            "stays small and the file can be read later with get_stored_logs(path=...). " +
            "Accepts the same filters as log_stats (level, min_level, tag, contains, regex, " +
            "from_ms/to_ms/span_ms, since_id). format picks the file shape: txt (default, the " +
            "formatted log lines), csv (one row per line: dateAndTime,uid,pid,tid,level,tag," +
            "packageName,content) or json (one JSON object per line with a meta header); " +
            "include_device_info=true adds the permission-free device snapshot to the header."

    override val inputSchema: JsonObject = JsonObject().apply {
        addProperty("type", "object")

        add(
            "properties",
            JsonObject().apply {
                add(
                    "count",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty("description", "Maximum number of lines to write (default $DEFAULT_COUNT, max $MAX_COUNT)")
                        addProperty("default", DEFAULT_COUNT)
                    },
                )
                add(
                    "name",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty(
                            "description",
                            "Optional base file name (letters, digits, . _ -). Default: logs-<timestamp>",
                        )
                    },
                )
                add(
                    "level",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty("description", "Only lines with this exact level (V, D, I, W, E, F, S)")
                    },
                )
                add(
                    "min_level",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty("description", "Only lines at or above this level (e.g. E = errors and fatal)")
                    },
                )
                add(
                    "tag",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty("description", "Only lines whose tag contains this text (case-insensitive)")
                    },
                )
                add(
                    "contains",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty("description", "Only lines whose message contains this text (case-insensitive)")
                    },
                )
                add(
                    "regex",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty("description", "Only lines whose message matches this regular expression")
                    },
                )
                add(
                    "since_id",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty("description", "Only export lines with an id greater than this")
                    },
                )
                add(
                    "from_ms",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty("description", "Only lines with timestamp >= this epoch-millisecond value")
                    },
                )
                add(
                    "to_ms",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty("description", "Only lines with timestamp <= this epoch-millisecond value")
                    },
                )
                add(
                    "span_ms",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty("description", "Only lines from the last N milliseconds (e.g. 60000 = last minute)")
                    },
                )
                add(
                    "format",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty(
                            "description",
                            "txt (default, formatted lines in <name>.log) | csv (RFC 4180, one row " +
                                "per line in <name>.csv) | json (meta + one object per line in " +
                                "<name>.json)",
                        )
                        add(
                            "enum",
                            JsonArray().apply {
                                add("txt")
                                add("csv")
                                add("json")
                            },
                        )
                        addProperty("default", "txt")
                    },
                )
                add(
                    "include_device_info",
                    JsonObject().apply {
                        addProperty("type", "boolean")
                        addProperty(
                            "description",
                            "Add the permission-free device snapshot (Build.*, memory, storage, " +
                                "battery, ...) to the file header. Ignored by callers that do " +
                                "not ask for it, so the file is byte-identical to before",
                        )
                        addProperty("default", false)
                    },
                )
            },
        )

        addSourceFilterSchema()
    }

    override val outputSchema: JsonObject = objectSchema(
        "path" to prop("string"),
        "size" to prop("integer"),
        "lines" to prop("integer"),
        "scanned" to prop("integer"),
        "last_id" to prop("integer"),
        "since_id" to prop("integer"),
        "truncated" to prop("boolean"),
        "format" to prop("string"),
        "device_info" to prop("boolean"),
    )

    override suspend fun call(params: JsonObject): ToolResult = try {
        val spec = try {
            params.toLogQuerySpec()
        } catch (e: IllegalArgumentException) {
            // Unknown level / min_level / bad regex: toLogQuerySpec validates all of them now
            return ToolResult.Error(e.message ?: "Invalid filter", badRequest = true)
        }

        val count = (params.intOrNull("count") ?: DEFAULT_COUNT).coerceIn(1, MAX_COUNT)
        val sinceId = params.strictLongOrNull("since_id")
        val requestedName = params.stringOrNull("name")?.trim()?.takeIf { it.isNotEmpty() }

        // The file shape the app itself exports (feature/logging/api writers): a file downloaded
        // from /exports/<name> then opens in the same tools a user's own export does
        val format = when (
            val text = params.stringOrNull("format")?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
        ) {
            null, "txt", "text", "log" -> ExportLogsFormat.TXT
            "csv" -> ExportLogsFormat.CSV
            "json" -> ExportLogsFormat.JSON
            else -> return ToolResult.Error("Unknown format '$text' (use txt, csv or json)", badRequest = true)
        }
        val includeDeviceInfo = params.booleanOrNull("include_device_info", false)

        val result = withContext(Dispatchers.IO) {
            val lines = getLogsSnapshotUseCase()
            // A since_id from before a clear/restart would export an empty file that looks like
            // "there was nothing to export": start at the oldest buffered line and say so
            val resolved = if (sinceId == null) 0 to false else lines.resolveSince(sinceId)
            val start = resolved.first
            val reset = resolved.second

            val dir = File(context.filesDir, EXPORT_DIR).also { it.mkdirs() }
            val stamp = FILE_STAMP_FORMAT.get()!!.format(Date())
            val base = requestedName
                ?.replace(UNSAFE_NAME_CHARS, "_")
                ?.trim('_')
                ?.take(60)
                ?.takeIf { it.isNotEmpty() }
                ?: "logs-$stamp"

            // txt keeps `.log` (the name every existing consumer and the /exports whitelist
            // knows); csv/json advertise their real content in the extension
            val extension = if (format == ExportLogsFormat.TXT) "log" else format.extension
            val file = uniqueFile(dir, "$base.$extension")

            val generated = ExportLogsMeta.formatGenerated(System.currentTimeMillis())

            // Collected here because DeviceSnapshot reads /proc/version: this block already runs
            // on the IO dispatcher
            val deviceInfo = if (includeDeviceInfo) deviceInfoRows() else emptyList()

            val outcome = file.bufferedWriter(Charsets.UTF_8).use { writer ->
                when (format) {
                    ExportLogsFormat.TXT ->
                        writeTxt(writer, file, lines, start, count, spec, generated, includeDeviceInfo, deviceInfo)

                    ExportLogsFormat.CSV ->
                        writeCsv(writer, file, lines, start, count, spec, generated, includeDeviceInfo, deviceInfo)

                    ExportLogsFormat.JSON ->
                        writeJson(writer, file, lines, start, count, spec, generated, includeDeviceInfo, deviceInfo)
                }
            }

            ExportResult(
                path = "$EXPORT_DIR/${file.name}",
                size = file.length(),
                lines = outcome.written,
                scanned = outcome.scanned,
                lastId = outcome.lastId,
                truncated = outcome.truncated,
                reset = reset,
                format = format,
                deviceInfo = includeDeviceInfo,
            ).also {
                // Exports used to accumulate forever (16 MB each): keep the 10 newest, plus the
                // rest of the last 7 days up to 20 files
                pruneExports(dir, keep = file)
            }
        }

        Timber.d("MCP export_logs: ${result.path} lines=${result.lines} size=${result.size}")

        val structured = JsonObject().apply {
            addProperty("path", result.path)
            // The file is served by the MCP HTTP server, so a client can download it without
            // shell access to the app's private storage
            addProperty("url", "/exports/${result.path.substringAfterLast('/')}")
            addProperty("format", result.format.name.lowercase(Locale.ROOT))
            if (result.deviceInfo) addProperty("device_info", true)
            addProperty("size", result.size)
            addProperty("lines", result.lines)
            addProperty("scanned", result.scanned)
            addProperty("truncated", result.truncated)
            if (result.reset) addProperty("reset", true)
            result.lastId?.let { addProperty("last_id", it) }
            sinceId?.let { addProperty("since_id", it) }
        }

        val text = buildString {
            append("Exported ").append(result.lines).append(" line(s) (")
            append(result.size).append(" bytes) to ").append(result.path)
            append(" [url: /exports/").append(result.path.substringAfterLast('/')).append(']')
            append(" [format: ").append(result.format.name.lowercase(Locale.ROOT)).append(']')
            if (result.reset) {
                append(" [since_id was stale: the log buffer was cleared or restarted, so the ")
                append("current buffer was exported instead]")
            }
            if (result.truncated) {
                append(" [truncated: narrow the filter or use since_id to continue]")
            }
        }

        ToolResult.text(text, structured)
    } catch (e: CancellationException) {
        throw e
    } catch (e: IllegalArgumentException) {
        ToolResult.Error(e.message ?: "Invalid filter", badRequest = true)
    } catch (e: Exception) {
        Timber.e(e, "MCP export_logs failed")
        ToolResult.Error("Failed to export logs: ${e.message}")
    }

    /** What one write pass produced: how much was written and how much had to be looked at. */
    private class WriteOutcome(
        val written: Int,
        val scanned: Int,
        val truncated: Boolean,
        val lastId: Long?,
    )

    /**
     * `.log`: the historical format, byte for byte - the `#` metadata header plus the formatted
     * lines (`McpLogLine.appendFormatted`). `include_device_info` only adds `# device:` rows to
     * the header, so a caller that does not ask for them gets exactly the file it always got.
     */
    private suspend fun writeTxt(
        writer: BufferedWriter,
        file: File,
        lines: List<LogLine>,
        start: Int,
        count: Int,
        spec: LogQuerySpec,
        generated: String,
        includeDeviceInfo: Boolean,
        deviceInfo: List<Pair<String, String>>,
    ): WriteOutcome {
        // Written exactly as before (LF, one write per line): the txt file keeps the byte shape
        // existing consumers parse
        writer.write("# LogFox Export\n")
        writer.write("# generated: $generated\n")
        writer.write("# filter: ${spec.describe()}\n")

        if (includeDeviceInfo) {
            deviceInfo.forEach { (key, value) ->
                writer.write("# device: $key = ${value.replace('\n', ' ')}\n")
            }
        }

        writer.write("#\n")

        return writeRecords(writer, file, lines, start, count, spec) { builder, line ->
            McpLogLine.appendFormatted(builder, line)
        }
    }

    /** RFC 4180 CSV with the `#` metadata block the app's own CSV export writes. */
    private suspend fun writeCsv(
        writer: BufferedWriter,
        file: File,
        lines: List<LogLine>,
        start: Int,
        count: Int,
        spec: LogQuerySpec,
        generated: String,
        includeDeviceInfo: Boolean,
        deviceInfo: List<Pair<String, String>>,
    ): WriteOutcome {
        val formatDate = isoDateFormatter()

        // Reserve a fixed-width slot for the row count instead of pre-counting with a second
        // regex pass: writeRecords below counts the rows it actually wrote (including any
        // MAX_FILE_BYTES truncation), then backfill patches that exact number into the header.
        val headerRows = ExportLogsMeta.lines(generated, 0, includeDeviceInfo, deviceInfo)
            .map { withCountPlaceholder(it, "# lines: ") }
        val slotOffset = writeHeaderWithCount(writer, headerRows, "# lines: ")

        writer.write(ExportLogsCsv.HEADER)
        writer.newLine()

        val outcome = writeRecords(writer, file, lines, start, count, spec) { builder, line ->
            builder.append(ExportLogsCsv.line(line, formatDate))
        }

        writer.flush()
        backfillCount(file, slotOffset, outcome.written)

        return outcome
    }

    /** The app's JSON export: a `meta` object then one record per line, comma-separated. */
    private suspend fun writeJson(
        writer: BufferedWriter,
        file: File,
        lines: List<LogLine>,
        start: Int,
        count: Int,
        spec: LogQuerySpec,
        generated: String,
        includeDeviceInfo: Boolean,
        deviceInfo: List<Pair<String, String>>,
    ): WriteOutcome {
        val formatDate = isoDateFormatter()

        val headerRows = ExportLogsJson.header(generated, 0, includeDeviceInfo, deviceInfo)
            .map { withCountPlaceholder(it, "\"lineCount\":") }
        val slotOffset = writeHeaderWithCount(writer, headerRows, "\"lineCount\":")

        // The comma belongs to the *previous* record, so one record is always held back: the
        // first one writes nothing and the last one is written after the walk (same shape as
        // ExportLogsToUriUseCaseImpl, no trailing comma inside the array)
        var pending: String? = null

        val outcome = writeRecords(writer, file, lines, start, count, spec) { builder, line ->
            pending?.let { builder.append(it).append(',') }

            pending = ExportLogsJson.line(line, formatDate)
        }

        pending?.let { last ->
            writer.write(last)
            writer.newLine()
        }

        writer.write(ExportLogsJson.LOGS_CLOSE)
        writer.newLine()
        writer.write(ExportLogsJson.CLOSE)
        writer.newLine()

        writer.flush()
        backfillCount(file, slotOffset, outcome.written)

        return outcome
    }

    /** Replaces the numeric value right after [marker] with a fixed-width placeholder. */
    private fun withCountPlaceholder(row: String, marker: String): String {
        val markerAt = row.indexOf(marker)

        if (markerAt < 0) return row

        val valueStart = markerAt + marker.length
        var valueEnd = valueStart

        while (valueEnd < row.length && row[valueEnd] in '0'..'9') valueEnd++

        return row.substring(0, valueStart) + "0".padStart(COUNT_PLACEHOLDER_DIGITS, ' ') +
            row.substring(valueEnd)
    }

    /**
     * Writes [rows] with LF endings and returns the byte offset of the fixed-width count slot
     * after [countMarker], so [backfillCount] can patch it in place with RandomAccessFile.
     */
    private fun writeHeaderWithCount(writer: BufferedWriter, rows: List<String>, countMarker: String): Long {
        var offset = 0L
        var slotOffset = -1L

        for (row in rows) {
            val markerAt = row.indexOf(countMarker)

            if (markerAt >= 0 && slotOffset < 0) {
                slotOffset = offset + row.substring(0, markerAt + countMarker.length)
                    .toByteArray(Charsets.UTF_8).size.toLong()
            }

            val bytes = row.toByteArray(Charsets.UTF_8)
            writer.write(row)
            writer.write("\n")
            offset += bytes.size + 1
        }

        check(slotOffset >= 0) { "missing count marker $countMarker in export header" }

        return slotOffset
    }

    /** Patches the reserved header slot with the number of rows actually written. */
    private fun backfillCount(file: File, slotOffset: Long, written: Int) {
        val digits = written.toString().padStart(COUNT_PLACEHOLDER_DIGITS, ' ')

        check(digits.length <= COUNT_PLACEHOLDER_DIGITS) { "export row count exceeds header slot" }

        RandomAccessFile(file, "rw").use { randomAccess ->
            randomAccess.seek(slotOffset)
            randomAccess.write(digits.toByteArray(Charsets.US_ASCII))
        }
    }

    /**
     * The one place that walks the buffer: filter, count, cancel-check and size-check, with the
     * text of one row produced by [formatLine] (into the shared builder, so no format allocates
     * twice). A row whose text comes out empty is not written - that is how the JSON writer
     * holds one record back without emitting a blank line.
     */
    private suspend fun writeRecords(
        writer: BufferedWriter,
        file: File,
        lines: List<LogLine>,
        start: Int,
        count: Int,
        spec: LogQuerySpec,
        formatLine: (StringBuilder, LogLine) -> Unit,
    ): WriteOutcome {
        val builder = StringBuilder(256)

        var written = 0
        var scanned = 0
        var truncated = false
        var lastId: Long? = null

        // A time range is a window in a time-ordered buffer: binary-search it instead of
        // rejecting every older line one at a time (the header backfill uses the same bounds, so
        // the rows announced in the CSV/JSON header always match the rows actually written)
        val lower = spec.lowerBound(lines, start)
        val upperExclusive = minOf(lines.size, spec.upperBound(lines))

        // Cumulative UTF-8 byte estimate updated per written row + periodic flush/stat calibration,
        // instead of a `file.length()` stat syscall every 256 rows (which also under-reported because
        // BufferedWriter had not flushed yet). The 64 KiB soft margin covers the one JSON `pending`
        // record held back by writeJson plus closing braces and header backfill; for unusually large
        // rows the margin grows with the last row size so a single huge line cannot overshoot the cap.
        val newlineBytes = System.lineSeparator().toByteArray(Charsets.UTF_8).size

        writer.flush()
        var estimatedBytes = file.length()
        var lastChunkBytes = 0L
        var lastStatAtScanned = 0

        for (position in lower until upperExclusive) {
            scanned++

            // Cancel check keyed on ITERATIONS (scanned), not `written`: a restrictive filter that
            // rejects everything must still honour cancellation promptly.
            if ((scanned and 0xFF) == 0) {
                currentCoroutineContext().ensureActive()

                if (scanned - lastStatAtScanned >= 4096) {
                    writer.flush()
                    estimatedBytes = maxOf(estimatedBytes, file.length())
                    lastStatAtScanned = scanned
                }
            }

            // Pure counter comparison every row (no syscall): catches size overflow immediately.
            // Checked BEFORE formatLine so JSON's held-back `pending` record is never skipped.
            val sizeReserve = maxOf(64L * 1024L, lastChunkBytes * 2 + 1024L)
            if (estimatedBytes + sizeReserve > MAX_FILE_BYTES) {
                truncated = true
                break
            }

            val line = lines[position]
            if (!spec.matches(line)) continue

            if (written >= count) {
                truncated = true
                break
            }

            builder.setLength(0)
            formatLine(builder, line)

            if (builder.isNotEmpty()) {
                val chunk = builder.toString()
                // Counted in place instead of chunk.toByteArray(Charsets.UTF_8).size: that
                // allocated a full byte[] per exported row only to read its length and drop it
                val chunkBytes = utf8Length(chunk) + newlineBytes
                estimatedBytes += chunkBytes
                lastChunkBytes = chunkBytes.toLong()
                writer.write(chunk)
                writer.newLine()
            }

            lastId = line.id
            written++
        }

        return WriteOutcome(written, scanned, truncated, lastId)
    }

    /**
     * UTF-8 encoded length of [text], counted without allocating the encoded bytes.
     *
     * A lone surrogate is counted as 3 bytes while the encoder would write a 1-byte
     * replacement character: over-counting keeps the file size estimate a safe upper bound.
     */
    private fun utf8Length(text: CharSequence): Int {
        var bytes = 0
        var index = 0
        val length = text.length

        while (index < length) {
            val char = text[index]

            when {
                char.code < 0x80 -> bytes += 1
                char.code < 0x800 -> bytes += 2
                char.isHighSurrogate() &&
                    index + 1 < length &&
                    text[index + 1].isLowSurrogate() -> {
                    bytes += 4
                    index++
                }
                else -> bytes += 3
            }

            index++
        }

        return bytes
    }

    /** ISO-8601 with milliseconds and offset, exactly like the app's CSV/JSON export. */
    private fun isoDateFormatter(): (Long) -> String = { time ->
        ISO_DATE_FORMAT.get()!!.format(Date(time))
    }

    /**
     * The device snapshot as `key = value` rows, or nothing at all when it cannot be collected:
     * a device block that is missing must never fail the export of the logs themselves.
     */
    @Suppress("DEPRECATION")
    private fun deviceInfoRows(): List<Pair<String, String>> {
        val appVersion = runCatching {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)

            "${info.versionName ?: "?"} (${info.versionCode})"
        }.getOrNull()

        return runCatching { DeviceSnapshot.collect(context, appVersion = appVersion).entriesAscii() }
            .getOrDefault(emptyList())
    }

    private data class ExportResult(
        val path: String,
        val size: Long,
        val lines: Int,
        val scanned: Int,
        val lastId: Long?,
        val truncated: Boolean,
        val reset: Boolean = false,
        val format: ExportLogsFormat = ExportLogsFormat.TXT,
        val deviceInfo: Boolean = false,
    )

    /**
     * Keeps the export directory bounded: the 10 newest files are always kept, files ranked
     * 10..20 only while they are younger than [RETAIN_WINDOW_MS], anything beyond is deleted.
     */
    private fun pruneExports(dir: File, keep: File) {
        runCatching {
            val files = dir.listFiles { file -> file.isFile && isExportFile(file) }
                ?.sortedByDescending { it.lastModified() }
                ?: return

            val cutoff = System.currentTimeMillis() - RETAIN_WINDOW_MS

            files.forEachIndexed { index, file ->
                if (file.absolutePath == keep.absolutePath) return@forEachIndexed

                val tooOld = file.lastModified() < cutoff
                val overCap = index >= MAX_RETAINED_EXPORTS
                val beyondNewest = index >= ALWAYS_KEPT_EXPORTS && tooOld

                if (overCap || beyondNewest) runCatching { file.delete() }
            }
        }
    }

    /** An exported file this tool owns, in any of the formats it writes. */
    private fun isExportFile(file: File): Boolean {
        val name = file.name

        return EXPORT_SUFFIXES.any { suffix -> name.endsWith(suffix) }
    }

    private fun uniqueFile(dir: File, name: String): File {
        val stem = name.substringBeforeLast('.', name)
        val extension = name.substringAfterLast('.', "log")

        fun claim(candidate: File): Boolean = candidate.createNewFile()

        // Atomic creation, not exists(): MCP allows 16 concurrent tools/call, so two exports
        // in the same second used to claim the same path and truncate each other's header.
        val first = File(dir, name)

        if (claim(first)) return first

        for (index in 1 until MAX_NAME_ATTEMPTS) {
            val candidate = File(dir, "$stem-$index.$extension")

            if (claim(candidate)) return candidate
        }

        val fallback = File(dir, "$stem-${System.nanoTime()}-${(kotlin.random.Random.nextLong() and 0xFFFFFFL)}.$extension")

        if (!claim(fallback)) throw java.io.IOException("Could not create a unique export file")

        return fallback
    }

    internal companion object {
        /** Thread-local: SimpleDateFormat is expensive to build and not thread-safe. */
        val ISO_DATE_FORMAT: ThreadLocal<SimpleDateFormat> = ThreadLocal.withInitial {
            SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.US)
        }

        val FILE_STAMP_FORMAT: ThreadLocal<SimpleDateFormat> = ThreadLocal.withInitial {
            SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)
        }

        /** Directory under `filesDir` that holds the exported logs (also served by the server). */
        const val EXPORT_DIR = "exports"

        const val DEFAULT_COUNT = 5_000
        const val MAX_COUNT = 50_000
        const val MAX_FILE_BYTES = 16L * 1024 * 1024
        const val MAX_NAME_ATTEMPTS = 1_000

        /** Digits reserved for the metadata row count that is backfilled after the single pass. */
        const val COUNT_PLACEHOLDER_DIGITS = 10

        /** Newest exports that are never deleted. */
        const val ALWAYS_KEPT_EXPORTS = 10

        /** Hard cap on the number of exports that may stay on disk. */
        const val MAX_RETAINED_EXPORTS = 20

        /** Beyond [ALWAYS_KEPT_EXPORTS]: files older than this are deleted. */
        const val RETAIN_WINDOW_MS = 7L * 24 * 60 * 60 * 1000

        val UNSAFE_NAME_CHARS = Regex("[^A-Za-z0-9._-]")

        /** Every extension this tool writes; `GET /exports/<name>` serves these suffixes. */
        val EXPORT_SUFFIXES = listOf(".log", ".csv", ".json")
    }
}
