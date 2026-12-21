package com.f0x1d.logfox.mcp.impl

import com.google.gson.JsonObject
import java.util.concurrent.atomic.AtomicReference

/**
 * Process-wide pointer to the running server's metrics.
 *
 * The `server_diagnostics` tool is created with the other tools, before any server instance
 * exists, and it must not own a second copy of the request counters (two sources of truth drift
 * apart on the first fix). [McpHttpServer] therefore binds the function that builds the same
 * `/health` payload on `start()` and drops it on `stop()`; the tool reads through it.
 *
 * Binding is keyed by owner so an old instance being stopped can never clear the binding of the
 * instance that replaced it (a restart creates a new server while the old one's `stop()` may
 * still be running).
 */
internal object McpRuntimeStats {

    private class Binding(val owner: Any, val provider: suspend () -> JsonObject)

    private val binding = AtomicReference<Binding?>(null)

    fun bind(owner: Any, provider: suspend () -> JsonObject) {
        binding.set(Binding(owner, provider))
    }

    fun unbind(owner: Any) {
        val current = binding.get() ?: return

        if (current.owner === owner) binding.compareAndSet(current, null)
    }

    /** The running server's metrics, or `null` when no server is running. */
    suspend fun snapshot(): JsonObject? = binding.get()?.provider?.invoke()

    /** True when a server is bound (used by diagnostics to say "not running" instead of failing). */
    fun isBound(): Boolean = binding.get() != null
}
