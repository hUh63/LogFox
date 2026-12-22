package com.f0x1d.logfox.dex

/**
 * A set of lowercase ASCII needles that is matched against a lowercased dex string.
 *
 * The naive "for every string, `contains` every keyword" costs strings x keywords substring
 * scans: a big APK has a few hundred thousand strings and the review looks for about eighty
 * keywords, which is tens of millions of scans on a phone. Here the needles are bucketed by
 * their first character, so one pass over the characters of a string only tries the (usually
 * one or two) needles that could possibly start there.
 *
 * Only the needles are assumed to be lowercase ASCII - the caller lowercases the text.
 */
internal class DexNeedleSet(needles: List<String>) {

    private val buckets: Array<MutableList<String>?> = arrayOfNulls(128)

    private var total: Int = 0

    init {
        for (needle in needles) {
            if (needle.isEmpty()) continue

            val head = needle[0]

            if (head.code >= BUCKETS) continue

            var bucket = buckets[head.code]

            if (bucket == null) {
                bucket = ArrayList(4)
                buckets[head.code] = bucket
            }

            if (!bucket.contains(needle)) {
                bucket.add(needle)
                total += 1
            }
        }
    }

    val isEmpty: Boolean get() = total == 0

    /** Reports every needle that occurs in [text]. */
    fun scan(text: String, onHit: (String) -> Unit) {
        for (index in text.indices) {
            val code = text[index].code

            if (code >= BUCKETS) continue

            val bucket = buckets[code] ?: continue

            for (needle in bucket) {
                if (text.startsWith(needle, index)) onHit(needle)
            }
        }
    }

    private companion object {
        const val BUCKETS = 128
    }
}
