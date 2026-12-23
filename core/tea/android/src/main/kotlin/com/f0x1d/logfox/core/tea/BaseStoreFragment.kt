package com.f0x1d.logfox.core.tea

import android.os.Bundle
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.viewbinding.ViewBinding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * Base Fragment for TEA architecture with ViewBinding support.
 *
 * Features:
 * - Automatic state collection via [render]
 * - Automatic side effect handling via [handleSideEffect]
 * - ViewBinding lifecycle management
 * - Convenience [send] method for dispatching commands
 *
 * @param VB ViewBinding type for this fragment
 * @param ViewState presentation state type rendered by this fragment
 * @param State internal domain state type managed by the store
 * @param Command user actions or system events that can modify state
 * @param SideEffect side effects for UI actions (navigation, toasts) or business logic
 * @param VM ViewModel type extending [BaseStoreViewModel]
 */
abstract class BaseStoreFragment<
    VB : ViewBinding,
    ViewState,
    State,
    Command,
    SideEffect,
    VM : BaseStoreViewModel<ViewState, State, Command, SideEffect>,
    > : Fragment() {

    private companion object {
        private const val TAG = "BaseStoreFragment"
    }

    private var _binding: VB? = null
    protected val binding: VB get() = _binding!!

    /**
     * The binding while this view exists, null between `onDestroyView` and the next `onCreateView`.
     *
     * Code that runs after a suspension (a coroutine resuming after its view was destroyed by a
     * rotation or a navigation) must test this instead of using [binding]:
     * `isAdded` is still true in that window while `_binding` is already null, and the `!!` in
     * [binding] then threw a NullPointerException (as a synthetic `getClass()` cast check).
     */
    protected val bindingOrNull: VB? get() = _binding

    /**
     * Set when [inflateBinding] threw. A layout mistake (`You must supply a layout_width
     * attribute` and friends) used to propagate through FragmentManager on the main thread and
     * close the whole app right after launch; now only this screen is replaced by an error view.
     */
    private var inflateFailed: Boolean = false

    /**
     * The ViewModel for this fragment. Should be obtained via `by viewModels()` or similar.
     */
    protected abstract val viewModel: VM

    /**
     * Create the ViewBinding for this fragment.
     */
    abstract fun inflateBinding(inflater: LayoutInflater, container: ViewGroup?): VB

    /**
     * Render state to UI. Called on every state change.
     * Must be idempotent - same state = same UI.
     */
    abstract fun render(state: ViewState)

    /**
     * Handle side effects (navigation, snackbars, etc.)
     * Called for ALL side effects - ignore those not relevant to UI.
     * Business logic side effects are handled by EffectHandlers.
     */
    abstract fun handleSideEffect(sideEffect: SideEffect)

    /**
     * Called after view is created but before state collection starts.
     * Override to set up views, click listeners, etc.
     */
    protected open fun VB.onViewCreated(view: View, savedInstanceState: Bundle?) = Unit

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        // A previous inflation may have failed; a later onCreateView must start clean, with
        // no stale binding and no stale failure flag blocking state/effect collection.
        inflateFailed = false
        _binding = null

        return try {
            _binding = inflateBinding(inflater, container)
            binding.root
        } catch (t: Throwable) {
            // One broken layout must not take the rest of the app down with it
            inflateFailed = true
            _binding = null
            Log.e(TAG, "failed to inflate the view of ${this::class.java.simpleName}", t)

            fallbackView(inflater, container, t)
        }
    }

    private fun fallbackView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        error: Throwable,
    ): View {
        val context = container?.context ?: inflater.context

        return TextView(context).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )

            val padding = (16 * resources.displayMetrics.density).toInt()
            setPadding(padding, padding, padding, padding)

            text = "This screen could not be loaded.\n\n" +
                "${error.javaClass.simpleName}: ${error.message}"
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        // Nothing below can run without a binding: the fallback view has no state or effects
        if (inflateFailed) return

        binding.onViewCreated(view, savedInstanceState)

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                // One throwing render/handler used to cancel these collectors, and the
                // screen silently stopped updating (or stopped reacting to every action)
                // for the rest of its lifetime
                launch { viewModel.state.collect { state -> guard { render(state) } } }
                launch { viewModel.sideEffects.collect { effect -> guard { handleSideEffect(effect) } } }
            }
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    /**
     * Convenience method to send commands to ViewModel.
     */
    protected fun send(command: Command) {
        viewModel.send(command)
    }

    /**
     * Dialog callbacks outlive the fragment instance (a rotation re-creates it), so they
     * resolve the CURRENT instance through the context and submit through this method.
     * Calling send() on the captured old instance throws: it is already detached.
     */
    fun submit(command: Command) {
        viewModel.send(command)
    }

    private inline fun guard(block: () -> Unit) {
        try {
            block()
        } catch (throwable: Throwable) {
            if (throwable is CancellationException) throw throwable

            throwable.printStackTrace()
        }
    }
}
