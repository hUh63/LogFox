package com.f0x1d.logfox.feature.logging.presentation.dmesg

internal sealed interface DmesgSideEffect {
    // Business logic side effect - handled by EffectHandler
    data object Load : DmesgSideEffect
}
