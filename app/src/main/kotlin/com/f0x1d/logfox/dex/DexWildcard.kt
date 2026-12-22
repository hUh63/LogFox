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
        var p = 0
        var t = 0
        var starP = -1
        var starT = 0

        while (t < text.length) {
            if (p < pattern.length && (pattern[p] == '?' || pattern[p].equals(text[t], ignoreCase = true))) {
                p += 1
                t += 1
            } else if (p < pattern.length && pattern[p] == '*') {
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

        while (p < pattern.length && pattern[p] == '*') p += 1

        return p == pattern.length
    }
}
