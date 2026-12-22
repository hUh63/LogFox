package com.f0x1d.logfox.dex

/** How much a finding deserves attention - never an accusation. */
enum class ApkSeverity {
    INFO,
    LOW,
    MEDIUM,
    HIGH,
}

/**
 * One dimension of the analysis.
 *
 * [titleKey] is the name of a string resource (resolved by [ApkFindingText]) so the same result
 * can be rendered in the language of the device. [owners] are *examples* (the first few component
 * names, classes or strings behind the count), never the complete list - an app can have 300
 * exported activities and a 300 line answer is useless to a language model as well as to a
 * human. [score] is the number of points this dimension took off the 100 point score.
 *
 * The wording of every title is deliberately neutral: "found", "worth a look", "requests".
 * A static check cannot tell an app that needs location from one that abuses it, so the report
 * says what is there and leaves the conclusion to whoever asked.
 */
data class ApkFinding(
    val id: String,
    val severity: ApkSeverity,
    val titleKey: String,
    val owners: List<String>,
    val count: Int,
    val score: Int,
)

/**
 * What the SuperAnalysis dimensions of one installed APK add up to.
 *
 * [score] runs 100 (nothing stood out) down to 0, [grade] is the letter of the same score
 * (A >= 90, B >= 80, C >= 70, D >= 60, E >= 50, F below). [truncated] says the dex bytes were
 * too big for [DexLimits] and the analysis did not see all of the app - a "no findings" on a
 * truncated review means "not found", not "not there".
 */
data class ApkReview(
    val packageName: String,
    val label: String,
    val versionName: String,
    val versionCode: Long,
    val minSdk: Int,
    val targetSdk: Int,
    val apkPath: String,
    val apkSize: Long,
    val debuggable: Boolean,
    val dexCount: Int,
    val dexBytes: Int,
    val classCount: Int,
    val methodCount: Int,
    val fieldCount: Int,
    val stringCount: Int,
    val nativeLibs: List<String>,
    val findings: List<ApkFinding>,
    val score: Int,
    val grade: String,
    val truncated: Boolean,
    val notes: List<String>,
    val elapsedMs: Long,
)
