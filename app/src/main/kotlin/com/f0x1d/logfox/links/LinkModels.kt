package com.f0x1d.logfox.links

/**
 * What a row of the links panel is: a plain web link or a media one.
 *
 * The distinction is a hint, never a promise: [MEDIA] only means the path ends with a known
 * streaming / video extension (or the URL plainly carries one), which is what a user hunting for
 * the stream an app is playing wants to filter on.
 */
enum class LinkKind { WEB, MEDIA }

/**
 * One distinct URL found in the log stream.
 *
 * The same URL logged ten times is *one* event with [count] = 10 and the timestamps of the first
 * and the last occurrence - the panel dedupes by URL (see [LinkEventStore]), so a player that
 * prints its manifest every second does not fill the ring with identical rows.
 *
 * [sourceTag] is the log tag the URL was first seen under, i.e. "which component printed it".
 */
data class LinkEvent(
    val url: String,
    val host: String,
    val kind: LinkKind,
    val firstSeen: Long,
    val lastSeen: Long,
    val count: Int,
    val sourceTag: String?,
)

/** One `http(s)://...` found in one log line: what was cut out of the text and what it looks like. */
data class LinkMatch(
    val url: String,
    val host: String,
    val kind: LinkKind,
)
