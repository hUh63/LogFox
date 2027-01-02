package com.f0x1d.logfox.mcp.impl

/**
 * The built-in `prompts/list` entries.
 *
 * A prompt is a *playbook*, not data: it tells the model which tools to call in which order
 * for a task this server was built for (crash triage, log investigation, APK audit). Tool
 * names referenced in the templates are the real ones this server exposes, so a client that
 * expands the prompt can follow it without guessing.
 *
 * Kept in the wire module (pure JVM) next to the JSON builders, so the whole prompt surface
 * is unit-testable without Robolectric.
 */
internal object McpPrompts {

    private const val TOOL_LOGS = "logs"
    private const val TOOL_LOG_STATS = "log_stats"
    private const val TOOL_LOG_TIMELINE = "log_timeline"
    private const val TOOL_CRASHES = "crashes"
    private const val TOOL_APK_SCAN = "apk_scan"
    private const val TOOL_APK_REVIEW = "apk_review"
    private const val TOOL_DEX_STRINGS = "dex_strings"
    private const val TOOL_ACTIVITY_CHAIN = "activity_chain"

    val ALL: List<McpPrompt> = listOf(diagnoseCrash(), investigateLogs(), auditApp(), analyzePerformance())

    /** Crash triage: read the crash, then walk its stack trace to a root cause. */
    private fun diagnoseCrash() = McpPrompt(
        name = "diagnose_crash",
        title = "Diagnose a crash",
        description = "Read one crash from the device and walk its stack trace to a root cause " +
            "with fix suggestions",
        arguments = listOf(
            McpPromptArgument(
                name = "target",
                description = "Which crash to open: a 0-based index into the crashes list, " +
                    "or a package/tag to search for. Defaults to the most recent crash",
                required = false,
            ),
        ),
        template = { args ->
            buildString {
                append("Triage a crash on this Android device.\n\n")
                append("1. Call the `crashes` tool to list the recorded crashes")
                val target = args["target"]
                if (!target.isNullOrBlank()) {
                    append(", and open the one matching \"$target\"")
                } else {
                    append(", and open the most recent one")
                }
                append(".\n")
                append("2. Read its full stack trace (already retraced against the app's own " +
                    "mapping when one is stored).\n")
                append("3. Identify the exception type, the originating frame inside app code " +
                    "(ignore framework/ANDROID_RUNTIME frames unless nothing else remains), " +
                    "and the state the process was in.\n")
                append("4. Optionally cross-check what the app logged right before the crash " +
                    "with the `$TOOL_LOGS` tool (search for the crashing package around the " +
                    "crash timestamp).\n\n")
                append("Report: root cause (one sentence), the evidence chain (frames and log " +
                    "lines that prove it), affected component, severity, and concrete fix " +
                    "suggestions ordered by effort.")
            }
        },
    )

    /** Guided log investigation: filter, aggregate, then zoom into the interesting window. */
    private fun investigateLogs() = McpPrompt(
        name = "investigate_logs",
        title = "Investigate logs",
        description = "Guided investigation of the device log buffer for a symptom you describe",
        arguments = listOf(
            McpPromptArgument(
                name = "focus",
                description = "What to look for, e.g. \"battery drain overnight\" or " +
                    "\"why does camera start fail\"",
                required = true,
            ),
            McpPromptArgument(
                name = "level",
                description = "Minimum log level to start from, e.g. W or E. Default: all levels",
                required = false,
            ),
        ),
        template = { args ->
            buildString {
                append("Investigate this symptom in the device logs: ")
                append(args["focus"].orEmpty())
                append("\n\n")
                append("1. Call `$TOOL_LOGS` (snapshot mode) with a `contains`/`level` filter " +
                    "derived from the symptom; page with `since_id` instead of re-reading the " +
                    "same window.")
                val level = args["level"]
                if (!level.isNullOrBlank()) {
                    append(" Start at level $level and widen only if nothing shows up.")
                }
                append("\n")
                append("2. Call `$TOOL_LOG_STATS` on the same filter for the tag/package " +
                    "histogram - the noisiest tag is usually the actor.\n")
                append("3. Call `$TOOL_LOG_TIMELINE` around the minutes the symptom occurred " +
                    "to see what changed just before it.\n")
                append("4. Read the specific lines you need with `logs` + `id`/`before_id`.\n\n")
                append("Report: what the logs show, a timeline of the relevant events, the " +
                    "process(es) involved, and your conclusion with the evidence lines (quote " +
                    "their #id). Say clearly when the buffer does not reach back far enough.")
            }
        },
    )

    /** APK audit: scan an installed package's artifacts and summarise the findings. */
    private fun auditApp() = McpPrompt(
        name = "audit_app",
        title = "Audit an installed app",
        description = "Scan an installed package's APK artifacts (keywords, dex strings, " +
            "activities) and summarise the findings",
        arguments = listOf(
            McpPromptArgument(
                name = "package",
                description = "Package name of the app to audit, e.g. com.example.app",
                required = true,
            ),
        ),
        template = { args ->
            buildString {
                append("Audit the installed app \"")
                append(args["package"].orEmpty())
                append("\".\n\n")
                append("1. Call `$TOOL_APK_SCAN` on the package: keyword hits, APK composition " +
                    "and the dex overview.\n")
                append("2. Follow up with `$TOOL_DEX_STRINGS` for the strings that look " +
                    "interesting from step 1 (endpoints, feature flags, credentials-shaped " +
                    "literals).\n")
                append("3. Call `$TOOL_ACTIVITY_CHAIN` to see how the app's activities chain, " +
                    "then `$TOOL_APK_REVIEW` to summarise what the app contains.\n\n")
                append("Report: what the app declares, notable strings and what they imply " +
                    "(network endpoints, SDKs, trackers), the exported entry points, and " +
                    "anything unusual. Stick to what the artifacts actually show.")
            }
        },
    )

    /** Performance pass: use the timeline and histograms to find the misbehaving period. */
    private fun analyzePerformance() = McpPrompt(
        name = "analyze_performance",
        title = "Analyze performance",
        description = "Find performance problems (ANRs, GC churn, jank sources, slow tags) " +
            "in the log buffer",
        arguments = listOf(
            McpPromptArgument(
                name = "window_minutes",
                description = "How far back to look, in minutes. Default: the whole buffer",
                required = false,
            ),
        ),
        template = { args ->
            buildString {
                append("Find performance problems in the device logs.\n\n")
                append("1. Call `$TOOL_LOG_TIMELINE` ")
                val window = args["window_minutes"]
                if (!window.isNullOrBlank()) {
                    append("for the last $window minutes ")
                }
                append("and locate periods with an unusual error/fatal density or spikes.\n")
                append("2. For the worst period call `$TOOL_LOG_STATS` and read the tag and " +
                    "package histograms: repeated tags usually mean retry loops, GC churn or " +
                    "binder storms.\n")
                append("3. Search for ANR markers (`ANR in`, `Input dispatching timed out`) and " +
                    "heavy GC / `Skipped frames` lines with `$TOOL_LOGS`.\n\n")
                append("Report: the problem periods (with timestamps), the responsible " +
                    "processes and tags, what each pattern indicates, and the most effective " +
                    "fix per finding.")
            }
        },
    )
}
