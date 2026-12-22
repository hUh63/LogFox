package com.f0x1d.logfox.sensitive

import com.f0x1d.logfox.feature.strings.Strings

/** The chip row of the screen: the four families the detector can tell apart. */
enum class SensitiveGroup {
    JWT,

    /** Something that looks like a credential: a labelled secret or a long base64 blob. */
    SECRET,

    /** Hex digests and UUIDs. */
    HASH,

    /** A cipher / digest name mentioned in the text. */
    ALGORITHM,
}

/**
 * What was recognised in one log line.
 *
 * The kind is what the detail sheet names; [SensitiveGroup] decides which chip shows the row.
 * Ordering matters only for the dedup inside the detector (the most specific kind wins the
 * overlapping range).
 */
enum class SensitiveKind(val group: SensitiveGroup) {
    JWT(SensitiveGroup.JWT),
    LABELED_SECRET(SensitiveGroup.SECRET),
    BASE64(SensitiveGroup.SECRET),
    HEX_MD5(SensitiveGroup.HASH),
    HEX_SHA1(SensitiveGroup.HASH),
    HEX_SHA224(SensitiveGroup.HASH),
    HEX_SHA256(SensitiveGroup.HASH),
    HEX_SHA384(SensitiveGroup.HASH),
    HEX_SHA512(SensitiveGroup.HASH),
    HEX_OTHER(SensitiveGroup.HASH),
    UUID(SensitiveGroup.HASH),
    ALGORITHM_MENTION(SensitiveGroup.ALGORITHM),
}

/** Localized name of the kind, shown on the row and in the detail sheet. */
val SensitiveKind.labelRes: Int
    get() = when (this) {
        SensitiveKind.JWT -> Strings.sensitive_kind_jwt
        SensitiveKind.LABELED_SECRET -> Strings.sensitive_kind_labeled_secret
        SensitiveKind.BASE64 -> Strings.sensitive_kind_base64
        SensitiveKind.HEX_MD5 -> Strings.sensitive_kind_hex_md5
        SensitiveKind.HEX_SHA1 -> Strings.sensitive_kind_hex_sha1
        SensitiveKind.HEX_SHA224 -> Strings.sensitive_kind_hex_sha224
        SensitiveKind.HEX_SHA256 -> Strings.sensitive_kind_hex_sha256
        SensitiveKind.HEX_SHA384 -> Strings.sensitive_kind_hex_sha384
        SensitiveKind.HEX_SHA512 -> Strings.sensitive_kind_hex_sha512
        SensitiveKind.HEX_OTHER -> Strings.sensitive_kind_hex_other
        SensitiveKind.UUID -> Strings.sensitive_kind_uuid
        SensitiveKind.ALGORITHM_MENTION -> Strings.sensitive_kind_algorithm
    }

/** One recognised value inside a log line, as produced by [SensitiveDetector]. */
data class SensitiveMatch(
    val kind: SensitiveKind,
    /** The value itself, already truncated to [SensitiveDetector.MAX_VALUE_CHARS]. */
    val value: String,
    /** Short english note: what the value is and, for a JWT, the decoded header summary. */
    val description: String,
    /** True when [value] was cut, so the screen can say so instead of pretending it is whole. */
    val truncated: Boolean = false,
)

/**
 * How much of the original log line a [SensitiveEvent] keeps.
 *
 * The store holds credentials in memory for the whole session, so what it keeps per event is what
 * the process holds: a full (4 KB) raw line per event on top of the value itself was tens of
 * megabytes of plain-text secrets. The detail sheet only ever shows a handful of lines at a time,
 * so the first [SENSITIVE_MAX_RAW_LINE_CHARS] characters are what it gets.
 */
const val SENSITIVE_MAX_RAW_LINE_CHARS = 512

/**
 * One row of the screen: a match plus where it came from.
 *
 * The event keeps the (capped) raw line so the detail sheet can show the original text without
 * looking the line up again - the log buffer has long dropped it by the time the user taps a row.
 */
data class SensitiveEvent(
    val id: Long,
    val timestamp: Long,
    val kind: SensitiveKind,
    val value: String,
    val description: String,
    val sourceTag: String,
    val packageName: String?,
    val rawLine: String,
    val truncated: Boolean,
    /** True when [rawLine] is only the beginning of the line the value was found in. */
    val rawLineTruncated: Boolean = false,
)
