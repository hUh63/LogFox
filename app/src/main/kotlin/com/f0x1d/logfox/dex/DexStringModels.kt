package com.f0x1d.logfox.dex

/** One string of a dex `string_ids` table that matched a search. */
data class DexStringMatch(
    val value: String,
    val dexName: String,
    val index: Int,
)

/** The result of a string search: the hits plus how much of the APK was actually read. */
data class DexStringSearchResult(
    val matches: List<DexStringMatch>,
    val decoded: Int,
    val truncated: Boolean,
    val notes: List<String>,
)

/** A keyword that appears in the string table of an APK. */
data class DexStringHit(
    val needle: String,
    val count: Int,
    val example: String,
    val dexName: String,
)

/** The result of scanning the string tables for a fixed set of needles. */
data class DexStringScan(
    val hits: List<DexStringHit>,
    val decoded: Int,
    val truncated: Boolean,
    val notes: List<String>,
) {

    fun hit(needle: String): DexStringHit? = hits.firstOrNull { hit -> hit.needle == needle }

    /** How often the given needles appear in total (0 when none of them did). */
    fun count(needles: List<String>): Int =
        hits.sumOf { hit -> if (needles.contains(hit.needle)) hit.count else 0 }

    /** Up to [limit] example strings of the given needles. */
    fun examples(needles: List<String>, limit: Int): List<String> =
        hits.filter { hit -> needles.contains(hit.needle) }
            .map { hit -> hit.example }
            .distinct()
            .take(limit)
}
