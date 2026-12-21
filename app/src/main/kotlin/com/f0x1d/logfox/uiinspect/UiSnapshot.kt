package com.f0x1d.logfox.uiinspect

/**
 * One `uiautomator dump` of the screen: the whole hierarchy as a flat list of nodes.
 *
 * [takenAt] is the wall clock of the dump and [rotation] the `rotation` attribute of the
 * `<hierarchy>` element (0/1/2/3), which tells the user whether the screen was being dumped
 * rotated - the bounds are in the rotated coordinate space, so an `input tap` built from them
 * is only valid for that rotation.
 */
data class UiSnapshot(
    val takenAt: Long,
    val rotation: Int,
    val nodes: List<UiNode>,
) {

    val isEmpty: Boolean get() = nodes.isEmpty()

    fun nodeById(id: Int): UiNode? = nodes.getOrNull(id)

    fun childrenOf(parentId: Int): List<UiNode> = nodes.filter { it.parentId == parentId }
}
