package com.f0x1d.logfox.core.preferences.impl

import android.util.Log
import com.f0x1d.logfox.core.preferences.api.PreferenceStateFlow

import com.fredporciuncula.flow.preferences.Preference
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.FlowCollector

internal class PreferenceStateFlowImpl<T : Any>(private val preference: Preference<T>) : PreferenceStateFlow<T> {

    override val value: T get() = preference.get()

    /**
     * The last one-element list handed out.
     *
     * `listOf(value)` allocated a new list (plus its array) on every read, and `replayCache` is
     * read on every `stateIn`/`shareIn` re-subscription and by every collector that inspects it.
     * The list is rebuilt only when the value behind it actually changed.
     */
    @Volatile
    private var cachedReplay: List<T>? = null

    override val replayCache: List<T>
        get() {
            val current = value
            val cached = cachedReplay

            if (cached != null && cached[0] == current) return cached

            return listOf(current).also { cachedReplay = it }
        }

    @Suppress("UNCHECKED_CAST")
    override suspend fun collect(collector: FlowCollector<T>): Nothing {
        // A cold preferences Flow that completed on its own used to be re-subscribed with
        // zero delay, which pinned a core at 100% for as long as anybody collected this
        // state flow. One short pause is enough to keep the value flowing without the busy
        // loop - and the pause backs off, because a flow that keeps completing (a backend that
        // is gone) was otherwise re-subscribed four times a second forever.
        var pauseMs = RESUBSCRIBE_DELAY_MIN_MS
        var warned = false

        while (true) {
            preference.asFlow().collect(collector)

            if (!warned) {
                warned = true

                Log.w(TAG, "preference flow completed, re-subscribing with a growing delay")
            }

            delay(pauseMs)

            pauseMs = (pauseMs * 2).coerceAtMost(RESUBSCRIBE_DELAY_MAX_MS)
        }
    }

    override fun set(value: T) {
        preference.set(value)
    }

    private companion object {
        const val TAG = "PreferenceStateFlow"

        const val RESUBSCRIBE_DELAY_MIN_MS = 250L
        const val RESUBSCRIBE_DELAY_MAX_MS = 1_000L
    }
}

fun <T : Any> Preference<T>.asPreferenceStateFlow(): PreferenceStateFlow<T> = PreferenceStateFlowImpl(this)
