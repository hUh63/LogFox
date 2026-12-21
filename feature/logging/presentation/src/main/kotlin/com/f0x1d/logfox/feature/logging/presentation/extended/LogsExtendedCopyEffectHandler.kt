package com.f0x1d.logfox.feature.logging.presentation.extended

import com.f0x1d.logfox.core.di.DefaultDispatcher
import com.f0x1d.logfox.core.tea.EffectHandler
import com.f0x1d.logfox.feature.logging.api.domain.FormatLogLineUseCase
import com.f0x1d.logfox.feature.logging.api.domain.GetSelectedLogLinesFlowUseCase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import javax.inject.Inject

internal class LogsExtendedCopyEffectHandler @Inject constructor(
    private val getSelectedLogLinesFlowUseCase: GetSelectedLogLinesFlowUseCase,
    private val formatLogLineUseCase: FormatLogLineUseCase,
    @DefaultDispatcher private val defaultDispatcher: CoroutineDispatcher,
) : EffectHandler<LogsExtendedCopySideEffect, LogsExtendedCopyCommand> {

    override suspend fun handle(
        effect: LogsExtendedCopySideEffect,
        onCommand: suspend (LogsExtendedCopyCommand) -> Unit,
    ) {
        when (effect) {
            is LogsExtendedCopySideEffect.LoadSelectedLines -> {
                getSelectedLogLinesFlowUseCase()
                    .map { lines ->
                        // One formatting call for the whole list takes a single snapshot of the
                        // display settings; the single-line overload read ~8 preferences per
                        // line, i.e. tens of thousands of reads per update on a large selection,
                        // and the selection flow emits several times a second while the buffer
                        // is full. The text is streamed into one pre-sized buffer: building a
                        // list of every formatted line first doubled the memory of the result.
                        formatLogLineUseCase.formatText(lines)
                    }
                    // The same selection re-emitted (a tick that evicted an unrelated line)
                    // must not push a multi-megabyte string through the UI again.
                    .distinctUntilChanged()
                    .flowOn(defaultDispatcher)
                    .collect { text ->
                        try {
                            onCommand(LogsExtendedCopyCommand.TextLoaded(text))
                        } catch (cancellation: CancellationException) {
                            throw cancellation
                        } catch (throwable: Throwable) {
                            // One bad emission must not end the only collector of the screen
                            throwable.printStackTrace()
                        }
                    }
            }
        }
    }
}
