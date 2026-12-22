package com.f0x1d.logfox.links

import java.util.Locale

/**
 * Finds the `http(s)://` URLs inside a log message.
 *
 * Pure Kotlin, no Android types: this is the part that is worth testing on its own, and the
 * store runs it on every line that enters the log buffer (see [LinkEventStore]).
 *
 * A log line is prose, not a URL list - `GET http://a.example/x?q=1, ok` carries a comma that
 * belongs to the sentence, and `(https://a.example/y)` carries a closing bracket that belongs to
 * an exception message. The rules therefore are:
 *
 *  - a link starts at `http://` or `https://` (any case) that is not glued to a word in front of
 *    it, so `xhttp://` is not a link,
 *  - it ends at the first character that can not be in a URL: whitespace, a quote, `<`, `>`, a
 *    backslash, `|`, `^`, `{`, `}` or a full width punctuation mark,
 *  - trailing sentence punctuation is cut (`.`, `,`, `;`, `:`, `!`, `?`, quotes, backticks),
 *  - a closing `)` / `]` is only cut when it has no opening partner inside the link, so
 *    `http://a.example/wiki/Foo_(bar)` survives while `(http://a.example/y)` loses its bracket,
 *  - a candidate longer than [MAX_URL_LENGTH] is dropped instead of being truncated: a URL cut in
 *    the middle is a broken URL, and a link that long in a log line is a data blob anyway,
 *  - at most [MAX_LINKS_PER_LINE] links per line, no duplicates of the same URL in one line.
 *
 * The host is required to be non-empty, so `http://` alone (which a log line about URLs contains
 * all the time) is not a link.
 */
object LinkDetector {

    /** Longest candidate that is accepted. Longer ones are dropped, never truncated. */
    const val MAX_URL_LENGTH = 2048

    /** How many links one line may contribute. */
    const val MAX_LINKS_PER_LINE = 32

    private const val HTTP = "http://"
    private const val HTTPS = "https://"
    private const val SCHEME_SEPARATOR = "://"

    /** Trailing characters that belong to the sentence, not to the URL. */
    private val TRAILING_CHARS = setOf('.', ',', ';', ':', '!', '?', '\'', '"', '`')

    /** Extensions that make a URL a media one. */
    private val MEDIA_EXTENSIONS = setOf(
        "m3u8", "mpd", "flv", "mp4", "m4s", "webm", "mkv", "mov", "mp3", "m4a", "aac", "ogg", "opus",
    )

    /** Markers that make a URL media even when they only appear in its query string. */
    private val MEDIA_MARKERS = listOf(".m3u8", ".mpd", ".flv")

    /** Characters that can never be part of a URL in a log line. */
    private const val NEVER_IN_URL = "\"'<>`\\^|{}"

    /** Full width punctuation used by CJK logs and chat messages. */
    private const val FULL_WIDTH = "，。、；：！？（）【】《》「」『』“”‘’　"

    fun detect(text: String): List<LinkMatch> {
        if (text.isEmpty() || text.length < HTTP.length) return emptyList()

        // Cheap gate before anything is allocated: most log lines carry no link at all
        if (!text.contains(HTTP, ignoreCase = true)) return emptyList()

        val matches = ArrayList<LinkMatch>(4)
        val seen = HashSet<String>()

        var index = 0

        while (index < text.length) {
            val start = indexOfScheme(text, index)

            if (start < 0) break

            val end = endOfUrl(text, start)

            val url = trimTrailing(text.substring(start, end))

            // Never stand still: a candidate that ends where it started is skipped forwards
            index = if (end > start) end else start + 1

            if (url.length <= HTTPS.length) continue
            if (url.length > MAX_URL_LENGTH) continue

            val host = hostOf(url) ?: continue

            if (!seen.add(url)) continue

            matches.add(LinkMatch(url = url, host = host, kind = kindOf(url)))

            if (matches.size >= MAX_LINKS_PER_LINE) break
        }

        return matches
    }

    /** First `http://` / `https://` at or after [from] that does not sit inside a word, or -1. */
    private fun indexOfScheme(text: String, from: Int): Int {
        var index = from

        while (index < text.length) {
            val http = text.indexOf(HTTP, index, ignoreCase = true)
            val https = text.indexOf(HTTPS, index, ignoreCase = true)

            val found = when {
                http < 0 -> https
                https < 0 -> http
                else -> minOf(http, https)
            }

            if (found < 0) return -1

            // `xhttp://...` is a word, not a link; `url=http://...` and `"http://...` are links
            if (found == 0 || !text[found - 1].isLetterOrDigit()) return found

            index = found + 1
        }

        return -1
    }

