package com.f0x1d.logfox.dex

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import kotlinx.coroutines.CancellationException
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The LogFox flavour of "SuperAnalysis": what is worth knowing about an installed app, from two
 * sources only - what the package manager reports, and what the dex structure actually contains.
 *
 * There is no source code to grep here (there is no decompiler in the APK) and no regex over a
 * `.java` file as in the app this idea comes from. The package manager answers the manifest
 * questions honestly (which components are exported, which permissions are requested) and the
 * dex index answers the code questions structurally (which classes call `Class.forName`, which
 * strings hold `AES/ECB`).
 *
 * Two things it refuses to do: guess whether cleartext traffic is permitted when neither
 * `targetSdk` nor the manifest flag says so (it writes "unknown" into the notes instead), and
 * call anything malicious. Both are stated in the result, not hidden behind a verdict.
 *
 * All methods block; call them on a worker thread.
 */
@Singleton
class ApkAnalyzer @Inject constructor(
    private val index: DexApkIndex,
) {

    /** The base APK file of an installed package, or null when it is not installed. */
    fun apkFile(context: Context, packageName: String): File? {
        val info = runCatching { context.packageManager.getPackageInfo(packageName, 0) }.getOrNull()
            ?: return null

        val sourceDir = info.applicationInfo?.sourceDir ?: return null
        val file = File(sourceDir)

        return if (file.isFile) file else null
    }

    /**
     * Runs every dimension over one installed package; null when the package is not installed.
     *
     * [onProgress] reports the dex entries as they are parsed (from the calling thread) - it is
     * the only progress signal that exists, since the manifest part is instant.
     */
    fun review(
        context: Context,
        packageName: String,
        limits: DexLimits = DexLimits.Default,
        onProgress: (DexScanProgress) -> Unit = {},
        isCancelled: () -> Boolean = { false },
    ): ApkReview? {
        ensureReviewNotCancelled(isCancelled)
        val started = System.currentTimeMillis()
        val packageManager = context.packageManager

        val info = runCatching { packageManager.getPackageInfo(packageName, REVIEW_FLAGS) }.getOrNull()
            ?: return null

        val appInfo = info.applicationInfo ?: return null
        val apkPath = appInfo.sourceDir ?: return null
        val apkFile = File(apkPath)

        val snapshot = index.snapshot(apkFile, limits, onProgress, isCancelled = isCancelled)
        val stringScan = index.scanStrings(apkFile, ApkReviewRules.needles(), limits, isCancelled = isCancelled)
        ensureReviewNotCancelled(isCancelled)

        val findings = ArrayList<ApkFinding>()
        val notes = BoundedNotes()

        notes.addAll(snapshot.notes)
        notes.addAll(stringScan.notes)

        val targetSdk = appInfo.targetSdkVersion

        // --- manifest dimensions (package manager, authoritative) ---------------------------

        val exported = exportedComponents(info)

        if (exported.isNotEmpty()) {
            val score = minOf(SCORE_EXPORTED_MAX, SCORE_EXPORTED_BASE + exported.size * SCORE_EXPORTED_STEP)

            findings.add(
                ApkFinding(
                    id = ApkReviewRules.ID_EXPORTED,
                    severity = if (exported.size > 3) ApkSeverity.HIGH else ApkSeverity.MEDIUM,
                    titleKey = ApkReviewRules.titleKeyOf(ApkReviewRules.ID_EXPORTED),
                    owners = exported.take(OWNER_LIMIT),
                    count = exported.size,
                    score = score,
                ),
            )
        }

        val dangerous = dangerousPermissions(info)

        if (dangerous.isNotEmpty()) {
            val groups = dangerous.mapNotNull { permission -> ApkReviewRules.DANGEROUS_PERMISSIONS[permission] }.distinct()

            findings.add(
                ApkFinding(
                    id = ApkReviewRules.ID_PERMISSIONS,
                    severity = if (dangerous.size >= 6) ApkSeverity.HIGH else ApkSeverity.MEDIUM,
                    titleKey = ApkReviewRules.titleKeyOf(ApkReviewRules.ID_PERMISSIONS),
                    owners = dangerous.take(OWNER_LIMIT),
                    count = dangerous.size,
                    score = minOf(SCORE_PERMISSIONS_MAX, SCORE_PERMISSIONS_BASE + groups.size * SCORE_PERMISSIONS_STEP),
                ),
            )
        }

        // Cleartext traffic: only two states are knowable from the package manager. When neither
        // targetSdk < 28 nor the manifest flag is set the answer depends on the network security
        // config file inside the APK, which PackageManager does not expose - so it is "unknown",
        // not "no".
        val cleartextFlag = (appInfo.flags and ApkReviewRules.FLAG_USES_CLEARTEXT_TRAFFIC) != 0

        if (targetSdk < ApkReviewRules.TARGET_SDK_CLEARTEXT_DEFAULT || cleartextFlag) {
            findings.add(
                ApkFinding(
                    id = ApkReviewRules.ID_CLEARTEXT_ALLOWED,
                    severity = ApkSeverity.MEDIUM,
                    titleKey = ApkReviewRules.titleKeyOf(ApkReviewRules.ID_CLEARTEXT_ALLOWED),
                    owners = if (cleartextFlag) listOf("android:usesCleartextTraffic=\"true\"") else listOf("targetSdk=$targetSdk"),
                    count = 1,
                    score = SCORE_CLEARTEXT_ALLOWED,
                ),
            )
        } else {
            notes.add(
                "cleartextTraffic is unknown: targetSdk $targetSdk and no usesCleartextTraffic flag, " +
                    "the answer is in the app's network security config which PackageManager does not expose",
            )
        }

        // --- dex dimensions (structure, not source) ----------------------------------------

        for ((ruleIndex, rule) in ApkReviewRules.RULES.withIndex()) {
            if ((ruleIndex and 7) == 0) ensureReviewNotCancelled(isCancelled)

            val stringCount = if (rule.needles.isEmpty()) 0 else stringScan.count(rule.needles)
            val stringExamples = if (rule.needles.isEmpty()) emptyList() else stringScan.examples(rule.needles, OWNER_LIMIT)
            val callers = if (rule.apis.isEmpty()) {
                emptyList()
            } else {
                rule.apis.flatMap { api -> index.apiCallers(snapshot, api, isCancelled = isCancelled) }.distinct()
            }

            if (stringCount == 0 && callers.isEmpty()) continue

            val owners = (callers.take(OWNER_LIMIT) + stringExamples).distinct().take(OWNER_LIMIT)

            findings.add(
                ApkFinding(
                    id = rule.id,
                    severity = rule.severity,
                    titleKey = rule.titleKey,
                    owners = owners,
                    count = stringCount + callers.size,
                    score = rule.score,
                ),
            )
        }

        if (snapshot.nativeLibs.isNotEmpty()) {
            findings.add(
                ApkFinding(
                    id = ApkReviewRules.ID_NATIVE_LIBS,
                    severity = ApkSeverity.INFO,
                    titleKey = ApkReviewRules.titleKeyOf(ApkReviewRules.ID_NATIVE_LIBS),
                    owners = snapshot.nativeLibs.take(OWNER_LIMIT),
                    count = snapshot.nativeLibs.size,
                    score = 0,
                ),
            )
        }

        findings.sortByDescending { finding -> finding.score }

        if (snapshot.truncated) {
            notes.add("the dex scan stopped at the DexLimits budget: the app was not read completely")
        }

        val deduction = findings.sumOf { finding -> finding.score }
        val score = (100 - deduction).coerceIn(0, 100)

        return ApkReview(
            packageName = packageName,
            label = runCatching { packageManager.getApplicationLabel(appInfo).toString() }.getOrDefault(packageName),
            versionName = info.versionName ?: "",
            versionCode = versionCodeOf(info),
            minSdk = appInfo.minSdkVersion,
            targetSdk = targetSdk,
            apkPath = apkPath,
            apkSize = apkFile.length(),
            debuggable = (appInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0,
            dexCount = snapshot.dexCount,
            dexBytes = snapshot.dexBytes,
            classCount = snapshot.classes.size,
            methodCount = snapshot.methodCount,
            fieldCount = snapshot.fieldCount,
            stringCount = snapshot.stringCount,
            nativeLibs = snapshot.nativeLibs,
            findings = findings,
            score = score,
            grade = grade(score),
            truncated = snapshot.truncated,
            notes = notes.toList().take(NOTES_LIMIT),
            elapsedMs = System.currentTimeMillis() - started,
        )
    }

    /** Components that are exported with no permission gating them. */
    private fun exportedComponents(info: PackageInfo): List<String> {
        val exported = ArrayList<String>()

        info.activities?.forEach { activity ->
            if (activity.exported && activity.permission.isNullOrEmpty()) exported.add(activity.name)
        }

        info.services?.forEach { service ->
            if (service.exported && service.permission.isNullOrEmpty()) exported.add(service.name)
        }

        info.receivers?.forEach { receiver ->
            if (receiver.exported && receiver.permission.isNullOrEmpty()) exported.add(receiver.name)
        }

        info.providers?.forEach { provider ->
            val open = provider.readPermission.isNullOrEmpty() &&
                provider.writePermission.isNullOrEmpty()

            if (provider.exported && open) exported.add(provider.name)
        }

        return exported
    }

    /** Requested permissions the platform rates dangerous, in the order the app declares them. */
    private fun dangerousPermissions(info: PackageInfo): List<String> {
        val requested = info.requestedPermissions ?: return emptyList()

        return requested.filter { permission -> ApkReviewRules.DANGEROUS_PERMISSIONS.containsKey(permission) }
    }

    @Suppress("DEPRECATION")
    private fun versionCodeOf(info: PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode else info.versionCode.toLong()

    private fun grade(score: Int): String = when {
        score >= 90 -> "A"
        score >= 80 -> "B"
        score >= 70 -> "C"
        score >= 60 -> "D"
        score >= 50 -> "E"
        else -> "F"
    }

    private companion object {
        const val REVIEW_FLAGS = PackageManager.GET_PERMISSIONS or
            PackageManager.GET_ACTIVITIES or
            PackageManager.GET_SERVICES or
            PackageManager.GET_RECEIVERS or
            PackageManager.GET_PROVIDERS

        /** Examples kept per finding (the count still carries the total). */
        const val OWNER_LIMIT = 5

        const val NOTES_LIMIT = 24

        const val SCORE_EXPORTED_BASE = 8
        const val SCORE_EXPORTED_STEP = 2
        const val SCORE_EXPORTED_MAX = 16

        const val SCORE_PERMISSIONS_BASE = 6
        const val SCORE_PERMISSIONS_STEP = 2
        const val SCORE_PERMISSIONS_MAX = 14

        const val SCORE_CLEARTEXT_ALLOWED = 10
    }
}

/** Aborts a review as soon as its calling job is cancelled, without caching a partial result. */
private fun ensureReviewNotCancelled(isCancelled: () -> Boolean) {
    if (Thread.currentThread().isInterrupted || isCancelled()) {
        throw CancellationException("APK review cancelled")
    }
}
