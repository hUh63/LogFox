package com.f0x1d.logfox.dex

/**
 * A tiny glob matcher for class / API queries: `*` matches any run of characters, `?` matches
 * one character, matching ignores case.
 *
 * Written out instead of turning the query into a regular expression: a query comes from the
 * screen's text box or from an MCP client, and `Regex(".*" + query + ".*")` is how a search box
 * gets a catastrophic-backtracking pattern (`(a+)+`) that burns the CPU of a phone. The classic
 * two-pointer walk below is O(pattern x text) in the worst case and allocates nothing.
 */
internal object DexWildcard {

    fun hasWildcard(pattern: String): Boolean = pattern.indexOf('*') >= 0 || pattern.indexOf('?') >= 0

    fun matches(pattern: String, text: String): Boolean {
        // Consecutive stars are equivalent to one star: collapsing them up front removes
        // redundant backtracking points from the two-pointer walk below.
        val collapsed = collapseStars(pattern)

        var p = 0
        var t = 0
        var starP = -1
        var starT = 0

        while (t < text.length) {
            if (p < collapsed.length && (collapsed[p] == '?' || collapsed[p].equals(text[t], ignoreCase = true))) {
                p += 1
                t += 1
            } else if (p < collapsed.length && collapsed[p] == '*') {
                starP = p
                starT = t
                p += 1
            } else if (starP >= 0) {
                p = starP + 1
                starT += 1
                t = starT
            } else {
                return false
            }
        }

        while (p < collapsed.length && collapsed[p] == '*') p += 1

        return p == collapsed.length
    }

    private fun collapseStars(pattern: String): String {
        if (pattern.indexOf("**") < 0) return pattern

        val result = StringBuilder(pattern.length)
        var previousStar = false

        for (char in pattern) {
            if (char == '*') {
                if (!previousStar) result.append('*')
                previousStar = true
            } else {
                result.append(char)
                previousStar = false
            }
        }

        return result.toString()
    }
}
