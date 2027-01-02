package com.f0x1d.logfox.mcp.impl

import kotlinx.coroutines.CancellationException

/**
 * [runCatching] for a block that contains suspension points.
 *
 * Plain `runCatching` catches [CancellationException] too: inside a cancelled request (client
 * disconnected, server stopping, timeout firing) it turns the cancellation into a `Result.failure`
 * and lets the caller answer with a fabricated fallback value instead of propagating the
 * cancellation. Every MCP probe and lookup whose failure is tolerable must use this variant.
 */
internal suspend inline fun <T> runCatchingCancellable(crossinline block: suspend () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (throwable: Throwable) {
        Result.failure(throwable)
    }
