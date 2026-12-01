package com.f0x1d.logfox.feature.logging.presentation.dmesg

import com.f0x1d.logfox.core.di.DefaultDispatcher
import com.f0x1d.logfox.core.tea.EffectHandler
import com.f0x1d.logfox.feature.logging.api.domain.LoadDmesgLogsUseCase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import javax.inject.Inject

internal class DmesgEffectHandler @Inject constructor(
    private val loadDmesgLogsUseCase: LoadDmesgLogsUseCase,
    @DefaultDispatcher private val defaultDispatcher: CoroutineDispatcher,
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
                    .onSuccess { lines ->
                        val text = withContext(defaultDispatcher) {
                            lines.joinToString("\n") { line -> line.originalContent }
                        }

                        onCommand(DmesgCommand.Loaded(text))
                    }
                    .onFailure { throwable ->
                        if (throwable is CancellationException) throw throwable

                        onCommand(
                            DmesgCommand.Failed(
                                throwable.localizedMessage ?: throwable.javaClass.simpleName,
                            ),
                        )
                    }
            }
        }
    }
}
