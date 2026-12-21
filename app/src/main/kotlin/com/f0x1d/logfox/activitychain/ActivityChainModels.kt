package com.f0x1d.logfox.activitychain

/**
 * The kind of log line a launch was recognised from.
 *
 * The value is kept per hop because it is the only way to tell a launch that the system
 * actually logged ([START]) from the one an app printed itself ([KFZZS]) - the latter names a
 * class without any package of its own, so it is also the less trustworthy of the three.
 */
enum class ActivityLaunchSource {
    /** `ActivityTaskManager` / `ActivityManager`: `START u0 {cmp=pkg/.Act}` */
    START,

    /** `ActivityTaskManager`: `Displayed pkg/.Act: +123ms` */
    DISPLAYED,

    /** An app printed `kfzzs=activityName=com.pkg.Act` (usually on `System.out`) */
    KFZZS,
}

/**
 * One activity launch of a package, as it is shown in the chain.
 *
 * [activity] is always the fully qualified class name - `.MainActivity` of
 * `cmp=com.pkg/.MainActivity` was expanded - and [activityPackage] is its own prefix, which is
 * what tells a launch of the app itself apart from one that opened an activity of another
 * package (a browser, a share target, ...).
 */
data class ActivityHop(
    val timestampMs: Long,
    val packageName: String,
    val activity: String,
    val activityPackage: String,
    val shortName: String,
    val fromActivity: String?,
    val source: ActivityLaunchSource,
    val uid: Int?,
) {
    /** True when the activity belongs to the package this chain is for. */
    val samePackage: Boolean get() = activityPackage == packageName
}

/** The row a package gets in the package list. */
data class ActivityChainPackageSummary(
    val packageName: String,
    val steps: Int,
    val firstTimestampMs: Long,
    val lastTimestampMs: Long,
    val lastActivity: String,
    val lastActivityShort: String,
)
