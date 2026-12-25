package com.f0x1d.logfox.feature.preferences.impl.base

import com.fredporciuncula.flow.preferences.Preference
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow

/**
 * Wraps a [Preference] whose underlying SharedPreferences entry is covered by a one-shot
 * migration that must complete before any read or write reaches that entry.
 *
 * Constructing this wrapper performs zero disk I/O and never touches SharedPreferences. Once
 * [isMigrated] is true, [get] and [set] hit the in-memory value directly without locks or I/O.
 */
internal class LazyMigratedPreference<T>(
    private val delegate: () -> Preference<T>,
    private val isMigrated: () -> Boolean,
    private val migrateBlocking: () -> Unit,
    private val migrateSuspend: suspend () -> Unit,
) : Preference<T> {

    override val key: String get() = delegate().key

    override val defaultValue: T get() = delegate().defaultValue

    override fun get(): T {
        if (!isMigrated()) migrateBlocking()
        return delegate().get()
    }

    override fun set(value: T) {
        if (!isMigrated()) migrateBlocking()
        delegate().set(value)
    }

    override suspend fun setAndCommit(value: T): Boolean {
        if (!isMigrated()) migrateSuspend()
        return delegate().setAndCommit(value)
    }

    override fun isSet(): Boolean {
        if (!isMigrated()) migrateBlocking()
        return delegate().isSet()
    }

    override fun isNotSet(): Boolean {
        if (!isMigrated()) migrateBlocking()
        return delegate().isNotSet()
    }

    override fun delete() {
        if (!isMigrated()) migrateBlocking()
        delegate().delete()
    }

    override suspend fun deleteAndCommit(): Boolean {
        if (!isMigrated()) migrateSuspend()
        return delegate().deleteAndCommit()
    }

    override fun asFlow(): Flow<T> = flow {
        if (!isMigrated()) migrateSuspend()
        emitAll(delegate().asFlow())
    }

    override fun asCollector(): FlowCollector<T> = FlowCollector<T> { value ->
        set(value)
    }

    override fun asSyncCollector(throwOnFailure: Boolean): FlowCollector<T> = FlowCollector<T> { value ->
        val committed = setAndCommit(value)
        if (!committed && throwOnFailure) {
            throw IllegalStateException("Failed to commit preference $key")
        }
    }
}
