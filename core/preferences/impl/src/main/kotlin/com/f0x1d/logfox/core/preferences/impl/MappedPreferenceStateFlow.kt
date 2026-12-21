package com.f0x1d.logfox.core.preferences.impl

import android.util.Log
import com.f0x1d.logfox.core.preferences.api.PreferenceStateFlow

import com.fredporciuncula.flow.preferences.Preference
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.map

internal class MappedPreferenceStateFlowImpl<T : Any, R : Any>(
    private val preference: Preference<T>,
    private val mapGet: (T) -> R,
    private val mapSet: (R) -> T,
) : PreferenceStateFlow<R> {

    override val value: R get() = mapGet(preference.get())

    /** See [PreferenceStateFlowImpl.cachedReplay]: no new list when the value did not change. */
    @Volatile
    private var cachedReplay: List<R>? = null

    override val replayCache: List<R>
        get() {
            val current = value
            val cached = cachedReplay

            if (cached != null && cached[0] == current) return cached

            return listOf(current).also { cachedReplay = it }
        }

    @Suppress("UNCHECKED_CAST")
    override suspend fun collect(collector: FlowCollector<R>): Nothing {
        // See PreferenceStateFlowImpl: re-subscribing immediately after a Flow that
        // completed spins a CPU core for nothing, and a fixed 250 ms pause still kept a dead
        // backend at 4 Hz forever - the pause grows up to a second.
        var pauseMs = RESUBSCRIBE_DELAY_MIN_MS
        var warned = false

        while (true) {
            preference.asFlow().map(mapGet).collect(collector)

            if (!warned) {
                warned = true

                Log.w(TAG, "preference flow completed, re-subscribing with a growing delay")
            }

            delay(pauseMs)

            pauseMs = (pauseMs * 2).coerceAtMost(RESUBSCRIBE_DELAY_MAX_MS)
        }
    }

    override fun set(value: R) {
        preference.set(mapSet(value))
    }

    private companion object {
        const val TAG = "PreferenceStateFlow"

        const val RESUBSCRIBE_DELAY_MIN_MS = 250L
        const val RESUBSCRIBE_DELAY_MAX_MS = 1_000L
    }
}

fun <T : Any, R : Any> Preference<T>.asMappedPreferenceStateFlow(
    mapGet: (T) -> R,
    mapSet: (R) -> T,
): PreferenceStateFlow<R> = MappedPreferenceStateFlowImpl(this, mapGet, mapSet)
