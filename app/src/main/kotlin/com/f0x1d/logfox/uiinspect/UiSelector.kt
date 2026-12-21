package com.f0x1d.logfox.uiinspect

/**
 * Turns a [UiNode] into something that can be used outside the inspector: an XPath that
 * selects the node in the same `uiautomator dump` XML, a tap command, and a one line label.
 *
 * Everything here is pure string work so both the activity and the `ui_dump` MCP tool can use
 * it without an Android context.
 */
object UiSelector {

    const val MAX_DESCRIBE_CHARS: Int = 40

    private val WHITESPACE: Regex = Regex("\\s+")

    /**
     * A uiautomator XPath for [node], most specific first:
     *
     * 1. `// *[@resource-id='pkg:id/x']` - an id is unique on a well built screen
     * 2. `// *[@class='...' and @text='...']` (or `@content-desc`) - no id, but a visible text
     * 3. `(// *[@class='...'])[n]` - neither, so the class plus its ordinal among that class
     * 4. `// *[@bounds='[l,t][r,b]']` - an empty container: bounds are the only handle
     *
     * @param nodes the whole snapshot: needed to compute `n` in case 3. Without it `n` is 1.
     */
    fun xpath(node: UiNode, nodes: List<UiNode> = emptyList()): String {
        val resourceId = sanitize(node.resourceId)
        if (resourceId.isNotEmpty()) return "//*[@resource-id=${literal(resourceId)}]"

        val className = sanitize(node.className)
        val text = sanitize(node.text)
        val contentDesc = sanitize(node.contentDesc)

        if (className.isNotEmpty()) {
            if (text.isNotEmpty()) return "//*[@class=${literal(className)} and @text=${literal(text)}]"
            if (contentDesc.isNotEmpty()) {
                return "//*[@class=${literal(className)} and @content-desc=${literal(contentDesc)}]"
            }

            return "(//*[@class=${literal(className)}])[${classIndexOf(node, nodes)}]"
        }

        if (text.isNotEmpty()) return "//*[@text=${literal(text)}]"
        if (contentDesc.isNotEmpty()) return "//*[@content-desc=${literal(contentDesc)}]"

        return "//*[@bounds=${literal(node.boundsText)}]"
    }

    /** `input tap 540 150` - what `adb shell` (or the LogFox terminal) would send. */
    fun tapCommand(node: UiNode): String = "input tap ${node.centerX} ${node.centerY}"

    fun centerText(node: UiNode): String = "(${node.centerX}, ${node.centerY})"

    /** `TextView @search "Sign in"` - a short human label for the list and the dialog title. */
    fun describe(node: UiNode): String = buildString {
        append(node.simpleClassName.ifEmpty { node.className.ifEmpty { "(unknown)" } })

        val id = node.resourceIdName
        if (id.isNotEmpty()) append(" @").append(id)

        val label = node.text.trim().ifEmpty { node.contentDesc.trim() }
        if (label.isNotEmpty()) {
            val oneLine = label.replace(WHITESPACE, " ").trim()
            val shown = if (oneLine.length <= MAX_DESCRIBE_CHARS) {
                oneLine
            } else {
                oneLine.take(MAX_DESCRIBE_CHARS - 1) + "\u2026"
            }
            append(" \"").append(shown).append("\"")
        }
    }

    /** Every attribute of the node plus its XPath and tap - what the details dialog shows. */
    fun details(node: UiNode, nodes: List<UiNode> = emptyList()): String = buildString {
        line("node", "#${node.id} (parent ${node.parentId}, depth ${node.depth})")
        line("class", node.className)
        line("resource-id", node.resourceId)
        line("text", node.text)
        line("content-desc", node.contentDesc)
        line("package", node.packageName)
        line("bounds", node.boundsText)
        line("center", centerText(node))
        line("flags", node.flagsText)
        line(
            "checkable / checked / enabled / focused / editable",
            "${node.checkable} / ${node.checked} / ${node.enabled} / ${node.focused} / ${node.editable}",
        )
        line("xpath", xpath(node, nodes))
        line("tap", tapCommand(node))
    }

    /**
     * Ignore-case "contains" over everything a user would search for: the visible text, the
     * content description, the resource id, and - because typing `EditText` or a package name
     * into a filter box is the obvious thing to do - the class and the package too.
     */
    fun matchesQuery(node: UiNode, query: String): Boolean {
        val needle = query.trim()
        if (needle.isEmpty()) return true

        return node.text.contains(needle, ignoreCase = true) ||
            node.contentDesc.contains(needle, ignoreCase = true) ||
            node.resourceId.contains(needle, ignoreCase = true) ||
            node.className.contains(needle, ignoreCase = true) ||
            node.packageName.contains(needle, ignoreCase = true)
    }

    /** The ordinal of [node] among the nodes of its own class, 1-based (XPath indexes are). */
    private fun classIndexOf(node: UiNode, nodes: List<UiNode>): Int {
        if (nodes.isEmpty()) return 1

        var index = 0
        for (candidate in nodes) {
            if (candidate.className == node.className) index++
            if (candidate.id == node.id) return index.coerceAtLeast(1)
        }

        return index.coerceAtLeast(1)
    }

    /**
     * XPath 1.0 has no escape character inside a literal: a value holding a `'` needs `"…"`, and
     * a value holding both needs concat(). Without this a `Don't` button produced an XPath that
     * no engine could parse.
     */
    private fun literal(value: String): String = when {
        !value.contains('\'') -> "'$value'"
        !value.contains('"') -> "\"$value\""
        else -> value.split('\'').joinToString(separator = ", \"'\", ") { "'$it'" }.let { "concat($it)" }
    }

    /** Control characters (a newline in a text is common) break a one-line XPath predicate. */
    private fun sanitize(value: String): String = value.trim().replace(WHITESPACE, " ")

    private fun StringBuilder.line(name: String, value: String) {
        append(name).append(": ").append(value.ifEmpty { "-" }).append('\n')
    }
}
