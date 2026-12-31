package com.f0x1d.logfox.core.tea

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class Store<State, Command, SideEffect>(
    initialState: State,
    private val reducer: Reducer<State, Command, SideEffect>,
    private val effectHandlers: List<EffectHandler<SideEffect, Command>>,
    private val scope: CoroutineScope,
    private val onError: (Throwable) -> Unit = { it.printStackTrace() },
    private val persistence: SideEffectPersistence? = null,
    private val restorePersisted: ((PersistedSideEffect) -> SideEffect?)? = null,
) {
    private val _state = MutableStateFlow(initialState)
    val state: StateFlow<State> = _state.asStateFlow()

    private data class Envelope<T>(val effect: T, val reliable: Boolean)

    private val uiLock = Any()

    // Effects are delivered at most once: an effect leaves the queue before it is emitted,
    // so the recreated view never repeats a navigation/toast that the old view already ran.
    // Reliable effects (ReliableSideEffect) wait in the queue until a view consumes them;
    // volatile ones are dropped while nobody listens — that is what prevents the stale
    // batch of one-shot events that used to be replayed after a rotation.
    private val pendingEffects = ArrayDeque<Envelope<SideEffect>>()
    private val uiWakeUp = Channel<Unit>(Channel.UNLIMITED)
    private var activeCollectors = 0

    // Mirrors the reliable effects that implement PersistableSideEffect. Written on every
    // change so a process death while the view is stopped cannot lose the result the user is
    // waiting for. Cleared when nobody listens for too long (see MAX_PERSISTED_AGE_MS).
    private val persisted = ArrayList<PersistedSideEffect>()
    private var persistedRestored = false

    init {
        val storage = persistence
        if (storage != null) {
            runCatching {
                val now = System.currentTimeMillis()
                val loaded = storage.loadAll()
                val fresh = loaded
                    .filter { now - it.savedAt <= MAX_PERSISTED_AGE_MS }
                    .takeLast(MAX_PERSISTED_EFFECTS)

                persisted.addAll(fresh)

                // Only rewrite when trimming actually dropped something. A failed load must
                // never call replaceAll() with an empty list, or the disk queue is wiped.
                if (fresh.size != loaded.size) {
                    persistLocked()
                }
            }.onFailure(onError)
        }
    }

    val sideEffects: Flow<SideEffect> = flow {
        synchronized(uiLock) {
            activeCollectors++

            // Anything left by a previous subscription is stale for the volatile kind
            pendingEffects.removeAll { !it.reliable }

            // Restored once per process, after the screen is actually on screen: the effect
            // handlers of this ViewModel are alive by then, and the navigation controller is
            // ready to act on a navigation effect.
            if (!persistedRestored) {
                persistedRestored = true

                val restored: List<Pair<PersistedSideEffect, Envelope<SideEffect>>> =
                    persisted.mapNotNull { item ->
                        // Items this screen cannot rebuild (older version, removed feature)
                        // are dropped instead of being kept around until the TTL expires
                        val effect: SideEffect = runCatching {
                            restorePersisted?.invoke(item)
                        }.getOrNull() ?: return@mapNotNull null

                        item to Envelope(effect, reliable = true)
                    }

                persisted.clear()
                restored.forEach { (item, envelope) ->
                    persisted.add(item)
                    pendingEffects.addLast(envelope)
                }

                persistLocked()
            }
        }

        wakeUpCollectors()

        try {
            while (true) {
                val envelope = synchronized(uiLock) { pendingEffects.pollFirst() }

                if (envelope == null) {
                    // receive() throws when cancel() closes the channel; the flow must end
                    // quietly instead of failing the collector
                    if (uiWakeUp.receiveCatching().isClosed) break

                    continue
                }

                emit(envelope.effect)

                // Only after delivery: a collector cancelled during emit() means the effect
                // was not delivered, so it must stay persisted for the next visit
                forgetPersisted(envelope.effect)
            }
        } finally {
            synchronized(uiLock) {
                activeCollectors--

                if (activeCollectors == 0) {
                    pendingEffects.removeAll { !it.reliable }
                }
            }
        }
    }

    private val jobs = ConcurrentHashMap<String, Job>()

    private val sendLock = Any()

    /** Set by [cancel]; after that no command or UI/persisted side effect may be emitted. */
    @Volatile
    private var cancelled: Boolean = false

    /** Routes a failure through this Store's configured error handler. */
    fun reportError(throwable: Throwable) {
        onError(throwable)
    }

    fun send(command: Command) {
        if (cancelled) return

        // send() runs from the UI and from effect handlers that may resume on another
        // dispatcher. Reading _state.value, reducing and writing it back is not atomic, so
        // two concurrent commands could both start from the same state and the later write
        // discarded the earlier command's state change together with its side effects
        val result = synchronized(sendLock) {
            val reduced = try {
                reducer.reduce(_state.value, command)
            } catch (throwable: Throwable) {
                if (throwable is CancellationException) throw throwable

                // A single bad command must not take the whole screen down. The reducer is
                // pure, so we can keep the previous state and just report the failure.
                onError(throwable)
                return
            }

            _state.value = reduced.state

            reduced
        }

        result.sideEffects.forEach(::enqueueUiEffect)

        // Nothing to run: skip the UUID allocation, the lazy job and the jobs map churn.
        // A large share of the commands (toggles, scroll/state-only reducers) emit no effect.
        if (result.sideEffects.isEmpty()) return

        if (effectHandlers.isEmpty()) return

        val jobId = UUID.randomUUID().toString()
        // One effect after another, in order. Each side effect used to get its own coroutine,
        // so "stop the collection -> cancel updates -> exit the terminal" ran concurrently and
        // the terminal could be torn down while the stop script was still in flight (a
        // reducer that emits several effects documents them as an ordered pipeline).
        // LAZY: with Main.immediate a non-suspending handler ran to completion before the job
        // was registered, so its finally removed nothing and the finished job stayed in
        // `jobs` forever.
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                for (sideEffect in result.sideEffects) {
                    for (handler in effectHandlers) {
                        try {
                            handler.handle(sideEffect) { cmd ->
                                withContext(Dispatchers.Main) {
                                    send(cmd)
                                }
                            }
                        } catch (throwable: Throwable) {
                            if (throwable is CancellationException) throw throwable

                            // Without this a single failing effect silently killed the handler
                            // chain for the rest of the screen's lifetime.
                            onError(throwable)
                        }
                    }
                }
            } finally {
                jobs.remove(jobId)
            }
        }
        jobs[jobId] = job
        job.start()
    }

    private fun enqueueUiEffect(sideEffect: SideEffect) {
        if (cancelled) return

        val reliable = sideEffect is ReliableSideEffect

        synchronized(uiLock) {
            if (cancelled) return

            // A volatile effect with no listener is stale by definition
            if (!reliable && activeCollectors == 0) return

            if (pendingEffects.size >= MAX_PENDING_EFFECTS) {
                // Prefer dropping a volatile effect: reliable ones carry user intent.
                // java.util.ArrayDeque has no removeAt, so remove by identity
                val victim = pendingEffects.firstOrNull { !it.reliable }

                if (victim != null) {
                    pendingEffects.remove(victim)
                } else {
                    pendingEffects.removeFirst()
                }
            }

            pendingEffects.addLast(Envelope(sideEffect, reliable))

            if (reliable && sideEffect is PersistableSideEffect && persistence != null) {
                val item = PersistedSideEffect(
                    key = sideEffect.persistedKey,
                    args = sideEffect.persistedArgs,
                    savedAt = System.currentTimeMillis(),
                )

                if (item.key.isNotEmpty()) {
                    persisted.removeAll { it.key == item.key }
                    persisted.add(item)

                    while (persisted.size > MAX_PERSISTED_EFFECTS) {
                        persisted.removeAt(0)
                    }

                    persistLocked()
                }
            }
        }

        wakeUpCollectors()
    }

    private fun forgetPersisted(effect: SideEffect) {
        if (cancelled) return
        if (persistence == null) return
        if (effect !is PersistableSideEffect) return

        synchronized(uiLock) {
            if (persisted.removeAll { it.key == effect.persistedKey }) {
                persistLocked()
            }
        }
    }

    private fun persistLocked() {
        val storage = persistence ?: return

        runCatching { storage.replaceAll(persisted.toList()) }.onFailure(onError)
    }

    private fun wakeUpCollectors() {
        // One wake-up per listener: a single token would leave the others sleeping
        val collectors = synchronized(uiLock) { activeCollectors }

        repeat(collectors) { uiWakeUp.trySend(Unit) }
    }

    fun cancel() {
        cancelled = true

        synchronized(uiLock) {
            pendingEffects.clear()
        }

        jobs.values.forEach { it.cancel() }
        jobs.clear()

        uiWakeUp.close()
        effectHandlers.forEach { it.close() }
    }

    private companion object {
        const val MAX_PENDING_EFFECTS = 128
        const val MAX_PERSISTED_EFFECTS = 8
        // A day, not a week: the restored effect is a report about something the user did
        // before leaving, and popping yesterday's "export failed" out of nowhere is noise
        const val MAX_PERSISTED_AGE_MS = 24L * 60 * 60 * 1000
    }
}
