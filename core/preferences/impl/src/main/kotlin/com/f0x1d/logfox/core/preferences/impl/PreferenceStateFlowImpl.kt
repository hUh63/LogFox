package com.f0x1d.logfox.core.preferences.impl

import com.f0x1d.logfox.core.preferences.api.PreferenceStateFlow

import com.fredporciuncula.flow.preferences.Preference
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.FlowCollector

internal class PreferenceStateFlowImpl<T : Any>(private val preference: Preference<T>) : PreferenceStateFlow<T> {

    override val value: T get() = preference.get()

    override val replayCache: List<T> get() = listOf(value)

    @Suppress("UNCHECKED_CAST")
    override suspend fun collect(collector: FlowCollector<T>): Nothing {
        while (true) {
            // A cold preferences Flow that completed on its own used to be re-subscribed with
            // zero delay, which pinned a core at 100% for as long as anybody collected this
            // state flow. One short pause is enough to keep the value flowing without the
            // busy loop.
            preference.asFlow().collect(collector)

            delay(RESUBSCRIBE_DELAY_MS)
        }
    }

    override fun set(value: T) {
        preference.set(value)
    }

    private companion object {
        const val RESUBSCRIBE_DELAY_MS = 250L
    }
}

fun <T : Any> Preference<T>.asPreferenceStateFlow(): PreferenceStateFlow<T> = PreferenceStateFlowImpl(this)