    /** Index just past the candidate that starts at [start]. */
    private fun endOfUrl(text: String, start: Int): Int {
        var index = start

        while (index < text.length && isUrlChar(text[index])) index++

        return index
    }

    private fun isUrlChar(char: Char): Boolean {
        if (char <= ' ') return false
        if (char.isWhitespace()) return false
        if (NEVER_IN_URL.indexOf(char) >= 0) return false
        if (FULL_WIDTH.indexOf(char) >= 0) return false

        return true
    }

    /**
     * Cuts the punctuation that ended up at the end of the candidate.
     *
     * A bracket is only cut while it has no partner inside the link, counted from the whole
     * candidate: `http://a.example/x_(y)` keeps both brackets, `(http://a.example/x)` loses one.
     */
    private fun trimTrailing(candidate: String): String {
        var end = candidate.length

        var openParen = 0
        var closeParen = 0
        var openBracket = 0
        var closeBracket = 0

        for (index in 0 until end) {
            when (candidate[index]) {
                '(' -> openParen++
                ')' -> closeParen++
                '[' -> openBracket++
                ']' -> closeBracket++
            }
        }

        var trimming = true

        while (trimming && end > 0) {
            val last = candidate[end - 1]

            trimming = when {
                last in TRAILING_CHARS -> {
                    end--
                    true
                }

                last == ')' && closeParen > openParen -> {
                    closeParen--
                    end--
                    true
                }

                last == ']' && closeBracket > openBracket -> {
                    closeBracket--
                    end--
                    true
                }

                else -> false
            }
        }

        return candidate.substring(0, end)
    }

    /**
     * The host of [url] (lower case, no user info, no port), or null when there is none.
     *
     * An IPv6 literal keeps its brackets, so the port is only cut when what follows the last
     * colon is a plain port number.
     */
    private fun hostOf(url: String): String? {
        val separator = url.indexOf(SCHEME_SEPARATOR)
        if (separator < 0) return null

        val afterScheme = url.substring(separator + SCHEME_SEPARATOR.length)
        if (afterScheme.isEmpty()) return null

        val authorityEnd = afterScheme.indexOfFirst { char -> char == '/' || char == '?' || char == '#' }

        val authority = if (authorityEnd < 0) afterScheme else afterScheme.substring(0, authorityEnd)

        if (authority.isEmpty()) return null

        // user:password@host -> host
        val at = authority.lastIndexOf('@')
        val hostPort = if (at >= 0) authority.substring(at + 1) else authority

        var host = hostPort
        val colon = hostPort.lastIndexOf(':')

        if (colon > 0 && hostPort.length - colon - 1 <= 5) {
            val port = hostPort.substring(colon + 1)

            if (port.isNotEmpty() && port.all { char -> char.isDigit() }) {
                host = hostPort.substring(0, colon)
            }
        }

        host = host.trim().trimEnd('.').lowercase(Locale.ROOT)

        if (host.isEmpty()) return null

        for (char in host) {
            val allowed = char.isLetterOrDigit() || char == '.' || char == '-' || char == '_' ||
                char == '[' || char == ']' || char == ':' || char == '%'

            if (!allowed) return null
        }

        return host
    }

    /** Media when the path ends with a known extension, or the URL plainly carries one. */
    private fun kindOf(url: String): LinkKind {
        val lower = url.lowercase(Locale.ROOT)

        for (marker in MEDIA_MARKERS) {
            if (lower.contains(marker)) return LinkKind.MEDIA
        }

        val separator = lower.indexOf(SCHEME_SEPARATOR)
        if (separator < 0) return LinkKind.WEB

        val slash = lower.indexOf('/', separator + SCHEME_SEPARATOR.length)
        if (slash < 0) return LinkKind.WEB

        var path = lower.substring(slash)

        val cut = path.indexOfFirst { char -> char == '?' || char == '#' }
        if (cut >= 0) path = path.substring(0, cut)

        val dot = path.lastIndexOf('.')
        if (dot < 0 || dot == path.length - 1) return LinkKind.WEB

        val extension = path.substring(dot + 1)

        if (extension.contains('/')) return LinkKind.WEB

        return if (extension in MEDIA_EXTENSIONS) LinkKind.MEDIA else LinkKind.WEB
    }
}
