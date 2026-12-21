package com.f0x1d.logfox.uiinspect

import android.graphics.Rect
import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.StringReader

/**
 * Parses the XML a `uiautomator dump` writes:
 *
 * ```xml
 * <?xml version='1.0' encoding='UTF-8' standalone='yes' ?>
 * <hierarchy rotation="0">
 *   <node index="0" text="" resource-id="" class="android.widget.FrameLayout" ... bounds="[0,0][1080,2400]">
 *     <node .../>
 *   </node>
 * </hierarchy>
 * ```
 *
 * The parser is deliberately defensive: the text comes out of a terminal (root / Shizuku / ADB),
 * so it may be truncated by a timeout, mixed with the dump's own log line, or be a completely
 * different error message. Anything that is not a hierarchy makes [parse] return null, and a
 * hostile / huge tree is cut at [MAX_NODES] instead of eating the heap.
 */
object UiHierarchyParser {

    /**
     * A real screen is a few hundred nodes; 5000 is far past anything usable and still small
     * enough for a list + an MCP payload. Beyond it the tree is dropped (a phone stuck in a
     * loop of containers can produce tens of thousands of nodes, and drawing them helps nobody).
     */
    const val MAX_NODES: Int = 5_000

    private val BOUNDS: Regex = Regex("""\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]""")

    const val NO_PARENT: Int = -1

    /**
     * @return the parsed snapshot, or null when [xml] holds no hierarchy at all
     *   (error message, truncated output, garbage). A hierarchy without a single node returns
     *   a snapshot with an empty [UiSnapshot.nodes] list - the caller decides what that means.
     */
    fun parse(xml: String): UiSnapshot? {
        val body = hierarchyBody(xml) ?: return null

        return runCatching { parseBody(body) }.getOrNull()
    }

    /**
     * `uiautomator dump` prints "UI hierchary dumped to: /data/local/tmp/x.xml" before the XML,
     * and a failing dump prints an error instead. Everything before the declaration (or the
     * `<hierarchy` tag when the declaration is missing) is not XML and would make the pull
     * parser throw.
     */
    private fun hierarchyBody(xml: String): String? {
        val trimmed = xml.trim()
        if (trimmed.isEmpty()) return null

        val declaration = trimmed.indexOf("<?xml")
        val hierarchy = trimmed.indexOf("<hierarchy")
        val start = when {
            declaration >= 0 -> declaration
            hierarchy >= 0 -> hierarchy
            else -> return null
        }

        return trimmed.substring(start)
    }

    private fun parseBody(body: String): UiSnapshot? {
        val parser = Xml.newPullParser()
        runCatching { parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false) }
        parser.setInput(StringReader(body))

        val nodes = ArrayList<UiNode>()
        // Indexes of the nodes that are still open, so a child knows its parent and its depth
        val open = ArrayDeque<Int>()
        var rotation = 0
        var sawHierarchy = false

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG) {
                if (parser.name == "hierarchy") {
                    sawHierarchy = true
                    rotation = parser.attribute("rotation").toIntOrNull() ?: 0
                } else if (parser.name == "node") {
                    // Not a `when` on purpose: `break` out of the loop reads clearer as a plain
                    // if, and the tree past the cap is not worth walking
                    if (nodes.size >= MAX_NODES) break

                    val id = nodes.size
                    val className = parser.attribute("class")

                    nodes.add(
                        UiNode(
                            id = id,
                            parentId = open.lastOrNull() ?: NO_PARENT,
                            depth = open.size,
                            className = className,
                            resourceId = parser.attribute("resource-id"),
                            text = parser.attribute("text"),
                            contentDesc = parser.attribute("content-desc"),
                            packageName = parser.attribute("package"),
                            bounds = parseBounds(parser.attribute("bounds")),
                            clickable = parser.boolAttribute("clickable"),
                            longClickable = parser.boolAttribute("long-clickable"),
                            scrollable = parser.boolAttribute("scrollable"),
                            enabled = parser.boolAttribute("enabled"),
                            checkable = parser.boolAttribute("checkable"),
                            checked = parser.boolAttribute("checked"),
                            focused = parser.boolAttribute("focused"),
                            // Newer platforms write editable="..."; older ones only leave an
                            // EditText there, which is the same thing for our purposes
                            editable = parser.boolAttribute("editable") ||
                                className.endsWith("EditText"),
                        ),
                    )

                    open.addLast(id)
                }
            } else if (event == XmlPullParser.END_TAG && parser.name == "node") {
                open.removeLastOrNull()
            }

            event = parser.next()
        }

        if (!sawHierarchy) return null

        return UiSnapshot(
            takenAt = System.currentTimeMillis(),
            rotation = rotation,
            nodes = nodes,
        )
    }

    /** `[l,t][r,b]` with negatives (an off-screen node has them) -> [Rect]; garbage -> zeros. */
    fun parseBounds(value: String): Rect {
        val match = BOUNDS.find(value) ?: return Rect(0, 0, 0, 0)

        val (left, top, right, bottom) = match.destructured

        return Rect(
            left.toIntOrNull() ?: 0,
            top.toIntOrNull() ?: 0,
            right.toIntOrNull() ?: 0,
            bottom.toIntOrNull() ?: 0,
        )
    }

    private fun XmlPullParser.attribute(name: String): String =
        getAttributeValue(null, name)?.trim().orEmpty()

    private fun XmlPullParser.boolAttribute(name: String): Boolean =
        getAttributeValue(null, name) == "true"
}
