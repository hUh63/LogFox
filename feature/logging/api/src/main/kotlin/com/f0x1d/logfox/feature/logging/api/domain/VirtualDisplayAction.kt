package com.f0x1d.logfox.feature.logging.api.domain

/**
 * One step of a script that drives a virtual display from the background.
 *
 * The display is invisible, so the only way to operate whatever runs on it is to inject input
 * and intents through the privileged channel. Modelling a step explicitly (instead of shipping
 * strings around) keeps the shell escaping in one place and lets the MCP tool expose the same
 * steps to an agent.
 */
sealed interface VirtualDisplayAction {

    /** Taps display pixels [x]/[y]. */
    data class Tap(val x: Int, val y: Int) : VirtualDisplayAction

    /** Swipes between two display points over [durationMs]. */
    data class Swipe(
        val fromX: Int,
        val fromY: Int,
        val toX: Int,
        val toY: Int,
        val durationMs: Int = 200,
    ) : VirtualDisplayAction

    /** `input keyevent` with a name (`BACK`, `HOME`, `ENTER`) or a numeric code. */
    data class Key(val key: String) : VirtualDisplayAction

    /** `input text`. Android's `input` only accepts ASCII: non-ASCII is rejected by the shell. */
    data class Text(val text: String) : VirtualDisplayAction

    /** Launches `package/activity` on the display, e.g. `com.android.settings/.Settings`. */
    data class Start(val component: String) : VirtualDisplayAction

    /** Pauses between two steps, in milliseconds. */
    data class Wait(val millis: Long) : VirtualDisplayAction
}

/**
 * Parses the one-line-per-step script the preview dialog and the MCP tool share.
 *
 * ```
 * tap 540 1200
 * swipe 540 1600 540 400
 * key BACK
 * text hello
 * start com.android.settings/.Settings
 * wait 500
 * ```
 *
 * Unknown lines are dropped instead of failing the whole script: a typo should not silently
 * cancel the other steps, and the caller reports how many steps actually ran.
 */
object VirtualDisplayScript {

    // Compiled once: scripts can hold dozens of steps and were recompiling the pattern per step
    private val WHITESPACE = Regex("\\s+")

    fun parse(script: String): List<VirtualDisplayAction> = script
        .lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() && !it.startsWith("#") }
        .mapNotNull { line -> parseLine(line) }
        .toList()

    private fun parseLine(line: String): VirtualDisplayAction? {
        val keyword = line.substringBefore(' ').lowercase()
        val rest = line.substringAfter(' ', "").trim()

        return runCatching {
            when (keyword) {
                "tap", "click" -> {
                    val parts = rest.split(WHITESPACE)

                    VirtualDisplayAction.Tap(parts[0].toInt(), parts[1].toInt())
                }

                "swipe" -> {
                    val parts = rest.split(WHITESPACE)

                    VirtualDisplayAction.Swipe(
                        fromX = parts[0].toInt(),
                        fromY = parts[1].toInt(),
                        toX = parts[2].toInt(),
                        toY = parts[3].toInt(),
                        durationMs = parts.getOrNull(4)?.toInt() ?: 200,
                    )
                }

                "key", "keyevent" -> VirtualDisplayAction.Key(rest.ifEmpty { return null })

                "text" -> VirtualDisplayAction.Text(rest)

                "start", "launch" -> VirtualDisplayAction.Start(rest.ifEmpty { return null })

                // A wait that is not a number (or a negative one) is a typo, not a pause:
                // dropping the step keeps the script going. An *upper* bound is deliberately
                // not enforced here - a long pause is a legitimate script, and the executor
                // already clamps it so a corrupted script cannot pin the action lock.
                "wait", "sleep" -> {
                    val millis = rest.toLongOrNull()?.takeIf { it >= 0L } ?: return null

                    VirtualDisplayAction.Wait(millis)
                }

                else -> null
            }
        }.getOrNull()
    }
}
