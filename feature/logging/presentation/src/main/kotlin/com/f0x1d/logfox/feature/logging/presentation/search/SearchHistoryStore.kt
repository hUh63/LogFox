package com.f0x1d.logfox.feature.logging.presentation.search

import android.content.Context
import android.content.SharedPreferences
import com.f0x1d.logfox.core.di.IODispatcher
import com.f0x1d.logfox.feature.logging.api.model.LogSearchMode
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The recently applied searches, persisted in [SharedPreferences].
 *
 * The history is a convenience, not data the app depends on, so it is written with `apply()`
 * (asynchronous: applying a search must never wait for a disk write) and a file that cannot be
 * parsed simply yields an empty list instead of breaking the search panel.
 *
 * All access goes through the IO dispatcher: the first `getSharedPreferences()` of a process
 * reads the file synchronously on the calling thread, which must never be the main one.
 */
@Singleton
internal class SearchHistoryStore @Inject constructor(
    @ApplicationContext private val context: Context,
    @IODispatcher private val ioDispatcher: CoroutineDispatcher,
) {

    /**
     * Resolved on first use, never in the constructor.
     *
     * `getSharedPreferences` reads the file synchronously the first time it is called for a
     * process - and the store is a Hilt singleton created while the screen's object graph is
     * built, i.e. on the main thread. Every access below already runs inside
     * `withContext(ioDispatcher)`, so resolving it lazily moves that read onto the IO pool.
     */
    private val preferences: SharedPreferences by lazy {
        context.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)
    }

    suspend fun load(): List<SearchHistoryEntry> = withContext(ioDispatcher) {
        readEntries()
    }

    /**
     * Puts ([query], [mode]) at the front of the history - dropping the entry that is already
     * there, so re-running a search does not duplicate its chip - and returns the new list.
     */
    suspend fun add(query: String, mode: LogSearchMode): List<SearchHistoryEntry> =
        withContext(ioDispatcher) {
            val normalized = query.trim()

            if (normalized.isEmpty()) return@withContext readEntries()

            val entry = SearchHistoryEntry(query = normalized, mode = mode)
            val entries = ArrayList<SearchHistoryEntry>(MAX_ENTRIES)
            entries.add(entry)

            readEntries().forEach { existing ->
                // Newest first, one entry per (query, mode) pair, capped at MAX_ENTRIES
                if (entries.size < MAX_ENTRIES && existing != entry) entries.add(existing)
            }

            writeEntries(entries)
            entries
        }

    suspend fun clear(): List<SearchHistoryEntry> = withContext(ioDispatcher) {
        writeEntries(emptyList())
        emptyList()
    }

    private fun readEntries(): List<SearchHistoryEntry> {
        val raw = preferences.getString(KEY_ENTRIES, null) ?: return emptyList()

        return runCatching {
            val json = JSONArray(raw)
            val entries = ArrayList<SearchHistoryEntry>(json.length())

            for (index in 0 until json.length()) {
                if (entries.size >= MAX_ENTRIES) break

                val item = json.optJSONObject(index) ?: continue
                val query = item.optString(FIELD_QUERY).trim()

                if (query.isEmpty()) continue

                entries.add(
                    SearchHistoryEntry(
                        query = query,
                        // A mode this build does not know (or a missing one) falls back to the
                        // default instead of dropping the whole entry
                        mode = LogSearchMode.entries
                            .firstOrNull { it.name == item.optString(FIELD_MODE) }
                            ?: LogSearchMode.NORMAL,
                    ),
                )
            }

            entries
        }.getOrDefault(emptyList())
    }

    private fun writeEntries(entries: List<SearchHistoryEntry>) {
        val json = JSONArray()

        entries.forEach { entry ->
            json.put(
                JSONObject()
                    .put(FIELD_QUERY, entry.query)
                    .put(FIELD_MODE, entry.mode.name),
            )
        }

        // apply(): asynchronous by design - the query is applied (and the panel dismissed) right
        // after this, and nothing reads the history back synchronously
        preferences.edit().putString(KEY_ENTRIES, json.toString()).apply()
    }

    private companion object {
        const val FILE_NAME = "logfox_search_history"
        const val KEY_ENTRIES = "entries"

        const val FIELD_QUERY = "query"
        const val FIELD_MODE = "mode"

        /** How many searches are remembered. */
        const val MAX_ENTRIES = 20
    }
}
