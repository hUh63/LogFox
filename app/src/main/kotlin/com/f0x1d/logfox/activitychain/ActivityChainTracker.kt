package com.f0x1d.logfox.activitychain

/**
 * Builds one activity chain per package out of the log lines that pass through the app.
 *
 * Pure Kotlin on purpose - no Context, no coroutines, no Android classes - so the whole thing
 * can be driven from a plain unit test and never drags a dependency into the log path.
 *
 * Everything is guarded by one lock: log lines are delivered from the collection coroutine on
 * the IO pool while the screen and the MCP tool read the chains from the main thread. The lock
 * is only ever held for a few map plus deque operations, never for parsing (the parse happens
 * before, outside the lock).
 *
 * Bounds: [maxHopsPerPackage] hops per package, [maxPackages] packages. A chain is a rolling
 * window - the process runs for hours - so a package that is launched 10 000 times keeps the
 * last [maxHopsPerPackage] hops and the package list evicts the package updated longest ago.
 */
class ActivityChainTracker(
    private val maxHopsPerPackage: Int = MAX_HOPS_PER_PACKAGE,
    private val maxPackages: Int = MAX_PACKAGES,
) {

    private val lock = Any()

    /**
     * Insertion order is the recency order: a package is moved to the end on every hop, so the
     * first key is the one that was updated longest ago and can be evicted in O(1).
     */
    private val chains = LinkedHashMap<String, ArrayDeque<ActivityHop>>()

    /**
     * Feeds one log line.
     *
     * @return the hop that was recorded, or `null` when the line is not an activity launch, or
     *   when it is the `Displayed` / repeated line of the hop that is already the last one
     */
    fun feed(
        tag: String,
        content: String,
        timestampMs: Long,
        processPackage: String? = null,
    ): ActivityHop? {
        // Checked before the parse: the log path calls this for every line of a live logcat
        if (!ActivityLineParser.looksInteresting(tag, content)) return null

        val launch = ActivityLineParser.parse(content, processPackage) ?: return null

        synchronized(lock) {
            val chain = chains.remove(launch.packageName) ?: ArrayDeque()

            if (chains.size >= maxPackages) {
                // `chains` no longer holds this package, so the oldest one is evictable even
                // when the map was already at its bound before the remove above
                val oldest = chains.keys.firstOrNull()
                if (oldest != null) chains.remove(oldest)
            }

            chains[launch.packageName] = chain

            val previous = chain.lastOrNull()

            // AOSP logs `START u0 {cmp=pkg/.Act}` and, a few frames later, `Displayed pkg/.Act`.
            // They are one launch: keeping both would render every screen twice. A repeated
            // `START` (or a repeated `kfzzs=` breadcrumb) of the same activity is collapsed the
            // same way, a *different* activity is always a new hop.
            if (previous != null && previous.activity == launch.activity &&
                (launch.source == ActivityLaunchSource.DISPLAYED ||
                    previous.source == launch.source)
            ) {
                return null
            }

            val hop = ActivityHop(
                timestampMs = timestampMs,
                packageName = launch.packageName,
                activity = launch.activity,
                activityPackage = launch.activity.substringBeforeLast('.', missingDelimiterValue = launch.packageName),
                shortName = launch.activity.substringAfterLast('.'),
                fromActivity = previous?.activity,
                source = launch.source,
                uid = launch.uid,
            )

            chain.addLast(hop)

            while (chain.size > maxHopsPerPackage) chain.removeFirst()

            return hop
        }
    }

    /** One row per package, most recently updated first. */
    fun summaries(): List<ActivityChainPackageSummary> = synchronized(lock) {
        chains.map { (packageName, chain) ->
            val first = chain.firstOrNull()
            val last = chain.lastOrNull()

            ActivityChainPackageSummary(
                packageName = packageName,
                steps = chain.size,
                firstTimestampMs = first?.timestampMs ?: 0L,
                lastTimestampMs = last?.timestampMs ?: 0L,
                lastActivity = last?.activity.orEmpty(),
                lastActivityShort = last?.shortName.orEmpty(),
            )
        }.sortedByDescending { summary -> summary.lastTimestampMs }
    }

    /** The chain of one package, oldest hop first. Empty when the package has none. */
    fun chain(packageName: String): List<ActivityHop> = synchronized(lock) {
        chains[packageName]?.toList().orEmpty()
    }

    fun packageCount(): Int = synchronized(lock) { chains.size }

    fun hopCount(): Int = synchronized(lock) { chains.values.sumOf { chain -> chain.size } }

    fun clear() {
        synchronized(lock) { chains.clear() }
    }

    fun clear(packageName: String) {
        synchronized(lock) { chains.remove(packageName) }
    }

    companion object {
        /** Steps kept per package. */
        const val MAX_HOPS_PER_PACKAGE = 200

        /** Packages kept at all: an untracked package costs nothing, a tracked one costs a chain. */
        const val MAX_PACKAGES = 200
    }
}
