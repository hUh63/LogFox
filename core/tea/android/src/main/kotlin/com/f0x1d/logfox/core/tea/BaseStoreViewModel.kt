package com.f0x1d.logfox.core.tea

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

abstract class BaseStoreViewModel<ViewState, State, Command, SideEffect>(
    initialState: State,
    reducer: Reducer<State, Command, SideEffect>,
    effectHandlers: List<EffectHandler<SideEffect, Command>>,
    private val viewStateMapper: ViewStateMapper<State, ViewState>,
    initialSideEffects: List<SideEffect> = emptyList(),
    viewStateMappingDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    sideEffectPersistenceNamespace: String? = null,
) : ViewModel() {

    // Passed in the constructor (not an overridable property) because the Store is built
    // while the subclass is still being constructed: an override would read unset fields
    private val store = Store(
        initialState = initialState,
        reducer = reducer,
        effectHandlers = effectHandlers,
        scope = viewModelScope,
        persistence = SideEffectPersistenceProvider.forNamespace(
            sideEffectPersistenceNamespace ?: javaClass.name,
        ),
        restorePersisted = { persisted -> restorePersistedSideEffect(persisted) },
    )

    /**
     * Rebuilds a [PersistableSideEffect] that was queued before the process was killed.
     * Return null to drop it. Called once, after the screen subscribes for the first time,
     * so the ViewModel's dependencies are fully initialised.
     */
    protected open fun restorePersistedSideEffect(persisted: PersistedSideEffect): SideEffect? = null

    private val lastMappedState = AtomicReference<ViewState?>(null)

    private fun mapState(state: State): ViewState {
        val mapped = try {
            viewStateMapper.map(state)
        } catch (throwable: Throwable) {
            if (throwable is CancellationException) throw throwable

            // stateIn's collector dies on the first exception and the StateFlow keeps its
            // LAST value forever. From the user's point of view the screen is frozen:
            // level buttons and every other command still reach the Store (and produce
            // snackbars), but render() is never called again and the list never changes.
            Log.e("LogFoxStore", "viewStateMapper failed; keeping the flow alive", throwable)
            lastMappedState.get() ?: throw throwable
        }
        lastMappedState.set(mapped)
        return mapped
    }

    /**
     * Raw domain state, updated synchronously by the store. Click handlers that must react
     * immediately read this instead of [state]: the mapped view state is computed off the
     * main thread and lags behind when the mapper is slow (thousands of log lines).
     */
    val domainState: StateFlow<State> get() = store.state

    val state: StateFlow<ViewState> = store.state
        // The mapper formats every visible log line. With a live log stream (a new batch
        // every ~50 ms) it cannot keep up, so the mapped state fell seconds behind and a
        // level tap / a fresh line only showed up much later - or never, when the queue kept
        // growing. Conflating keeps only the newest state instead of processing all of them.
        .conflate()
        .map { mapState(it) }
        .flowOn(viewStateMappingDispatcher)
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = mapState(initialState),
        )
    val sideEffects: Flow<SideEffect> = store.sideEffects

    init {
        initialSideEffects.forEach { effect ->
            effectHandlers.forEach { handler ->
                viewModelScope.launch {
                    try {
                        handler.handle(effect) { cmd ->
                            withContext(Dispatchers.Main.immediate) {
                                send(cmd)
                            }
                        }
                    } catch (throwable: Throwable) {
                        if (throwable is CancellationException) throw throwable

                        // These run outside Store.send, so a failure here (e.g.
                        // ForegroundServiceStartNotAllowedException when the app is in
                        // background) escaped viewModelScope and crashed the process
                        throwable.printStackTrace()
                    }
                }
            }
        }
    }

    fun send(command: Command) {
        store.send(command)
    }

    override fun onCleared() {
        super.onCleared()
        store.cancel()
    }
}
