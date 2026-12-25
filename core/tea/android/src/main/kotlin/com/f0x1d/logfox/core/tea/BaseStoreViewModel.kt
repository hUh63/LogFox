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
    // Main is the wrong default: a mapper for a screen with thousands of rows rebuilds every
    // item on each state change, and the whole point of mapping off the store is that this does
    // not block input. Mappers are pure data transforms (no Context/resources), so Default is
    // safe; a caller that needs a specific thread can still pass one.
    viewStateMappingDispatcher: CoroutineDispatcher = Dispatchers.Default,
    sideEffectPersistenceNamespace: String? = null,
    // Screens with thousands of rows (the log list) keep paying the mapping cost in the
    // background even though nothing renders: WhileSubscribed stops that work while the view
    // is gone. Screens whose state is read synchronously right after creation keep Eagerly.
    viewStateSharingStarted: SharingStarted = SharingStarted.Eagerly,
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
        // StateFlow already conflates: a slow mapper makes the collector skip intermediate
        // values instead of queueing them.
        .map { mapState(it) }
        .flowOn(viewStateMappingDispatcher)
        .stateIn(
            scope = viewModelScope,
            started = viewStateSharingStarted,
            initialValue = mapState(initialState),
        )
    val sideEffects: Flow<SideEffect> = store.sideEffects

    init {
        // Each (effect, handler) pair gets its own coroutine. Handlers like LoadLogs / LoadCrashes
        // / ObservePreferences never return (they collect a Flow), so running them sequentially
        // in one coroutine starves every handler after the first one: the crashes search and the
        // details wrap/font-size/blacklist observers never start. `Store.send` keeps its ordered
        // per-command pipeline for ordered command pipelines (stop -> cancel -> exit); startup
        // observers must be concurrent and isolated so one failing observer cannot kill the rest.
        if (initialSideEffects.isNotEmpty() && effectHandlers.isNotEmpty()) {
            for (effect in initialSideEffects) {
                for (handler in effectHandlers) {
                    viewModelScope.launch {
                        try {
                            handler.handle(effect) { cmd ->
                                withContext(Dispatchers.Main.immediate) {
                                    send(cmd)
                                }
                            }
                        } catch (throwable: Throwable) {
                            if (throwable is CancellationException) throw throwable

                            // Route through the Store's error handler instead of letting a
                            // startup failure escape viewModelScope and crash the process.
                            store.reportError(throwable)
                        }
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
