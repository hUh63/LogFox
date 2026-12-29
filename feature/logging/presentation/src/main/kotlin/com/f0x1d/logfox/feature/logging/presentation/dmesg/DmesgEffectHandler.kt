package com.f0x1d.logfox.feature.logging.presentation.dmesg

import android.content.Context
import com.f0x1d.logfox.core.tea.EffectHandler
import com.f0x1d.logfox.feature.logging.api.domain.LoadDmesgLogsUseCase
import com.f0x1d.logfox.feature.logging.api.exception.DmesgUnavailableException
import com.f0x1d.logfox.feature.logging.api.exception.DmesgUnavailableReason
import com.f0x1d.logfox.feature.strings.Strings
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import timber.log.Timber
import javax.inject.Inject

internal class DmesgEffectHandler @Inject constructor(
    private val loadDmesgLogsUseCase: LoadDmesgLogsUseCase,
    @ApplicationContext private val context: Context,
) : EffectHandler<DmesgSideEffect, DmesgCommand> {

    override suspend fun handle(
        effect: DmesgSideEffect,
        onCommand: suspend (DmesgCommand) -> Unit,
    ) {
        when (effect) {
            is DmesgSideEffect.Load -> {
                // runCatching on purpose: a missing `dmesg` binary, a denied su prompt or a
                // huge dump must all turn into a message, not into a dead page
                runCatching { loadDmesgLogsUseCase() }
                    .onSuccess { lines -> onCommand(DmesgCommand.Loaded(lines)) }
                    .onFailure { throwable ->
                        if (throwable is CancellationException) throw throwable

                        Timber.w(throwable, "Failed to read the kernel ring buffer")

                        onCommand(DmesgCommand.Failed(messageFor(throwable)))
                    }
            }
        }
    }

    /**
     * Turns the failure into something the user can act on.
     *
     * `dmesg` reports a missing capability as "dmesg: klogctl: Permission denied" on stderr;
     * that used to be rendered verbatim as a warning banner. The raw text stays in logcat.
     */
    private fun messageFor(throwable: Throwable): String = when {
        throwable is DmesgUnavailableException &&
            throwable.reason == DmesgUnavailableReason.SHELL_RESTRICTED ->
            context.getString(Strings.dmesg_shell_restricted)

        throwable is DmesgUnavailableException &&
            throwable.reason == DmesgUnavailableReason.PERMISSION ->
            context.getString(Strings.dmesg_permission_denied)

        throwable is DmesgUnavailableException &&
            throwable.reason == DmesgUnavailableReason.EMPTY ->
            context.getString(Strings.dmesg_empty)

        // Never show the raw reason enum ("OTHER"/"EMPTY") or a bare shell string: it looks
        // like an app bug and gives the user nothing to act on
        throwable is DmesgUnavailableException -> {
            val detail = throwable.message
                ?.takeIf { it.isNotBlank() && it != throwable.reason.name }
                ?: "failed"

            context.getString(Strings.dmesg_failed, detail)
        }

        else -> throwable.localizedMessage ?: throwable.javaClass.simpleName
    }
}
