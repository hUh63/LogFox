package com.f0x1d.logfox.data

import android.content.Context
import android.content.SharedPreferences
import com.f0x1d.logfox.core.tea.PersistedSideEffect
import com.f0x1d.logfox.core.tea.SideEffectPersistence
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * Keeps the reliable side effects that survived a process death.
 *
 * One SharedPreferences entry per screen (namespace = ViewModel class name), because Android
 * applies writes asynchronously and a single big entry would make every screen rewrite the
 * whole file.
 *
 * Serialisation and the write itself happen on a private single-thread executor: `replaceAll`
 * is called from `Store.send()` (the UI thread) on every queued effect, and building JSON +
 * committing there was a small but recurring main-thread disk touch. Snapshots are coalesced -
 * only the newest one is written, so a burst of effects costs one write.
 */
class SharedPreferencesSideEffectPersistence(
    context: Context,
    private val namespace: String,
) : SideEffectPersistence {

    private val preferences: SharedPreferences =
        context.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)

    private val preferenceKey = "pending_$namespace"

    override fun loadAll(): List<PersistedSideEffect> {
        val raw = preferences.getString(preferenceKey, null) ?: return emptyList()

        return runCatching {
            val array = JSONArray(raw)
            val items = ArrayList<PersistedSideEffect>(array.length())

            for (index in 0 until array.length()) {
                val item = array.getJSONObject(index)
                val args = item.optJSONObject(KEY_ARGS)
                val map = HashMap<String, String>()

                if (args != null) {
                    args.keys().forEach { key -> map[key] = args.optString(key) }
                }

                items += PersistedSideEffect(
                    key = item.getString(KEY_KEY),
                    args = map,
                    savedAt = item.optLong(KEY_SAVED_AT),
                )
            }

            items
        }.getOrElse { emptyList() }
    }

    override fun replaceAll(items: List<PersistedSideEffect>) {
        // The queue is tiny (at most a handful), so the JSON is built eagerly; the write is
        // what moves off the caller's thread
        val json = if (items.isEmpty()) {
            null
        } else {
            runCatching { buildJson(items) }.getOrNull() ?: return
        }

        pendingJson = json

        // Coalesce: while a queued write has not started yet, one task is enough - it reads
        // the latest snapshot. Before this every call queued its own write, so a burst of
        // effects wrote the same newest JSON to disk several times.
        if (!writeScheduled.compareAndSet(false, true)) return

        runCatching {
            writer.execute {
                writeScheduled.set(false)

                val snapshot = pendingJson

                // Only "skip identical" after this process wrote at least once: lastWritten
                // starts as null, so the first clear after a cold start (snapshot == null) used
                // to match it and the expired entry stayed in SharedPreferences forever
                if (writeIssued.get() && snapshot == lastWritten) return@execute

                writeIssued.set(true)
                lastWritten = snapshot

                if (snapshot == null) {
                    preferences.edit().remove(preferenceKey).apply()
                } else {
                    preferences.edit().putString(preferenceKey, snapshot).apply()
                }
            }
        }.onFailure { writeScheduled.set(false) }
    }

    private val writeScheduled = java.util.concurrent.atomic.AtomicBoolean(false)

    private val writeIssued = java.util.concurrent.atomic.AtomicBoolean(false)

    @Volatile
    private var lastWritten: String? = null

    private fun buildJson(items: List<PersistedSideEffect>): String {
        val array = JSONArray()

        items.forEach { effect ->
            array.put(
                JSONObject()
                    .put(KEY_KEY, effect.key)
                    .put(KEY_SAVED_AT, effect.savedAt)
                    .put(
                        KEY_ARGS,
                        JSONObject().apply {
                            effect.args.forEach { (key, value) -> put(key, value) }
                        },
                    ),
            )
        }

        return array.toString()
    }

    /** Latest snapshot to persist; null = nothing pending (the entry is removed). */
    @Volatile
    private var pendingJson: String? = null

    private companion object {
        const val FILE_NAME = "pending_side_effects"
        const val KEY_KEY = "key"
        const val KEY_ARGS = "args"
        const val KEY_SAVED_AT = "savedAt"

        /** Daemon so a pending write can never keep the process alive. */
        val writer = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "side-effect-persist").apply { isDaemon = true }
        }
    }
}
