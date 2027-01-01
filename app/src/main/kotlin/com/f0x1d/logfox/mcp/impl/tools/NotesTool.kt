package com.f0x1d.logfox.mcp.impl.tools

import java.util.Locale

import com.f0x1d.logfox.feature.notes.domain.DeleteNoteByIdUseCase
import com.f0x1d.logfox.feature.notes.domain.GetLogNoteOnceUseCase
import com.f0x1d.logfox.feature.notes.domain.GetLogNoteSummariesUseCase
import com.f0x1d.logfox.feature.notes.domain.GetNoteOnceUseCase
import com.f0x1d.logfox.feature.notes.domain.GetNoteSummariesUseCase
import com.f0x1d.logfox.feature.notes.domain.SaveNoteUseCase
import com.f0x1d.logfox.feature.notes.domain.SearchNoteSummariesUseCase
import com.f0x1d.logfox.mcp.api.McpTool
import com.f0x1d.logfox.mcp.api.ToolResult
import com.f0x1d.logfox.feature.notes.model.NoteSummary
import com.f0x1d.logfox.mcp.impl.intOrNull
import com.f0x1d.logfox.mcp.impl.strictLongOrNull
import com.f0x1d.logfox.mcp.impl.strictStringOrNull
import com.f0x1d.logfox.mcp.impl.stringOrNull
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * `notes`: every note operation behind one tool.
 *
 * This used to be five tools (`list_log_notes`, `get_notes`, `create_note`, `update_note`,
 * `delete_note`) with five near-identical descriptions, five argument parsers and five copies of
 * the same id validation - all of which are sent to every client on every `tools/list`. One tool
 * with an `action` keeps the same capabilities and drops four schemas worth of noise.
 *
 * Two different things live here on purpose, because the model treats them as one concept:
 * - `list` / `get` / `create` / `update` / `delete` work on free-form notes
 * - `list_lines` returns the notes the *user* attached to specific log lines
 *
 * Both listings are paged and body-truncated by SQLite: the previous version read every row -
 * bodies, and for log notes the whole log line - and dropped everything past the page size in
 * memory, which made `list` cost grow with the amount of text the user had ever written.
 */
