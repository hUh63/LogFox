package com.f0x1d.logfox.activitychain

/** What [ActivityLineParser] recognised in one log line. */
data class ActivityLaunch(
    val packageName: String,
    val activity: String,
    val source: ActivityLaunchSource,
    val uid: Int?,
)

/**
 * Recognises "this package opened that activity" in a logcat line.
 *
 * Three shapes are understood, all three taken from lines seen on real devices:
 *
 *  - `START u0 {flg=0x10000000 cmp=com.pkg/.MainActivity} from uid 10123`
 *    written by `ActivityTaskManager` (Android 10+) or `ActivityManager` (older). The component
 *    is either relative (`com.pkg/.MainActivity`) or already absolute
 *    (`com.pkg/com.pkg.MainActivity`).
 *  - `Displayed com.pkg/.MainActivity: +1s234ms` - the same launch, logged once the first frame
 *    is drawn. It is what keeps a chain visible on ROMs that drop the `START` line, and it is
 *    what [ActivityChainTracker] uses to collapse the two lines of one launch into one hop.
 *  - `kfzzs=activityName=com.pkg.MainActivity` - a breadcrumb some apps print on `System.out`.
 *    It only names a class, never the package, so the package is taken from the process the
 *    line came from and falls back to the class' own prefix.
 *
 * No regex is used anywhere: this runs for every line of a live logcat, and the caller only
 * hands over the lines that pass [looksInteresting], so the whole path stays "a few `indexOf`
 * on a string we already have" and never falls behind a full buffer.
 */
object ActivityLineParser {

    private const val START_MARKER = "START u"
    private const val DISPLAYED_MARKER = "Displayed "
    private const val KFZZS_MARKER = "kfzzs=activityName="
    private const val COMPONENT_MARKER = "cmp="
    private const val UID_MARKER = " from uid "

    private const val MAX_NAME_LENGTH = 255

    /** `cmp=` ends at the next space, or at the closing brace of the intent dump. */
    private const val STOPS_COMPONENT = " {}()\t\r\n,"
    private const val STOPS_DISPLAYED = ":+ \t\r\n"
    private const val STOPS_TOKEN = " \t\r\n,;}"

    /**
     * Cheap pre-filter for the hot log path: a line that fails this can never produce a hop, so
     * the caller skips it without allocating anything. It is deliberately a superset - a false
     * positive only costs one [parse] call that returns `null`.
     */
    fun looksInteresting(tag: String, content: String): Boolean =
        content.contains(START_MARKER) ||
            content.contains(DISPLAYED_MARKER) ||
            content.contains(KFZZS_MARKER) ||
            (tag.contains("Activity") && content.contains(COMPONENT_MARKER))

    /**
     * @param content the log message (`LogLine.content`), not the whole formatted line - both
     *   work, the markers are searched for anywhere in the string
     * @param processPackage package of the process the line was logged by, when known: it is
     *   the only way to name the package of a `kfzzs=` breadcrumb
     * @return the recognised launch, or `null` for every other line
     */
    fun parse(content: String, processPackage: String? = null): ActivityLaunch? {
        parseStart(content)?.let { return it }
        parseDisplayed(content)?.let { return it }

        return parseKfzzs(content, processPackage)
    }

    private fun parseStart(content: String): ActivityLaunch? {
        if (!content.contains(START_MARKER)) return null

        val marker = content.indexOf(COMPONENT_MARKER)
        if (marker < 0) return null

        val component = readToken(content, marker + COMPONENT_MARKER.length, STOPS_COMPONENT)
            ?: return null
        val resolved = resolveComponent(component) ?: return null

        return ActivityLaunch(
            packageName = resolved.packageName,
            activity = resolved.activity,
            source = ActivityLaunchSource.START,
            uid = readUid(content),
        )
    }

