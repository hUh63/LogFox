package com.f0x1d.logfox.mcp.impl.tools

import com.f0x1d.logfox.mcp.impl.regex.RegexBudgetExceededException
import com.f0x1d.logfox.mcp.impl.regex.SafeRegex
import com.f0x1d.logfox.mcp.impl.booleanOrNull
import android.content.Context
import com.f0x1d.logfox.mcp.api.McpTool
import com.f0x1d.logfox.mcp.api.ToolResult
import com.f0x1d.logfox.mcp.impl.intOrNull
import com.f0x1d.logfox.mcp.impl.stringOrNull
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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
            "the whole thing; the answer carries next_start_line for paging. query filters on " +
            "the server: only lines that contain the text (case-insensitive by default, or a " +
            "regular expression with regex=true) are returned, and the answer reports how many " +
            "lines matched and how many were scanned instead of shipping the whole file for the " +
            "model to grep. Without arguments it returns everything (capped), which is rarely " +
            "what you want."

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
                add(
                    "query",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty(
                            "description",
                            "Only return lines that contain this text (server-side filter; " +
                                "case-insensitive unless case_sensitive=true). Matching keeps " +
                                "the file-line meaning of start_line/line_count, so paging " +
                                "works exactly as without a query",
                        )
                    },
                )
                add(
                    "case_sensitive",
                    JsonObject().apply {
                        addProperty("type", "boolean")
                        addProperty("description", "Match query case-sensitively (default false, like search_logs)")
                        addProperty("default", false)
                    },
                )
                add(
                    "regex",
                    JsonObject().apply {
                        // Same shape as search_logs: a boolean flag or the pattern itself
                        add(
                            "oneOf",
                            JsonArray().apply {
                                add(JsonObject().apply { addProperty("type", "boolean") })
                                add(JsonObject().apply { addProperty("type", "string") })
                            },
                        )
                        addProperty(
                            "description",
                            "Treat query as a regular expression. A string value is used as the " +
                                "pattern directly (same meaning as in search_logs)",
                        )
                        addProperty("default", false)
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
        // query mode: what was filtered on and how much was looked at
        "query" to prop("string"),
        "matched" to prop("integer"),
        "scanned" to prop("integer"),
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

        // A server-side filter: the caller asked "which lines mention X", and shipping the whole
        // file for it to grep cost a multi-megabyte answer (the text budget cut it anyway).
        // Same argument shapes as search_logs so one habit works in both tools.
        val query = params.stringOrNull("query")?.takeIf { it.isNotEmpty() }
        val caseSensitive = params.booleanOrNull("case_sensitive", false)
        val regexElement = params.get("regex")
        val regexString = regexElement
            ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
            ?.let { runCatching { it.asString }.getOrNull() }
            ?.takeIf { it.isNotEmpty() }
        val wantRegex = params.booleanOrNull("regex", false) || regexString != null

        if (regexString != null && query != null) {
            return ToolResult.Error(
                "Pass either 'query' (text) or 'regex' (pattern), not both",
                badRequest = true,
            )
        }

        val pattern = regexString ?: query

        if (wantRegex && pattern == null) {
            return ToolResult.Error("Provide 'query' (or a 'regex' pattern) to filter on.", badRequest = true)
        }

        val filter: LineFilter? = if (pattern == null) {
            null
        } else if (wantRegex) {
            // A broken or pathological pattern must answer with a readable error instead of
            // silently returning every line or burning a core
            if (pattern.length > MAX_PATTERN_CHARS) {
                return ToolResult.Error("Regex too long (max $MAX_PATTERN_CHARS characters)", badRequest = true)
            }

            val compiled = runCatching { SafeRegex.compile(pattern, ignoreCase = !caseSensitive) }
                .getOrElse { error ->
                    return ToolResult.Error("Invalid regex: ${error.message}", badRequest = true)
                }

            LineFilter(needle = null, regex = compiled, caseSensitive = caseSensitive, source = pattern)
        } else {
            LineFilter(needle = pattern, regex = null, caseSensitive = caseSensitive, source = pattern)
        }

        // Every branch reads files (or walks a directory tree). Doing that on the caller's
        // thread meant a server IO thread spent the whole call in blocking file I/O while it
        // was also responsible for other requests.
        withContext(Dispatchers.IO) {
            when {
                requestedPath != null -> readOne(requestedPath, maxChars, startLine, lineCount, filter)
                params.booleanOrNull("list_only") -> listFiles()
                else -> readAll(maxChars, filter)
            }
        }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: IllegalArgumentException) {
        // Parameter validation errors are client faults (HTTP 400 on REST, not 500).
        ToolResult.Error(e.message ?: "Invalid arguments", badRequest = true)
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

    private suspend fun readOne(
        path: String,
        maxChars: Int,
        startLine: Int,
        lineCount: Int,
        filter: LineFilter? = null,
    ): ToolResult {
        val file = resolve(path)
            ?: return ToolResult.Error(
                "No such file: $path. Call with list_only=true to see the available files.",
                badRequest = true,
            )

        // No range and no filter: the whole-file path stays exactly as it was
        if (filter == null && startLine == 0 && lineCount == 0) {
            val (text, truncated) = readLimited(file, maxChars)

            return ToolResult.text(
                text,
                JsonObject().apply {
                    addProperty("path", file.relativeTo(context.filesDir).path)
                    addProperty("size", file.length())
                    addProperty("modified", file.lastModified())
                    addProperty("truncated", truncated)
                },
            )
        }

        val range = readLineRange(file, startLine, lineCount, maxChars, filter)

        val text = when {
            range.text.isNotEmpty() -> range.text
            filter != null -> "No line matches ${filter.describe()} in " +
                "${file.relativeTo(context.filesDir).path} (${range.scanned} line(s) scanned)."
            else -> "No lines in that range: the file has no line $startLine."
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

                // Only present in query mode, so the answer of a plain read is unchanged
                if (filter != null) {
                    addProperty("query", filter.describe())
                    addProperty("matched", range.matched)
                    addProperty("scanned", range.scanned)
                }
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
     *
     * [filter] is the optional server-side `query`: it only decides which lines of the window
     * are *returned*. `start_line`/`line_count` keep counting file lines, so a caller pages
     * exactly as it does without a query and no page can be skipped or repeated.
     */
    private suspend fun readLineRange(
        file: File,
        startLine: Int,
        lineCount: Int,
        maxChars: Int,
        filter: LineFilter? = null,
    ): LineRange {
        val capacity = minOf(maxChars.toLong(), file.length().coerceAtLeast(1L)).toInt().coerceAtLeast(1_024)
        val builder = StringBuilder(capacity)

        var index = 0
        var taken = 0
        // File lines inside the window: with a filter not every one of them is returned, so
        // "how much of the window is used up" cannot be read off `taken` any more
        var consumed = 0
        var chars = 0
        var bytes = 0L
        var nextCancelCheckBytes = CANCEL_CHECK_BYTES
        var truncated = false
        var more = false
        var scanned = 0

        // The filter counts what it saw; a dump of several files reuses one filter, so the
        // per-window count is the difference and not the running total
        val matchedBefore = filter?.matched ?: 0

        // Where the *next* window has to start when the reader had to stop. The skip phase
        // used to break with `more = false`, so a window that never reached its first line
        // answered "this was the end of the file" instead of pointing at the line it stopped on.
        var stoppedAtLine = -1

        try {
            file.bufferedReader().use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break

                    // A huge stored recording or a regex filter must not pin an IO thread after
                    // the client cancelled: check every 64 lines or 32 KB, like search_logs
                    if ((scanned and 63) == 0 || bytes >= nextCancelCheckBytes) {
                        currentCoroutineContext().ensureActive()
                        nextCancelCheckBytes = bytes + CANCEL_CHECK_BYTES
                    }

                    bytes += line.length + 1
                    scanned++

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

                    if (lineCount > 0 && consumed >= lineCount) {
                        more = true
                        break
                    }

                    if (filter == null || filter.matches(line)) {
                        if (chars + line.length + 1 > maxChars) {
                            truncated = true
                            more = true
                            break
                        }

                        if (taken > 0) builder.append('\n')

                        builder.append(line)

                        chars += line.length + 1
                        taken++
                    }

                    consumed++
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
        } catch (e: RegexBudgetExceededException) {
            // A pattern that is too expensive is the caller's problem, not a broken file: let
            // the tool answer with the reason instead of "[read error]" inside the text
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
                // Every window line increments `index`, whether it was returned or filtered out,
                // so this is the next *file* line for both modes
                else -> index
            },
            truncated = truncated,
            scanned = scanned,
            matched = if (filter == null) taken else filter.matched - matchedBefore,
        )
    }

    /** One line window: the text, how many lines it holds, and where the next one starts. */
    private class LineRange(
        val text: String,
        val lines: Int,
        val nextStartLine: Int,
        val truncated: Boolean,
        /** File lines read (skip phase included). */
        val scanned: Int = 0,
        /** Lines that passed the query filter (`lines` when no filter was set). */
        val matched: Int = 0,
    )

    /**
     * `query` of `get_stored_logs`: a substring or a regular expression over the lines of one
     * stored log. Matching is case-insensitive unless `case_sensitive` is set, exactly like
     * `search_logs`, and the counters are what a caller needs to tell "no match" from
     * "nothing was looked at".
     */
    private class LineFilter(
        private val needle: String?,
        private val regex: SafeRegex?,
        private val caseSensitive: Boolean,
        private val source: String,
    ) {
        var matched: Int = 0
            private set

        var scanned: Int = 0
            private set

        fun matches(line: String): Boolean {
            scanned++

            val hit = if (regex != null) {
                regex.containsMatchIn(line)
            } else {
                line.contains(needle.orEmpty(), ignoreCase = !caseSensitive)
            }

            if (hit) matched++

            return hit
        }

        fun describe(): String {
            val mode = if (caseSensitive) "" else " (case-insensitive)"

            return if (regex != null) "regex~/${regex.source}/$mode" else "query~\"$source\"$mode"
        }
    }

    private suspend fun readAll(maxChars: Int, filter: LineFilter? = null): ToolResult {
        val builder = StringBuilder()
        val files = JsonArray()

        roots().forEach { root -> appendDir(builder, root, root.name, files, maxChars, filter) }

        val structured = JsonObject().apply {
            addProperty("count", files.size())
            add("files", files)
            if (filter != null) {
                addProperty("query", filter.describe())
                addProperty("matched", filter.matched)
                addProperty("scanned", filter.scanned)
            }
        }

        Timber.d("MCP get_stored_logs: ${builder.length} chars, ${files.size()} files")

        return ToolResult.text(builder.toString(), structured)
    }

    private suspend fun appendDir(
        builder: StringBuilder,
        dir: File,
        title: String,
        files: JsonArray,
        maxChars: Int,
        filter: LineFilter? = null,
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
                appendDir(builder, file, file.name, files, maxChars, filter)
            } else {
                val entry = JsonObject().apply {
                    addProperty("path", file.relativeTo(context.filesDir).path)
                    addProperty("size", file.length())
                    addProperty("modified", file.lastModified())
                }

                files.add(entry)

                builder.append("\n### FILE ").append(file.name).append(" size=").append(file.length()).append("\n")
                builder.append("```log\n")

                try {
                    if (filter == null) {
                        builder.append(readLimited(file, minOf(MAX_FILE_CHARS, remaining)).first)
                    } else {
                        // Same budget as the unfiltered dump: the file's matching lines only
                        val range = readLineRange(file, 0, 0, minOf(MAX_FILE_CHARS, remaining), filter)

                        entry.addProperty("matched", range.matched)

                        builder.append(
                            if (range.text.isEmpty()) {
                                "(no line matches ${filter.describe()})\n"
                            } else {
                                range.text
                            },
                        )
                    }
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
    private fun readLimited(file: File, limit: Int): Pair<String, Boolean> = file.bufferedReader().use { reader ->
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

        // The real truncation answer: a file whose length is exactly `limit` chars was reported
        // as truncated by `text.length >= maxChars`, making a paginating client fetch again
        val truncated = reader.read() >= 0

        (if (truncated) "$text\n[TRUNCATED at $capacity chars]\n" else text) to truncated
    }

    private companion object {
        const val MAX_FILE_CHARS = 1_000_000
        const val MAX_TOTAL_CHARS = 400_000
        const val DEFAULT_MAX_CHARS = 200_000
        const val MAX_LISTED_FILES = 500

        /** Hard cap on the input bytes one line-window read may touch (skip included). */
        const val MAX_READ_BYTES = 4L * 1024 * 1024

        /** Bytes read between cancellation checks in [readLineRange] (alongside 64 lines). */
        const val CANCEL_CHECK_BYTES = 32L * 1024

        /** Cap on the number of filesystem entries one listing walks through. */
        const val MAX_WALK_ENTRIES = 4_000

        /** Same cap as the other log tools: a pattern longer than this is a mistake. */
        const val MAX_PATTERN_CHARS = 512
    }
}
