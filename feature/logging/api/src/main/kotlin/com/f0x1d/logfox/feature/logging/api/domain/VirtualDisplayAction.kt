package com.f0x1d.logfox.feature.logging.api.domain

import java.util.Locale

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

    /**
     * `input keyevent` with a name (`BACK`, `HOME`, `ENTER`) or a numeric code.
     *
     * [key] is kept as typed so a recording round-trips, but every consumer goes through
     * [normalized]: `keyevent KEYCODE_BACK`, `keyevent back` and `key BACK` all mean the same
     * step, and only a normalized token is safe to put into the shell command.
     */
    data class Key(val key: String) : VirtualDisplayAction {

        /** `BACK` for `keyevent KEYCODE_BACK` / `back`; empty when nothing usable was given. */
        fun normalized(): String = key.trim()
            .uppercase(Locale.ROOT)
            .removePrefix("KEYCODE_")
            .trim()
    }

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

    fun parse(script: String): List<VirtualDisplayAction> = parseDetailed(script).actions

    /**
     * Parses [script] and also reports the non-comment lines that did not parse (1-based line
     * numbers and their trimmed text).
     *
     * [parse] alone drops those lines silently, so an MCP caller whose script had a typo on
     * line 2 ran lines 1, 3, 4... and was only told how many *parsed* steps ran. Reporting the
     * skipped source lines lets the caller tell "ran the whole script" from "ran half of it
     * because two lines had a typo" without rejecting the valid steps.
     */
    fun parseDetailed(script: String): VirtualDisplayScriptParseResult {
        val actions = ArrayList<VirtualDisplayAction>()
        val invalid = ArrayList<VirtualDisplayInvalidLine>()

        script.lineSequence().forEachIndexed { index, rawLine ->
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) return@forEachIndexed

            val parsed = parseLine(line)
            if (parsed != null) {
                actions.add(parsed)
            } else {
                invalid.add(VirtualDisplayInvalidLine(index + 1, line))
            }
        }

        return VirtualDisplayScriptParseResult(actions = actions, invalidLines = invalid)
    }

    private fun parseLine(line: String): VirtualDisplayAction? {
        // Split on the first whitespace (a space, a tab, or several of them): the keyword is
        // one word, everything after it is the argument. Splitting on ' ' alone broke a
        // tab-separated script (the keyword came out whole and the line was dropped) and
        // trimmed the inner spacing of a `text` step.
        val trimmed = line.trim()
        val splitIndex = trimmed.indexOfFirst { character -> character.isWhitespace() }
        val keyword = (if (splitIndex < 0) trimmed else trimmed.substring(0, splitIndex)).lowercase(Locale.ROOT)
        val rest = if (splitIndex < 0) "" else trimmed.substring(splitIndex).trimStart()

        return runCatching {
            when (keyword) {
                "tap", "click" -> {
                    val parts = rest.split(WHITESPACE)

                    // Negative pixels are not a typo the shell should decide about: a tap
                    // outside the display is never what a script meant
                    VirtualDisplayAction.Tap(
                        parts[0].toInt().coerceAtLeast(0),
                        parts[1].toInt().coerceAtLeast(0),
                    )
                }

                "swipe" -> {
                    val parts = rest.split(WHITESPACE)

                    VirtualDisplayAction.Swipe(
                        fromX = parts[0].toInt().coerceAtLeast(0),
                        fromY = parts[1].toInt().coerceAtLeast(0),
                        toX = parts[2].toInt().coerceAtLeast(0),
                        toY = parts[3].toInt().coerceAtLeast(0),
                        durationMs = parts.getOrNull(4)?.toInt()?.coerceAtLeast(0) ?: 200,
                    )
                }

                "key", "keyevent" -> {
                    // `key BACK`, `keyevent back` and `keyevent KEYCODE_BACK` are the same step:
                    // the token is normalized once here so the executor never has to guess, and
                    // a line with nothing usable left is dropped (and reported as skipped)
                    val key = VirtualDisplayAction.Key(rest).normalized()

                    if (key.isEmpty()) return null

                    VirtualDisplayAction.Key(key)
                }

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

/** One non-comment script line that [VirtualDisplayScript.parseDetailed] could not parse. */
data class VirtualDisplayInvalidLine(val lineNumber: Int, val content: String)

/** Result of [VirtualDisplayScript.parseDetailed]: the runnable steps and skipped lines. */
data class VirtualDisplayScriptParseResult(
    val actions: List<VirtualDisplayAction>,
    val invalidLines: List<VirtualDisplayInvalidLine>,
)
