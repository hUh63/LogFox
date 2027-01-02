package com.f0x1d.logfox.feature.logging.impl.domain

import com.f0x1d.logfox.core.di.IODispatcher
import com.f0x1d.logfox.feature.logging.api.domain.GetLogcatBufferSizesUseCase
import com.f0x1d.logfox.feature.logging.api.domain.SetLogcatBufferSizeUseCase
import com.f0x1d.logfox.feature.logging.api.exception.LogcatBufferException
import com.f0x1d.logfox.feature.logging.api.exception.LogcatBufferFailure
import com.f0x1d.logfox.feature.terminals.api.base.Terminal
import com.f0x1d.logfox.feature.terminals.api.base.TerminalType
import com.f0x1d.logfox.feature.terminals.api.domain.GetSelectedTerminalUseCase
import com.f0x1d.logfox.feature.terminals.api.domain.ResolvePrivilegedTerminalUseCase
import com.f0x1d.logfox.feature.terminals.api.model.TerminalResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.util.Locale
import javax.inject.Inject
import kotlin.math.abs

private class Readback(val sizes: Map<String, Int>, val errors: List<String> = emptyList())

private fun looksLikePermission(text: String): Boolean = text.isNotEmpty() && (
    text.contains("permission", ignoreCase = true) ||
        text.contains("denied", ignoreCase = true) ||
        text.contains("not permitted", ignoreCase = true) ||
        text.contains("operation not allowed", ignoreCase = true) ||
        text.contains("eperm", ignoreCase = true) ||
        text.contains("eacces", ignoreCase = true) ||
        text.contains("avc: denied", ignoreCase = true)
    )

private fun TerminalResult.readableError(): String = errorOutput.trim()
    .ifEmpty { output.trim() }
    .ifEmpty { "logcat -G failed with exit code $exitCode" }

private fun Readback.detail(): String = errors.filter { it.isNotBlank() }.distinct().joinToString("; ")

/**
 * Resizes logcat's ring buffers and verifies the result by reading the sizes back.
 *
 * Device logcat implementations differ in how `-G` behaves: on AOSP `logcat -G <size>` resizes
 * the buffers as a group, while several vendors only honour `logcat -b <name> -G <size>` per
 * buffer (and some accept one form while silently ignoring the other). The previous code ran a
 * single `logcat -b main,system,crash -G ...` and failed the whole operation if any of the three
 * did not match - which is why resizing looked broken on devices where only some buffers follow
 * the argument. Now the global form runs first, every buffer still at its old size gets its own
 * `-b <name> -G`, and the result is the sizes read back afterwards.
 */
internal class SetLogcatBufferSizeUseCaseImpl @Inject constructor(
    private val getSelectedTerminalUseCase: GetSelectedTerminalUseCase,
    private val getLogcatBufferSizesUseCase: GetLogcatBufferSizesUseCase,
    private val resolvePrivilegedTerminalUseCase: ResolvePrivilegedTerminalUseCase,
    @IODispatcher private val ioDispatcher: CoroutineDispatcher,
) : SetLogcatBufferSizeUseCase {

    override suspend fun invoke(
        buffers: List<String>,
        sizeKiB: Int,
    ): Result<Map<String, Int>> = withContext(ioDispatcher) {
        if (sizeKiB <= 0) {
            return@withContext Result.failure(IllegalArgumentException("Size must be positive: $sizeKiB KiB"))
        }

        runCatching {
            val terminal = resolvePrivilegedTerminalUseCase.resolve(getSelectedTerminalUseCase())
            val before = getLogcatBufferSizesUseCase().getOrThrow()

            val requested = buffers.map { it.trim().lowercase(Locale.ROOT) }
                .filter { it.isNotEmpty() }
                .distinct()

            val wantsAll = requested.isEmpty() || "all" in requested
            val targets = if (wantsAll) {
                before.keys.toList()
            } else {
                requested.filter { before.containsKey(it) }.ifEmpty { before.keys.toList() }
            }

            fun allAtTarget(map: Map<String, Int>): Boolean = targets.all { name ->
                val size = map[name] ?: return@all false

                abs(size - sizeKiB) <= SetLogcatBufferSizeUseCase.TOLERANCE_KIB
            }

            if (targets.isEmpty() || allAtTarget(before)) {
                return@runCatching before
            }

            val sizeArg = "${sizeKiB}K"
            val errors = ArrayList<String>()

            // 1. Global resize (`logcat -G <size>`): works on AOSP and on devices where the
            //    buffer mask of `-b a,b,c` is not understood by `-G`
            executeCommand(terminal, errors, "logcat", "-G", sizeArg)

            var after = readBack(errors)
            var current = after.sizes.ifEmpty { before }

            // 2. Per-buffer resize for everything that did not follow the global command
            for (name in targets) {
                val size = current[name] ?: continue

                if (abs(size - sizeKiB) <= SetLogcatBufferSizeUseCase.TOLERANCE_KIB) continue

                executeCommand(terminal, errors, "logcat", "-b", name, "-G", sizeArg)
            }

            val finalRead = readBack(errors)
            if (finalRead.sizes.isNotEmpty()) {
                after = finalRead
                current = finalRead.sizes
            } else {
                after = Readback(current, finalRead.errors)
            }

            if (allAtTarget(current)) {
                return@runCatching current
            }

            val mismatched = targets.mapNotNull { name ->
                current[name]?.takeIf { abs(it - sizeKiB) > SetLogcatBufferSizeUseCase.TOLERANCE_KIB }
                    ?.let { "$name: $it KiB" }
            }

            val detail = after.detail().ifEmpty {
                "requested $sizeKiB KiB, got ${mismatched.joinToString(", ").ifEmpty { "no buffer reported" }}"
            }

            val permission = looksLikePermission(detail) ||
                (terminal.type == TerminalType.Default && mismatched.size == targets.size)

            throw LogcatBufferException(
                if (permission) LogcatBufferFailure.PERMISSION else LogcatBufferFailure.OTHER,
                detail,
            )
        }.onFailure { throwable ->
            if (throwable is CancellationException) throw throwable
            Timber.w(throwable, "Setting the logcat buffer size to %d KiB failed", sizeKiB)
        }
    }

    private suspend fun executeCommand(
        terminal: Terminal,
        errors: MutableList<String>,
        vararg command: String,
    ) {
        val result = try {
            terminal.executeNow(*command)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (throwable: Throwable) {
            errors.add(throwable.message ?: throwable.javaClass.simpleName)

            return
        }

        if (!result.isSuccessful || result.errorOutput.isNotBlank()) {
            errors.add(result.readableError())
        }
    }

    private suspend fun readBack(errors: List<String>): Readback = try {
        Readback(getLogcatBufferSizesUseCase().getOrThrow(), errors.toList())
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (throwable: Throwable) {
        Readback(emptyMap(), errors + (throwable.message ?: throwable.javaClass.simpleName))
    }
}
