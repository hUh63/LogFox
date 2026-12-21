package com.f0x1d.logfox.mcp.impl.tools

import android.content.Context
import com.f0x1d.logfox.feature.logging.api.domain.GetLogsSnapshotUseCase
import com.f0x1d.logfox.mcp.api.McpTool
import com.f0x1d.logfox.mcp.api.ToolResult
import com.f0x1d.logfox.mcp.api.model.McpLogLine
import com.f0x1d.logfox.mcp.impl.intOrNull
import com.f0x1d.logfox.mcp.impl.stringOrNull
import com.f0x1d.logfox.mcp.impl.toLogQuerySpec
import com.google.gson.JsonObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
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
            "from_ms/to_ms/span_ms, since_id)."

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
            },
        )
    }

    override val outputSchema: JsonObject = objectSchema(
        "path" to prop("string"),
        "size" to prop("integer"),
        "lines" to prop("integer"),
        "scanned" to prop("integer"),
        "last_id" to prop("integer"),
        "since_id" to prop("integer"),
        "truncated" to prop("boolean"),
    )

    override suspend fun call(params: JsonObject): ToolResult = try {
        val spec = try {
            params.toLogQuerySpec()
        } catch (e: IllegalArgumentException) {
            // Unknown level / min_level / bad regex: toLogQuerySpec validates all of them now
            return ToolResult.Error(e.message ?: "Invalid filter", badRequest = true)
        }

        val count = (params.intOrNull("count") ?: DEFAULT_COUNT).coerceIn(1, MAX_COUNT)
        val sinceId = params.get("since_id")?.let { runCatching { it.asLong }.getOrNull() }
        val requestedName = params.stringOrNull("name")?.trim()?.takeIf { it.isNotEmpty() }

        val result = withContext(Dispatchers.IO) {
            val lines = getLogsSnapshotUseCase()
            // A since_id from before a clear/restart would export an empty file that looks like
            // "there was nothing to export": start at the oldest buffered line and say so
            val resolved = if (sinceId == null) 0 to false else lines.resolveSince(sinceId)
            val start = resolved.first
            val reset = resolved.second

            val dir = File(context.filesDir, EXPORT_DIR).also { it.mkdirs() }
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
            val base = requestedName
                ?.replace(UNSAFE_NAME_CHARS, "_")
                ?.trim('_')
                ?.take(60)
                ?.takeIf { it.isNotEmpty() }
                ?: "logs-$stamp"
            val file = uniqueFile(dir, "$base.log")

            val generated = SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US).format(Date())
            val builder = StringBuilder(256)

            var written = 0
            var scanned = 0
            var truncated = false
            var lastId: Long? = null

            file.bufferedWriter(Charsets.UTF_8).use { writer ->
                writer.write("# LogFox Export\n")
                writer.write("# generated: $generated\n")
                writer.write("# filter: ${spec.describe()}\n")
                writer.write("#\n")

                for (position in start until lines.size) {
                    val line = lines[position]

                    scanned++

                    if (!spec.matches(line)) continue

                    if (written >= count) {
                        truncated = true
                        break
                    }

                    builder.setLength(0)
                    McpLogLine.appendFormatted(builder, line)
                    writer.write(builder.toString())
                    writer.newLine()

                    lastId = line.id
                    written++

                    if ((written and 0xFF) == 0) {
                        currentCoroutineContext().ensureActive()

                        if (file.length() > MAX_FILE_BYTES) {
                            truncated = true
                            break
                        }
                    }
                }
            }

            ExportResult(
                path = "$EXPORT_DIR/${file.name}",
                size = file.length(),
                lines = written,
                scanned = scanned,
                lastId = lastId,
                truncated = truncated,
                reset = reset,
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
    } catch (e: Exception) {
        Timber.e(e, "MCP export_logs failed")
        ToolResult.Error("Failed to export logs: ${e.message}")
    }

    private data class ExportResult(
        val path: String,
        val size: Long,
        val lines: Int,
        val scanned: Int,
        val lastId: Long?,
        val truncated: Boolean,
        val reset: Boolean = false,
    )

    /**
     * Keeps the export directory bounded: the 10 newest files are always kept, files ranked
     * 10..20 only while they are younger than [RETAIN_WINDOW_MS], anything beyond is deleted.
     */
    private fun pruneExports(dir: File, keep: File) {
        runCatching {
            val files = dir.listFiles { file -> file.isFile && file.name.endsWith(".log") }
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

    private fun uniqueFile(dir: File, name: String): File {
        val stem = name.substringBeforeLast('.', name)
        val extension = name.substringAfterLast('.', "log")

        var candidate = File(dir, name)

        var index = 1
        while (candidate.exists() && index < MAX_NAME_ATTEMPTS) {
            candidate = File(dir, "$stem-$index.$extension")
            index++
        }

        if (candidate.exists()) {
            candidate = File(dir, "$stem-${System.nanoTime()}.$extension")
        }

        return candidate
    }

    internal companion object {
        /** Directory under `filesDir` that holds the exported logs (also served by the server). */
        const val EXPORT_DIR = "exports"

        const val DEFAULT_COUNT = 5_000
        const val MAX_COUNT = 50_000
        const val MAX_FILE_BYTES = 16L * 1024 * 1024
        const val MAX_NAME_ATTEMPTS = 1_000

        /** Newest exports that are never deleted. */
        const val ALWAYS_KEPT_EXPORTS = 10

        /** Hard cap on the number of exports that may stay on disk. */
        const val MAX_RETAINED_EXPORTS = 20

        /** Beyond [ALWAYS_KEPT_EXPORTS]: files older than this are deleted. */
        const val RETAIN_WINDOW_MS = 7L * 24 * 60 * 60 * 1000

        val UNSAFE_NAME_CHARS = Regex("[^A-Za-z0-9._-]")
    }
}
