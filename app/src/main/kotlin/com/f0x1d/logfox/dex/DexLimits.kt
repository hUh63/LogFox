package com.f0x1d.logfox.dex

/**
 * Hard caps applied to one parse run.
 *
 * Every allocation the parser makes is bounded by one of these numbers. They exist because the
 * numbers inside a `dex` header are written by whoever built the app: a broken or hostile file
 * can claim four billion classes, a three gigabyte string table or a method whose `code_item`
 * says it has two million instructions. Without caps, reading `class_defs_size` and looping is
 * an out-of-memory crash handed to the caller on a plate.
 *
 * Whenever a cap bites, the result carries `truncated = true` (and a line in `notes`), so a
 * caller can never mistake a partial answer for a complete one - which is the failure mode that
 * makes an analysis tool report "no findings" for an app it did not finish reading.
 */
data class DexLimits(
    /** `classes*.dex` entries read from one APK. */
    val maxDexFiles: Int = 16,
    /** Bytes read from a single dex entry. */
    val maxBytesPerDex: Int = 16 * 1024 * 1024,
    /** Bytes read from all dex entries of one APK together. */
    val maxTotalBytes: Int = 24 * 1024 * 1024,
    /** `string_ids` entries a single dex may declare. */
    val maxStringsPerDex: Int = 200_000,
    /** Strings decoded over all dex entries of one APK (string search). */
    val maxStringsDecoded: Int = 600_000,
    /** Characters kept from one dex string. */
    val maxStringChars: Int = 4096,
    /** `class_defs` entries a single dex may declare. */
    val maxClasses: Int = 40_000,
    /** Methods a single dex may declare before the metadata walk stops. */
    val maxMethods: Int = 600_000,
    /** Fields a single dex may declare before the metadata walk stops. */
    val maxFields: Int = 400_000,
    /** Instruction units (16 bit) walked inside one method. */
    val maxInsnsPerMethod: Int = 20_000,
    /** Distinct "class#member" references kept per APK. */
    val maxApiKeys: Int = 40_000,
    /** Distinct (reference, caller) pairs kept per APK. */
    val maxApiEdges: Int = 200_000,
    /** Members returned when one class is opened by hand. */
    val maxMembersPerClass: Int = 4_000,
) {

    /**
     * Fixed-order int array handed to the Rust parser (`dex::Limits::from_array`).
     *
     * Keeping one shared order in one place means a new cap cannot be added to the Kotlin model
     * and silently forgotten on the native side.
     */
    fun toArray(): IntArray = intArrayOf(
        maxDexFiles,
        maxBytesPerDex,
        maxTotalBytes,
        maxStringsPerDex,
        maxStringsDecoded,
        maxStringChars,
        maxClasses,
        maxMethods,
        maxFields,
        maxInsnsPerMethod,
        maxApiKeys,
        maxApiEdges,
        maxMembersPerClass,
    )

    companion object {
        val Default: DexLimits = DexLimits()
    }
}