class NotesTool(
    private val getNoteSummariesUseCase: GetNoteSummariesUseCase,
    private val searchNoteSummariesUseCase: SearchNoteSummariesUseCase,
    private val getLogNoteSummariesUseCase: GetLogNoteSummariesUseCase,
    private val getLogNoteOnceUseCase: GetLogNoteOnceUseCase,
    private val saveNoteUseCase: SaveNoteUseCase,
    private val getNoteOnceUseCase: GetNoteOnceUseCase,
    private val deleteNoteByIdUseCase: DeleteNoteByIdUseCase,
) : McpTool {

    override val name: String = "notes"

    override val description: String =
        "Read and write notes. action=list|get|create|update|delete for free-form notes, and " +
            "action=list_lines for the notes a human attached to specific log lines (the best " +
            "starting point for an investigation). list/list_lines return one page of previews " +
            "plus the real body length; call get (or get_line) for the full text. Note ids are " +
            "usable with update/delete. list and search also take since_ms/until_ms to restrict " +
            "the result to notes updated in a time window."

    override val inputSchema: JsonObject = JsonObject().apply {
        addProperty("type", "object")

        add(
            "properties",
            JsonObject().apply {
                add(
                    "action",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty(
                            "description",
                            "list (free-form notes, newest first) | search (full-text search) | " +
                                "list_lines (notes attached to log lines) | get | get_line | " +
                                "create | update | delete",
                        )
                        addProperty("default", ACTION_LIST)
                    },
                )
                add(
                    "count",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty("description", "Page size for list/list_lines (default $DEFAULT_COUNT, max $MAX_COUNT)")
                        addProperty("default", DEFAULT_COUNT)
                    },
                )
                add(
                    "preview_length",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty("description", "Body preview chars per note (default $PREVIEW_LENGTH, 40..2000)")
                    },
                )
                add(
                    "offset",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty("description", "Rows to skip for list/list_lines, for paging (default 0)")
                        addProperty("default", 0)
                    },
                )
                add(
                    "query",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty("description", "Text to search for in note titles and bodies (action=search)")
                    },
                )
                add(
                    "id",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty(
                            "description",
                            "Note id: the note id from list (get/update/delete), or the log note " +
                                "id from list_lines (get_line)",
                        )
                    },
                )
                add(
                    "title",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty("description", "Title for create/update (optional on update: keeps the current one)")
                    },
                )
                add(
                    "body",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty("description", "Body for create/update (optional on update: keeps the current one)")
                    },
                )
                add(
                    "since_ms",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty(
                            "description",
                            "list/search: only notes whose last update is at or after this " +
                                "epoch-millisecond time. The window is applied while paging, " +
                                "over at most the newest $MAX_SCAN_ROWS notes",
                        )
                    },
                )
                add(
                    "until_ms",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty(
                            "description",
                            "list/search: only notes whose last update is at or before this " +
                                "epoch-millisecond time",
                        )
                    },
                )
            },
        )
    }

    override suspend fun call(params: JsonObject): ToolResult = try {
        when (val action = params.strictStringOrNull("action")?.trim()?.lowercase(Locale.ROOT) ?: ACTION_LIST) {
            ACTION_LIST -> list(params)
            ACTION_SEARCH -> search(params)
            ACTION_LIST_LINES -> listLogNotes(params)
            ACTION_GET -> get(params)
            ACTION_GET_LINE -> getLine(params)
            ACTION_CREATE -> create(params)
            ACTION_UPDATE -> update(params)
            ACTION_DELETE -> delete(params)
            else -> ToolResult.Error(
                "Unknown action '$action'. Use list, search, list_lines, get, get_line, create, update or delete.",
            )
        }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: IllegalArgumentException) {
        ToolResult.Error(e.message ?: "Invalid arguments", badRequest = true)
    } catch (e: Exception) {
        Timber.e(e, "MCP notes failed")
        ToolResult.Error("Notes operation failed: ${e.message}")
    }

    private suspend fun list(params: JsonObject): ToolResult {
        val count = count(params)
        val offset = offset(params)
        val preview = previewLength(params)

        val since = params.longOrNull("since_ms")
        val until = params.longOrNull("until_ms")

        if (since != null && until != null && since > until) {
            return ToolResult.Error("since_ms must not be after until_ms.", badRequest = true)
        }

        if (since != null || until != null) {
            val page = filteredPage(count, offset, preview, since, until) { limit, pageOffset ->
                getNoteSummariesUseCase(limit, pageOffset, preview)
            }

            Timber.d("MCP notes/list: ${page.notes.size} (offset=$offset, scanned=${page.scanned})")

            return notePageResult(
                action = ACTION_LIST,
                notes = page.notes,
                offset = offset,
                pageSize = count,
                emptyText = if (offset > 0) {
                    "No more notes match the time window (offset=$offset)."
                } else {
                    "No note matches the time window."
                },
                scan = page,
            )
        }

        val notes = withContext(Dispatchers.IO) {
            getNoteSummariesUseCase(count, offset, preview)
        }

        Timber.d("MCP notes/list: ${notes.size} (offset=$offset)")

        return notePageResult(
            action = ACTION_LIST,
            notes = notes,
            offset = offset,
            pageSize = count,
            emptyText = if (offset > 0) "No more notes (offset=$offset)." else "No notes yet.",
        )
    }

    /**
     * A page of notes with a time window applied.
     *
     * The paged use cases truncate and page inside SQLite but know nothing about time, and this
     * module cannot change them: the window is applied while walking pages, and the walk is
     * bounded to [MAX_SCAN_ROWS] rows so a window that matches nothing still answers quickly
     * instead of reading the whole table. [NoteScan.truncated] tells the caller when that bound
     * was reached, so "no results" is never a lie.
     */
    private suspend fun filteredPage(
        count: Int,
        offset: Int,
        preview: Int,
        sinceMs: Long?,
        untilMs: Long?,
        fetch: suspend (limit: Int, offset: Int) -> List<NoteSummary>,
    ): NoteScan {
        val matched = ArrayList<NoteSummary>(count)
        var skip = offset
        var scanned = 0
        var pageOffset = 0

        while (matched.size < count) {
            val page = withContext(Dispatchers.IO) { fetch(SCAN_PAGE, pageOffset) }

            if (page.isEmpty()) break

            for (note in page) {
                if (!inWindow(note, sinceMs, untilMs)) continue

                if (skip > 0) {
                    skip--
                    continue
                }

                matched.add(note)

                if (matched.size >= count) break
            }

            scanned += page.size
            pageOffset += page.size

            if (page.size < SCAN_PAGE) break

            if (scanned >= MAX_SCAN_ROWS) return NoteScan(matched, scanned, truncated = true)
        }

        return NoteScan(matched, scanned, truncated = false)
    }

    /** The note's last update is what both listings are ordered by, so it is what is filtered. */
    private fun inWindow(note: NoteSummary, sinceMs: Long?, untilMs: Long?): Boolean {
        if (sinceMs != null && note.updatedAt < sinceMs) return false
        if (untilMs != null && note.updatedAt > untilMs) return false

        return true
    }

    /** A `long` argument: absent/null → null, present but not an integer → IllegalArgumentException. */
    private fun JsonObject.longOrNull(key: String): Long? = strictLongOrNull(key)

    /**
     * Full-text search, executed by SQLite.
     *
     * A separate action (rather than a query parameter on `list`) keeps "give me the newest notes"
     * and "find the note that mentions this" from being confused by a model, and reuses the exact
     * same paged/preview path so search results cost one LIMIT-ed query, not a full-table read.
     */
    private suspend fun search(params: JsonObject): ToolResult {
        val query = params.stringOrNull("query")?.trim()?.takeIf { it.isNotEmpty() }
            ?: return ToolResult.Error("'query' is required for action=search.", badRequest = true)

        val count = count(params)
        val offset = offset(params)
        val preview = previewLength(params)

        val since = params.longOrNull("since_ms")
        val until = params.longOrNull("until_ms")

        if (since != null && until != null && since > until) {
            return ToolResult.Error("since_ms must not be after until_ms.", badRequest = true)
        }

        if (since != null || until != null) {
            val page = filteredPage(count, offset, preview, since, until) { limit, pageOffset ->
                searchNoteSummariesUseCase(query, limit, pageOffset, preview)
            }

            Timber.d("MCP notes/search: ${page.notes.size} (offset=$offset, scanned=${page.scanned})")

            return notePageResult(
                action = ACTION_SEARCH,
                notes = page.notes,
                offset = offset,
                pageSize = count,
                emptyText = "No note matches \"$query\" in that time window${
                    if (offset > 0) " (offset=$offset)" else ""
                }.",
                scan = page,
            )
        }

        val notes = withContext(Dispatchers.IO) {
            searchNoteSummariesUseCase(query, count, offset, preview)
        }

        Timber.d("MCP notes/search: ${notes.size} (offset=$offset)")

        return notePageResult(
            action = ACTION_SEARCH,
            notes = notes,
            offset = offset,
            pageSize = count,
            emptyText = "No note matches \"$query\"${
                if (offset > 0) " (offset=$offset)" else ""
            }.",
        )
    }

    /** One rendering path for both listings: same shape, same paging hint. */
    private fun notePageResult(
        action: String,
        notes: List<NoteSummary>,
        offset: Int,
        pageSize: Int,
        emptyText: String,
        scan: NoteScan? = null,
    ): ToolResult {
        val array = JsonArray().apply {
            notes.forEach { note ->
                add(
                    JsonObject().apply {
                        addProperty("id", note.id)
                        addProperty("title", note.title)
                        addProperty("preview", note.preview)
                        addProperty("body_length", note.bodyLength)
                        addProperty("created_at", note.createdAt)
                        addProperty("updated_at", note.updatedAt)
                    },
                )
            }
        }

        val text = if (notes.isEmpty()) {
            emptyText
        } else {
            buildString {
                notes.forEachIndexed { index, note ->
                    if (index > 0) append('\n')

                    append('#').append(note.id).append(' ')

                    if (note.title.isNotEmpty()) append(note.title).append(": ")

                    append(note.preview)

                    appendTruncationMark(note.bodyLength, note.preview.length)
                }

                if (notes.size == pageSize) {
                    append("\n\n(more notes may follow: call notes action=")
                        .append(action)
                        .append(" offset=")
                        .append(offset + notes.size)
                        .append(')')
                }

                if (scan != null && scan.truncated) {
                    append("\n(the time window was only scanned over the newest ")
                        .append(scan.scanned)
                        .append(" notes: more matches may exist)")
                }
            }
        }

        return ToolResult.text(
            text,
            JsonObject().apply {
                addProperty("action", action)
                addProperty("count", notes.size)
                addProperty("offset", offset)
                add("notes", array)

                // Only present when a time window made this a scan instead of one query, so a
                // caller can tell "nothing matched" from "nothing was looked at"
                scan?.let { page ->
                    addProperty("scanned", page.scanned)

                    if (page.truncated) addProperty("scan_truncated", true)
                }
            },
        )
    }

    /** One scanned page: the matches, how many rows were looked at, and whether the scan stopped early. */
    private class NoteScan(val notes: List<NoteSummary>, val scanned: Int, val truncated: Boolean)

    private suspend fun listLogNotes(params: JsonObject): ToolResult {
        val count = count(params)
        val offset = offset(params)

        val notes = withContext(Dispatchers.IO) {
            getLogNoteSummariesUseCase(count, offset, previewLength(params))
        }

        Timber.d("MCP notes/list_lines: ${notes.size} (offset=$offset)")

        if (notes.isEmpty()) {
            return ToolResult.text(if (offset > 0) "No more log notes (offset=$offset)." else "No log notes yet.")
        }

        val text = buildString {
            notes.forEachIndexed { index, note ->
                if (index > 0) append('\n')

                // #logId is the id of the log line the note was taken from, so it can be
                // passed straight to read_logs(id=...) for the surrounding context;
                // note #id is what get_line needs for the full text
                append('#').append(note.logId).append(' ')
                append('[').append(note.level.letter).append("] ")

                if (note.tag.isNotEmpty()) append(note.tag).append(": ")

                append(note.contentPreview)
                appendTruncationMark(note.contentLength, note.contentPreview.length)
                append("\n    note #").append(note.id).append(": ").append(note.notePreview)
                appendTruncationMark(note.noteLength, note.notePreview.length)
            }

            if (notes.size == count) {
                append("\n\n(more log notes may follow: call notes action=list_lines offset=")
                    .append(offset + notes.size)
                    .append(')')
            }
        }

        val array = JsonArray().apply {
            notes.forEach { note ->
                add(
                    JsonObject().apply {
                        addProperty("note_id", note.id)
                        addProperty("log_id", note.logId)
                        addProperty("level", note.level.letter)
                        addProperty("tag", note.tag)
                        addProperty("content_preview", note.contentPreview)
                        addProperty("content_length", note.contentLength)
                        addProperty("note_preview", note.notePreview)
                        addProperty("note_length", note.noteLength)
                        addProperty("created_at", note.createdAt)
                    },
                )
            }
        }

        return ToolResult.text(
            text,
            JsonObject().apply {
                addProperty("action", ACTION_LIST_LINES)
                addProperty("count", notes.size)
                addProperty("offset", offset)
                add("notes", array)
            },
        )
    }

    private suspend fun get(params: JsonObject): ToolResult {
        val id = params.strictLongOrNull("id")
            ?: return ToolResult.Error("'id' is required for action=get.", badRequest = true)

        val note = withContext(Dispatchers.IO) { getNoteOnceUseCase(id) }
            ?: return ToolResult.text(
                "No note with id=$id.",
                JsonObject().apply {
                    addProperty("action", ACTION_GET)
                    addProperty("found", false)
                    addProperty("id", id)
                },
            )

        return ToolResult.text(
            buildString {
                append('#').append(note.id).append(' ')

                if (note.title.isNotEmpty()) append(note.title).append(": ")

                append(note.body)
            },
            JsonObject().apply {
                addProperty("action", ACTION_GET)
                addProperty("found", true)
                addProperty("id", note.id)
                addProperty("title", note.title)
                addProperty("body", note.body)
                addProperty("created_at", note.createdAt)
                addProperty("updated_at", note.updatedAt)
            },
        )
    }

    private suspend fun getLine(params: JsonObject): ToolResult {
        val id = params.strictLongOrNull("id")
            ?: return ToolResult.Error("'id' is required for action=get_line (the note id from list_lines).", badRequest = true)

        val note = withContext(Dispatchers.IO) { getLogNoteOnceUseCase(id) }
            ?: return ToolResult.text(
                "No log note with id=$id.",
                JsonObject().apply {
                    addProperty("action", ACTION_GET_LINE)
                    addProperty("found", false)
                    addProperty("id", id)
                },
            )

        return ToolResult.text(
            buildString {
                append('#').append(note.logId).append(' ')

                // Same convention as read_logs, so the line can be located again
                append('[').append(note.level.letter).append("] ")

                if (note.tag.isNotEmpty()) append(note.tag).append(": ")

                append(note.content)
                append("\nnote: ").append(note.note)
            },
            JsonObject().apply {
                addProperty("action", ACTION_GET_LINE)
                addProperty("found", true)
                addProperty("id", note.id)
                addProperty("log_id", note.logId)
                addProperty("level", note.level.letter)
                addProperty("tag", note.tag)
                addProperty("content", note.content)
                addProperty("note", note.note)
                addProperty("created_at", note.createdAt)
            },
        )
    }

    /**
     * Rejects a note that is over the size limits.
     *
     * @return the error to answer with, or `null` when the note is acceptable
     */
    private fun validateNoteSize(title: String, body: String): ToolResult? = when {
        title.length > MAX_TITLE_CHARS -> ToolResult.Error(
            "title is limited to $MAX_TITLE_CHARS characters (got ${title.length})",
            badRequest = true,
        )

        body.length > MAX_BODY_CHARS -> ToolResult.Error(
            "body is limited to $MAX_BODY_CHARS characters (got ${body.length})",
            badRequest = true,
        )

        else -> null
    }

    private suspend fun create(params: JsonObject): ToolResult {
        val title = params.stringOrNull("title").orEmpty().trim()
        val body = params.stringOrNull("body").orEmpty()

        if (title.isEmpty() && body.isBlank()) {
            return ToolResult.Error("title or body is required for action=create.")
        }

        // No upper bound used to mean that one tool call could store a multi-megabyte note in
        // SQLite (and every later listing/search had to page it)
        validateNoteSize(title, body)?.let { return it }

        val id = withContext(Dispatchers.IO) {
            saveNoteUseCase(id = null, title = title, body = body)
        }

        Timber.d("MCP notes/create: id=$id")

        return ToolResult.text(
            "Note created (id=$id).",
            JsonObject().apply {
                addProperty("action", ACTION_CREATE)
                addProperty("id", id)
            },
        )
    }

    private suspend fun update(params: JsonObject): ToolResult {
        val id = params.strictLongOrNull("id")
            ?: return ToolResult.Error("'id' is required for action=update.", badRequest = true)

        // Fixed 64-bucket Mutex array keyed by id hash: serialises the whole read -> merge -> save
        // transaction for this id (across IO dispatcher hops too, because withLock wraps
        // withContext(IO)) while unrelated note ids still update concurrently.
        val mutex = NOTE_LOCKS[id.hashCode() and 0x3F]

        return mutex.withLock {
            withContext(Dispatchers.IO) {
                val existing = getNoteOnceUseCase(id)
                    ?: return@withContext ToolResult.Error("No note with id=$id", badRequest = true)

                // Missing fields keep their current value, so a caller can replace just the body without
                // resending the title. A field that IS sent with a non-string value is an error now:
                // `title: {"a": 1}` used to keep the old title silently and answer "updated".
                val title = params.strictStringOrNull("title") ?: existing.title
                val body = params.strictStringOrNull("body") ?: existing.body

                validateNoteSize(title, body)?.let { return@withContext it }

                saveNoteUseCase(id, title, body)

                Timber.d("MCP notes/update: id=$id")

                ToolResult.text(
                    "Note $id updated.",
                    JsonObject().apply {
                        addProperty("action", ACTION_UPDATE)
                        addProperty("id", id)
                    },
                )
            }
        }
    }

    private suspend fun delete(params: JsonObject): ToolResult {
        val id = params.strictLongOrNull("id")
            ?: return ToolResult.Error("'id' is required for action=delete.", badRequest = true)

        // Same per-id bucket lock as update: "exists?" -> delete is one atomic step, so two
        // concurrent deletes can never both observe `existing != null` and report deleted=true.
        val mutex = NOTE_LOCKS[id.hashCode() and 0x3F]

        return mutex.withLock {
            withContext(Dispatchers.IO) {
                // Check first: the delete used to answer "note deleted" for an id that never existed
                // (a typo or a note deleted twice looked like success)
                val existing = getNoteOnceUseCase(id)

                if (existing == null) {
                    return@withContext ToolResult.text(
                        "No note with id=$id.",
                        JsonObject().apply {
                            addProperty("action", ACTION_DELETE)
                            addProperty("id", id)
                            addProperty("deleted", false)
                        },
                    )
                }

                deleteNoteByIdUseCase(id)

                Timber.d("MCP notes/delete: id=$id")

                ToolResult.text(
                    "Note $id deleted.",
                    JsonObject().apply {
                        addProperty("action", ACTION_DELETE)
                        addProperty("id", id)
                        addProperty("deleted", true)
                    },
                )
            }
        }
    }

    private fun count(params: JsonObject): Int =
        (params.intOrNull("count") ?: DEFAULT_COUNT).coerceIn(1, MAX_COUNT)

    /** Per-request preview length (the resource advertised `preview_length` but it was ignored). */
    private fun previewLength(params: JsonObject): Int =
        (params.intOrNull("preview_length") ?: PREVIEW_LENGTH).coerceIn(40, 2_000)

    private fun offset(params: JsonObject): Int =
        (params.intOrNull("offset") ?: 0).coerceAtLeast(0)

    companion object {
        /**
         * Characters of each long field returned by the listings. The model rarely needs more to
         * decide which note to open, and `get` returns the full text.
         */
        const val PREVIEW_LENGTH = 160

        /**
         * Fixed 64-bucket lock striping for note read-modify-write / delete transactions. Bounded
         * memory (64 Mutex instances total, never grows with note count); per-id hashing means
         * colliding ids merely serialise briefly on the same stripe without deadlocks (every
         * critical section touches at most one bucket).
         */
        private val NOTE_LOCKS = Array(64) { Mutex() }

        private const val ACTION_LIST = "list"
        private const val ACTION_SEARCH = "search"
        private const val ACTION_LIST_LINES = "list_lines"
        private const val ACTION_GET = "get"
        private const val ACTION_GET_LINE = "get_line"
        private const val ACTION_CREATE = "create"
        private const val ACTION_UPDATE = "update"
        private const val ACTION_DELETE = "delete"

        private const val DEFAULT_COUNT = 50
        private const val MAX_COUNT = 500

        /** Rows per SQLite page while a time window is applied. */
        private const val SCAN_PAGE = 500

        /** Upper bound of rows a filtered listing may look at (4 pages of 500). */
        private const val MAX_SCAN_ROWS = 2_000

        /** A note is a note, not a log dump. */
        private const val MAX_TITLE_CHARS = 200
        private const val MAX_BODY_CHARS = 64 * 1024
    }
}

/** Marks a preview that was cut short, so the model knows `get` has more text. */
internal fun StringBuilder.appendTruncationMark(fullLength: Int, previewLength: Int) {
    if (fullLength > previewLength) {
        append("… (+").append(fullLength - previewLength).append(" chars)")
    }
}