    private fun parseDisplayed(content: String): ActivityLaunch? {
        val marker = content.indexOf(DISPLAYED_MARKER)
        if (marker < 0) return null

        val component = readToken(content, marker + DISPLAYED_MARKER.length, STOPS_DISPLAYED)
            ?: return null
        val resolved = resolveComponent(component) ?: return null

        return ActivityLaunch(
            packageName = resolved.packageName,
            activity = resolved.activity,
            source = ActivityLaunchSource.DISPLAYED,
            uid = null,
        )
    }

    private fun parseKfzzs(content: String, processPackage: String?): ActivityLaunch? {
        val marker = content.indexOf(KFZZS_MARKER)
        if (marker < 0) return null

        val token = readToken(content, marker + KFZZS_MARKER.length, STOPS_TOKEN) ?: return null
        val resolved = resolveComponent(token) ?: return null

        return ActivityLaunch(
            packageName = sanitizePackage(processPackage) ?: resolved.packageName,
            activity = resolved.activity,
            source = ActivityLaunchSource.KFZZS,
            uid = null,
        )
    }

    /** The result of expanding `package/.Class` or `package/package.Class`. */
    private data class ResolvedActivity(
        val packageName: String,
        val activity: String,
    )

    /**
     * Turns the component of a launch into a package plus a fully qualified class name.
     *
     * `com.pkg/.MainActivity` expands the shorthand with the package in front of the slash,
     * `com.pkg/com.pkg.MainActivity` is taken as it is, and a token without a slash is read as a
     * class name whose package is everything before its last dot. Anything that does not look
     * like a class name is rejected: the chain must never contain a fragment of a log message.
     */
    private fun resolveComponent(component: String): ResolvedActivity? {
        val slash = component.indexOf('/')

        val packageName: String
        var rawClass: String

        if (slash >= 0) {
            if (slash == 0 || slash == component.length - 1) return null

            packageName = component.substring(0, slash)
            rawClass = component.substring(slash + 1)
        } else {
            packageName = component.substringBeforeLast('.', missingDelimiterValue = "")
            rawClass = component
        }

        if (!isNameLike(packageName)) return null
        if (!packageName.contains('.')) return null

        if (rawClass.startsWith('.')) rawClass = rawClass.substring(1)
        if (!isNameLike(rawClass)) return null

        // A class without any dot of its own is relative to the package (`cmp=pkg/Act`)
        val activity = if (rawClass.contains('.')) rawClass else "$packageName.$rawClass"

        if (activity.length > MAX_NAME_LENGTH) return null

        val activityPackage = activity.substringBeforeLast('.', missingDelimiterValue = "")
        if (activityPackage.isEmpty()) return null

        return ResolvedActivity(packageName = packageName, activity = activity)
    }

    /**
     * A package name taken from the process a line was logged by: `com.pkg:remote` is the same
     * app, so the `:suffix` is dropped, and anything that is not package-shaped is ignored
     * instead of being written into the chain.
     */
    private fun sanitizePackage(packageName: String?): String? {
        if (packageName == null) return null

        val base = packageName.substringBefore(':').trim()

        if (!isNameLike(base) || !base.contains('.')) return null

        return base
    }

    /** Package/class vocabulary: identifiers, dots and `$` for nested classes. */
    private fun isNameLike(value: String): Boolean {
        if (value.isEmpty() || value.length > MAX_NAME_LENGTH) return false
        if (value.startsWith('.') || value.endsWith('.') || value.contains("..")) return false

        for (index in value.indices) {
            val char = value[index]

            if (char == '.' || char == '$' || char == '_') continue
            if (char.isLetterOrDigit()) continue

            return false
        }

        return true
    }

    private fun readToken(text: String, start: Int, stops: String): String? {
        if (start < 0 || start >= text.length) return null

        var end = start
        while (end < text.length && stops.indexOf(text[end]) < 0) end++

        if (end == start) return null

        return text.substring(start, end)
    }

    private fun readUid(content: String): Int? {
        val marker = content.indexOf(UID_MARKER)
        if (marker < 0) return null

        val start = marker + UID_MARKER.length

        var end = start
        while (end < content.length && content[end].isDigit()) end++

        if (end == start) return null

        return content.substring(start, end).toIntOrNull()
    }
}
