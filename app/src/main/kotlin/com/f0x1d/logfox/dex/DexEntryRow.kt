package com.f0x1d.logfox.dex

/**
 * One row of the DEX browser.
 *
 * The screen shows four very different lists - classes, strings, API references, findings - and
 * they all render through this one shape, so there is one adapter and one row layout to keep in
 * sync instead of four.
 *
 * [copy] is what a tap puts on the clipboard (null when there is nothing worth copying).
 */
data class DexEntryRow(
    val title: String,
    val subtitle: String,
    val copy: String? = null,
)
