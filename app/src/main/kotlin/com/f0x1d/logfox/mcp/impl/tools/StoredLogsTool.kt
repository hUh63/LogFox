package com.f0x1d.logfox.mcp.impl.tools

import com.f0x1d.logfox.mcp.impl.booleanOrNull
import android.content.Context
import com.f0x1d.logfox.mcp.api.McpTool
import com.f0x1d.logfox.mcp.api.ToolResult
import com.f0x1d.logfox.mcp.impl.intOrNull
import com.f0x1d.logfox.mcp.impl.stringOrNull
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File

/**
 * `get_stored_logs` tool: lists or reads LogFox stored crash logs and recording logs
 * (`files/crashes`, `files/recordings`).
 *
 * Reading everything at once produced a 400 KB answer for a device with a dozen recordings,
 * most of which the caller did not need. `list_only` returns just the inventory (a few
 * hundred bytes) and `path` reads exactly one file, so a normal session costs one small
 * request instead of one huge one.
 */
class StoredLogsTool(
    private val context: Context,
) : McpTool {

    override val name: String = "get_stored_logs"

    override val description: String =
        "Inspect LogFox stored logs (crash dumps, recordings and exports under files/crashes, " +
            "files/recordings and files/exports). Call with list_only=true to get the file " +
            "inventory, then call again with path=<file> to read one file. With path, " +
            "start_line (0-based) and line_count read just that slice of a big file instead of " +
            "the whole thing; the answer carries next_start_line for paging. Without arguments " +
            "it returns everything (capped), which is rarely what you want."

    override val inputSchema: JsonObject = JsonObject().apply {
        addProperty("type", "object")

        add(
            "properties",
            JsonObject().apply {
                add(
                    "list_only",
                    JsonObject().apply {
                        addProperty("type", "boolean")
                        addProperty("description", "Only list files (path + size), do not read contents")
                    },
                )
                add(
                    "path",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty(
                            "description",
                            "Read this one file. Use the path exactly as returned by list_only " +
                                "(e.g. crashes/startup_crash_123.txt)",
                        )
                    },
                )
                add(
                    "start_line",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty(
                            "description",
                            "First line to return, 0-based (default 0). Only for path reads: a " +
                                "big log is read a slice at a time instead of in one answer",
                        )
                        addProperty("default", 0)
                    },
                )
                add(
                    "line_count",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty(
                            "description",
                            "How many lines to return from start_line (default 0 = to the end)",
                        )
                        addProperty("default", 0)
                    },
                )
                add(
                    "max_chars",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty("description", "Character budget for the returned text (default: $DEFAULT_MAX_CHARS)")
                    },
                )
            },
        )
    }

    override val outputSchema: JsonObject = objectSchema(
        "count" to prop("integer"),
        "files" to arraySchema(),
        "path" to prop("string"),
        "size" to prop("integer"),
        "truncated" to prop("boolean"),
        "start_line" to prop("integer"),
        "lines" to prop("integer"),
        "next_start_line" to prop("integer"),
    )

    override suspend fun call(params: JsonObject): ToolResult = try {
        val maxChars = (params.intOrNull("max_chars") ?: DEFAULT_MAX_CHARS).coerceIn(1_000, MAX_TOTAL_CHARS)
        val requestedPath = params.stringOrNull("path")?.takeIf { it.isNotBlank() }

        val startLine = params.intOrNull("start_line") ?: 0
        val lineCount = params.intOrNull("line_count") ?: 0

        // A negative range can never be honoured: answer with what it should have been instead
        // of silently reading from the top, which would look like the range worked
        if (startLine < 0) {
            return ToolResult.Error("start_line must be 0 or more.", badRequest = true)
        }

        if (lineCount < 0) {
            return ToolResult.Error("line_count must be 0 or more (0 = to the end of the file).", badRequest = true)
        }

        // Every branch reads files (or walks a directory tree). Doing that on the caller's
        // thread meant a server IO thread spent the whole call in blocking file I/O while it
        // was also responsible for other requests.
        withContext(Dispatchers.IO) {
            when {
                requestedPath != null -> readOne(requestedPath, maxChars, startLine, lineCount)
                params.booleanOrNull("list_only") -> listFiles()
                else -> readAll(maxChars)
            }
        }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        Timber.e(e, "MCP get_stored_logs failed")
        ToolResult.Error("Failed to read stored logs: ${e.message}")
    }

    private fun roots(): List<File> = listOf(
        File(context.filesDir, "crashes"),
        File(context.filesDir, "recordings"),
        File(context.filesDir, "exports"),
    )

    /**
     * Only files inside [roots] may be read: a `path` like `../../shared_prefs/x.xml` must
     * never turn this tool into an arbitrary-file reader.
     */
    private fun resolve(path: String): File? {
        val candidate = runCatching { File(context.filesDir, path).canonicalFile }.getOrNull() ?: return null

        if (!candidate.isFile) return null

        val allowed = roots()
            .mapNotNull { runCatching { it.canonicalFile }.getOrNull() }
            .any { root -> candidate.path.startsWith(root.path + File.separator) }

        return candidate.takeIf { allowed }
    }

    private fun listFiles(): ToolResult {
        val files = JsonArray()
        val builder = StringBuilder()

        var count = 0

        roots().forEach { root ->
            if (!root.exists()) return@forEach

            // Bounded *walk*: `.take()` after the sort still descended into every directory of
            // the tree. The sequence stops after MAX_WALK_ENTRIES entries, so a big stored-log
            // directory cannot make one call walk it all.
            root.walkTopDown()
                .onEnter { it.isDirectory }
                .take(MAX_WALK_ENTRIES)
                .filter { it.isFile }
                .sortedBy { it.path }
                .take((MAX_LISTED_FILES - count).coerceAtLeast(0))
                .forEach { file ->
                    val relative = file.relativeTo(context.filesDir).path

                    files.add(
                        JsonObject().apply {
                            addProperty("path", relative)
                            addProperty("size", file.length())
                            addProperty("modified", file.lastModified())
                        },
                    )

                    builder.append(relative).append(" (").append(file.length()).append(" B)\n")
                    count++
                }
        }

        val structured = JsonObject().apply {
            addProperty("count", count)
            add("files", files)
        }

        return ToolResult.text(
            if (count == 0) "No stored logs." else builder.toString().trimEnd('\n'),
            structured,
        )
    }

    private fun readOne(path: String, maxChars: Int, startLine: Int, lineCount: Int): ToolResult {
        val file = resolve(path)
            ?: return ToolResult.Error(
                "No such file: $path. Call with list_only=true to see the available files.",
                badRequest = true,
            )

        // No range asked for: the whole-file path stays exactly as it was
        if (startLine == 0 && lineCount == 0) {
            val text = readLimited(file, maxChars)

            return ToolResult.text(
                text,
                JsonObject().apply {
                    addProperty("path", file.relativeTo(context.filesDir).path)
                    addProperty("size", file.length())
                    addProperty("modified", file.lastModified())
                    addProperty("truncated", text.length >= maxChars)
                },
            )
        }

        val range = readLineRange(file, startLine, lineCount, maxChars)

        val text = if (range.text.isEmpty()) {
            "No lines in that range: the file has no line $startLine."
        } else {
            range.text
        }

        return ToolResult.text(
            text,
            JsonObject().apply {
                addProperty("path", file.relativeTo(context.filesDir).path)
                addProperty("size", file.length())
                addProperty("modified", file.lastModified())
                addProperty("start_line", startLine)
                addProperty("lines", range.lines)
                addProperty("truncated", range.truncated)

                // Paging hint: absent on the last slice, so a caller knows it is done
                if (range.nextStartLine >= 0) addProperty("next_start_line", range.nextStartLine)
            },
        )
    }

    /**
     * Reads one line window of a file.
     *
     * A stored log can be tens of MB (a long recording) and a request that reads all of it only
     * to cut it at `max_chars` wasted the read and the memory. The window skips the lines before
     * [startLine] without accumulating them and stops at [lineCount] lines / [maxChars] chars /
     * [MAX_READ_BYTES] bytes of input, whichever comes first.
     */
    private fun readLineRange(file: File, startLine: Int, lineCount: Int, maxChars: Int): LineRange {
        val capacity = minOf(maxChars.toLong(), file.length().coerceAtLeast(1L)).toInt().coerceAtLeast(1_024)
        val builder = StringBuilder(capacity)

        var index = 0
        var taken = 0
        var chars = 0
        var bytes = 0L
        var truncated = false
        var more = false

        // Where the *next* window has to start when the reader had to stop. The skip phase
        // used to break with `more = false`, so a window that never reached its first line
        // answered "this was the end of the file" instead of pointing at the line it stopped on.
        var stoppedAtLine = -1

        try {
            file.bufferedReader().use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break

                    bytes += line.length + 1

                    if (index < startLine) {
                        index++

                        if (bytes > MAX_READ_BYTES) {
                            // Skipped 4 MB without reaching `start_line`: the window continues at
                            // the line the scan stopped on, it is not the end of the file
                            truncated = true
                            more = true
                            stoppedAtLine = index
                            break
                        }

                        continue
                    }

                    if (lineCount > 0 && taken >= lineCount) {
                        more = true
                        break
                    }

                    if (chars + line.length + 1 > maxChars) {
                        truncated = true
                        more = true
                        break
                    }

                    if (taken > 0) builder.append('\n')

                    builder.append(line)

                    chars += line.length + 1
                    taken++
                    index++

                    if (bytes > MAX_READ_BYTES) {
                        truncated = true
                        more = true
                        break
                    }
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            // A file that vanished or cannot be decoded: return what was read so far, the same
            // way the whole-file path reports a read error inside the text
            builder.append("\n[read error] ").append(e.message)
            truncated = true
        }

        return LineRange(
            text = builder.toString(),
            lines = taken,
            nextStartLine = when {
                !more -> -1
                stoppedAtLine >= 0 -> stoppedAtLine
                else -> startLine + taken
            },
            truncated = truncated,
        )
    }

    /** One line window: the text, how many lines it holds, and where the next one starts. */
    private class LineRange(val text: String, val lines: Int, val nextStartLine: Int, val truncated: Boolean)

    private fun readAll(maxChars: Int): ToolResult {
        val builder = StringBuilder()
        val files = JsonArray()

        roots().forEach { root -> appendDir(builder, root, root.name, files, maxChars) }

        val structured = JsonObject().apply {
            addProperty("count", files.size())
            add("files", files)
        }

        Timber.d("MCP get_stored_logs: ${builder.length} chars, ${files.size()} files")

        return ToolResult.text(builder.toString(), structured)
    }

    private fun appendDir(
        builder: StringBuilder,
        dir: File,
        title: String,
        files: JsonArray,
        maxChars: Int,
    ) {
        builder.append("\n## ").append(title)
        // Relative path, like every other place that reports a stored file: the absolute one
        // leaks the app's sandbox layout (/data/user/0/<pkg>/files/...) to any LAN client
        builder.append("\npath=").append(dir.relativeTo(context.filesDir).path).append("\n")

        if (!dir.exists()) {
            builder.append("Directory does not exist.\n")
            return
        }

        val children = dir.listFiles()

        if (children.isNullOrEmpty()) {
            builder.append("No files.\n")
            return
        }

        children.sortedBy { it.name }.forEach { file ->
            // The budget is shared by every file: checking "is the budget used up" only at the
            // start of a file let the last one push the output far past maxChars
            val remaining = maxChars - builder.length

            if (remaining <= 0) {
                builder.append("\n[output truncated at $maxChars chars]\n")

                return
            }

            if (file.isDirectory) {
                appendDir(builder, file, file.name, files, maxChars)
            } else {
                files.add(
                    JsonObject().apply {
                        addProperty("path", file.relativeTo(context.filesDir).path)
                        addProperty("size", file.length())
                        addProperty("modified", file.lastModified())
                    },
                )

                builder.append("\n### FILE ").append(file.name).append(" size=").append(file.length()).append("\n")
                builder.append("```log\n")

                try {
                    builder.append(readLimited(file, minOf(MAX_FILE_CHARS, remaining)))
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    builder.append("[read error] ").append(e.message)
                }

                builder.append("\n```\n")
            }
        }
    }

    /**
     * Reads at most [limit] characters so that huge logs can not blow up the heap
     * (files are still read through a small buffer).
     */
    private fun readLimited(file: File, limit: Int): String = file.bufferedReader().use { reader ->
        // Size-aware: allocating a fixed 4M-char buffer for a 2 KB crash log, once per file,
        // was pure waste
        val capacity = minOf(limit.toLong(), (file.length() + 1).coerceAtLeast(1)).toInt()
        val buffer = CharArray(capacity)
        var total = 0

        while (total < capacity) {
            val read = reader.read(buffer, total, capacity - total)

            if (read < 0) {
                break
            }

            total += read
        }

        val text = String(buffer, 0, total)

        if (reader.read() >= 0) "$text\n[TRUNCATED at $capacity chars]\n" else text
    }

    private companion object {
        const val MAX_FILE_CHARS = 1_000_000
        const val MAX_TOTAL_CHARS = 400_000
        const val DEFAULT_MAX_CHARS = 200_000
        const val MAX_LISTED_FILES = 500

        /** Hard cap on the input bytes one line-window read may touch (skip included). */
        const val MAX_READ_BYTES = 4L * 1024 * 1024

        /** Cap on the number of filesystem entries one listing walks through. */
        const val MAX_WALK_ENTRIES = 4_000
    }
}
