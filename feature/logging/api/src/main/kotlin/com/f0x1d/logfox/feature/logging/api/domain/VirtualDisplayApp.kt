package com.f0x1d.logfox.feature.logging.api.domain

/**
 * An app that can be launched on the hidden virtual display.
 *
 * [component] is the resolved launcher entry (`package/activity`) so the launcher on the
 * display does not need to run intent resolution itself - it goes straight through
 * [VirtualDisplayAction.Start].
 */
data class VirtualDisplayApp(
    val packageName: String,
    val label: String,
    val component: String,
)
