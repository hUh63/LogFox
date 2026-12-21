package com.f0x1d.logfox.uiinspect

import android.graphics.Rect

/**
 * One node of a `uiautomator dump` hierarchy.
 *
 * The dump is a plain XML tree (`<hierarchy><node .../></hierarchy>`), so every field here is
 * one of its attributes. [id] is the index of the node in the flattened list and [parentId] the
 * index of its parent (-1 for the root) - the tree is only ever needed for indentation and for
 * the "(// *[@class='...'])[n]" XPath, so a flat list with indexes keeps the model simple while
 * still allowing a parent lookup.
 */
data class UiNode(
    val id: Int,
    val parentId: Int,
    val depth: Int,
    val className: String,
    val resourceId: String,
    val text: String,
    val contentDesc: String,
    val packageName: String,
    val bounds: Rect,
    val clickable: Boolean,
    val longClickable: Boolean,
    val scrollable: Boolean,
    val enabled: Boolean,
    val checkable: Boolean,
    val checked: Boolean,
    val focused: Boolean,
    val editable: Boolean,
) {

    /** `android.widget.TextView` -> `TextView` (what the list shows). */
    val simpleClassName: String get() = className.substringAfterLast('.').ifEmpty { className }

    /** `com.f0x1d.logfox:id/toolbar` -> `toolbar`. */
    val resourceIdName: String get() = resourceId.substringAfterLast('/').ifEmpty { resourceId }

    /** A node with no text, no content description and no id is a pure layout container. */
    val isEmpty: Boolean
        get() = text.isBlank() && contentDesc.isBlank() && resourceId.isBlank()

    val centerX: Int get() = bounds.centerX()

    val centerY: Int get() = bounds.centerY()

    /** `[l,t][r,b]`, the same shape uiautomator prints. */
    val boundsText: String get() = "[${bounds.left},${bounds.top}][${bounds.right},${bounds.bottom}]"

    /** `click scroll checked` - the short interaction markers the list and the MCP text share. */
    val flagsText: String
        get() = buildList {
            if (clickable) add("click")
            if (longClickable) add("long-click")
            if (scrollable) add("scroll")
            if (checkable) add(if (checked) "checked" else "checkable")
            if (focused) add("focused")
            if (editable) add("editable")
            if (!enabled) add("disabled")
        }.joinToString(" ")
}
