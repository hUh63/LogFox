package com.f0x1d.logfox.core.preferences.impl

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

    override val replayCache: List<R> get() = listOf(value)

    @Suppress("UNCHECKED_CAST")
    override suspend fun collect(collector: FlowCollector<R>): Nothing {
        while (true) {
            // See PreferenceStateFlowImpl: re-subscribing immediately after a Flow that
            // completed spins a CPU core for nothing.
            preference.asFlow().map(mapGet).collect(collector)

            delay(RESUBSCRIBE_DELAY_MS)
        }
    }

    override fun set(value: R) {
        preference.set(mapSet(value))
    }

    private companion object {
        const val RESUBSCRIBE_DELAY_MS = 250L
    }
}

fun <T : Any, R : Any> Preference<T>.asMappedPreferenceStateFlow(
    mapGet: (T) -> R,
    mapSet: (R) -> T,
): PreferenceStateFlow<R> = MappedPreferenceStateFlowImpl(this, mapGet, mapSet)
