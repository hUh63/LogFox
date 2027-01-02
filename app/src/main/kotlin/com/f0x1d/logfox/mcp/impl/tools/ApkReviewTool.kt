package com.f0x1d.logfox.mcp.impl.tools

import android.content.Context
import com.f0x1d.logfox.dex.ApkAnalyzer
import com.f0x1d.logfox.dex.ApkFinding
import com.f0x1d.logfox.dex.ApkFindingText
import com.f0x1d.logfox.dex.ApkReview
import com.f0x1d.logfox.mcp.api.McpTool
import com.f0x1d.logfox.mcp.api.ToolResult
import com.f0x1d.logfox.mcp.impl.intOrNull
import com.f0x1d.logfox.mcp.impl.stringOrNull
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.util.Locale

/**
 * `apk_review` tool: the SuperAnalysis dimensions of an installed APK, read only.
 *
 * The data comes from the package manager (exported components, requested permissions, cleartext
 * traffic) and from the dex structure (classes, string tables, API references) - never from
 * decompiled source. The wording of every finding is neutral: it says what was found and how
 * many, and leaves the judgement to whoever asked.
 */
class ApkReviewTool(
    private val context: Context,
    private val analyzer: ApkAnalyzer,
) : McpTool {

    override val name: String = "apk_review"

    override val description: String =
        "Static review of an installed APK from two sources only: the manifest as PackageManager " +
            "reports it (exported components without a permission, dangerous permissions, cleartext " +
            "traffic) and the structure of its dex files (classes, string tables, API references). " +
            "Returns a 0-100 score, a letter grade A..F and the findings that took points off, each " +
            "with a count and a few examples. States what was found, never calls an app malicious. " +
            "Read only."

    override val inputSchema: JsonObject = JsonObject().apply {
        addProperty("type", "object")

        add(
            "properties",
            JsonObject().apply {
                add(
                    "package",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty("description", "Package name of an installed app, e.g. com.example.app")
                    },
                )
                add(
                    "include",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty(
                            "description",
                            "summary = score, grade and counts; findings = those plus the findings list; " +
                                "all (default) = findings plus the dex notes",
                        )
                        add(
                            "enum",
                            JsonArray().apply {
                                add("summary")
                                add("findings")
                                add("all")
                            },
                        )
                    },
                )
                add(
                    "max_findings",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty("description", "Findings to return (default $DEFAULT_FINDINGS, max $MAX_FINDINGS)")
                    },
                )
            },
        )
        add("required", JsonArray().apply { add("package") })
    }

    override val outputSchema: JsonObject = objectSchema(
        "package" to prop("string"),
        "label" to prop("string"),
        "version_name" to prop("string"),
        "version_code" to prop("integer"),
        "min_sdk" to prop("integer"),
        "target_sdk" to prop("integer"),
        "debuggable" to prop("boolean"),
        "apk_size" to prop("integer"),
        "dex_count" to prop("integer"),
        "class_count" to prop("integer"),
        "method_count" to prop("integer"),
        "field_count" to prop("integer"),
        "string_count" to prop("integer"),
        "score" to prop("integer"),
        "grade" to prop("string"),
        "truncated" to prop("boolean"),
        "finding_count" to prop("integer"),
        "native_libs" to arraySchema("string"),
        "findings" to arraySchema("object"),
        "notes" to arraySchema("string"),
    )

    override suspend fun call(params: JsonObject): ToolResult = try {
        val packageName = params.stringOrNull("package")?.trim().orEmpty()

        if (packageName.isEmpty()) {
            return ToolResult.Error("'package' is required", badRequest = true)
        }

        val include = params.stringOrNull("include")?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() } ?: "all"
        val maxFindings = (params.intOrNull("max_findings") ?: DEFAULT_FINDINGS).coerceIn(1, MAX_FINDINGS)

        val review = withContext(Dispatchers.IO) { analyzer.review(context, packageName) }

        if (review == null) {
            return ToolResult.Error("Package '$packageName' is not installed", badRequest = true)
        }

        ToolResult.text(renderText(review, include, maxFindings), buildJson(review, include, maxFindings))
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (e: IllegalArgumentException) {
        ToolResult.Error(e.message ?: "Invalid arguments", badRequest = true)
    } catch (throwable: Throwable) {
        if (throwable is CancellationException) throw throwable

        Timber.e(throwable, "MCP apk_review failed")

        ToolResult.Error("Failed to review package: ${throwable.message ?: throwable.javaClass.simpleName}")
    }

    private fun titleOf(finding: ApkFinding): String {
        val res = ApkFindingText.titleRes(finding.titleKey)

        return if (res != 0) context.getString(res) else finding.titleKey
    }

    private fun buildJson(review: ApkReview, include: String, maxFindings: Int): JsonObject = JsonObject().apply {
        addProperty("package", review.packageName)
        addProperty("label", review.label)
        addProperty("version_name", review.versionName)
        addProperty("version_code", review.versionCode)
        addProperty("min_sdk", review.minSdk)
        addProperty("target_sdk", review.targetSdk)
        addProperty("debuggable", review.debuggable)
        addProperty("apk_size", review.apkSize)
        addProperty("dex_count", review.dexCount)
        addProperty("class_count", review.classCount)
        addProperty("method_count", review.methodCount)
        addProperty("field_count", review.fieldCount)
        addProperty("string_count", review.stringCount)
        addProperty("score", review.score)
        addProperty("grade", review.grade)
        addProperty("truncated", review.truncated)
        addProperty("finding_count", review.findings.size)
        add("native_libs", JsonArray().apply { review.nativeLibs.take(LIST_LIMIT).forEach { add(it) } })

        if (include != "summary") {
            add(
                "findings",
                JsonArray().apply {
                    review.findings.take(maxFindings).forEach { finding ->
                        add(
                            JsonObject().apply {
                                addProperty("id", finding.id)
                                addProperty("severity", finding.severity.name.lowercase(Locale.ROOT))
                                addProperty("title", titleOf(finding))
                                addProperty("key", finding.titleKey)
                                addProperty("score", finding.score)
                                addProperty("count", finding.count)
                                add(
                                    "owners",
                                    JsonArray().apply { finding.owners.forEach { owner -> add(owner.take(OWNER_LENGTH)) } },
                                )
                            },
                        )
                    }
                },
            )
        }

        if (include == "all") {
            add(
                "notes",
                JsonArray().apply { review.notes.take(NOTES_LIMIT).forEach { note -> add(note.take(NOTE_LENGTH)) } },
            )
        }
    }

    private fun renderText(review: ApkReview, include: String, maxFindings: Int): String = buildString {
        append("Package: ").append(review.packageName)
        append(" v").append(review.versionName).append(" (").append(review.versionCode).append(")\n")
        append("SDK: min ").append(review.minSdk).append(", target ").append(review.targetSdk)
        append(", debuggable=").append(review.debuggable).append('\n')
        append("DEX: ").append(review.dexCount).append(" files, ").append(review.dexBytes / 1024).append(" KB, ")
        append(review.classCount).append(" classes, ").append(review.methodCount).append(" methods, ")
        append(review.stringCount).append(" strings\n")
        append("Score: ").append(review.score).append(" (").append(review.grade).append(')')

        if (review.truncated) append(" · the dex scan stopped at the parse budget")

        append('\n')

        if (include != "summary") {
            if (review.findings.isEmpty()) {
                append("No dimension of the review found anything.\n")
            } else {
                append("Findings (").append(review.findings.size).append("):\n")

                review.findings.take(maxFindings).forEach { finding ->
                    append("  [").append(finding.severity.name.lowercase(Locale.ROOT)).append("] ")
                    append(titleOf(finding)).append(" — ").append(finding.count)
                    append(" (-").append(finding.score).append(")")

                    if (finding.owners.isNotEmpty()) {
                        append(": ").append(finding.owners.joinToString(", ") { owner -> owner.take(OWNER_LENGTH) })
                    }

                    append('\n')
                }
            }
        }

        if (include == "all" && review.notes.isNotEmpty()) {
            append("Notes:\n")
            review.notes.take(NOTES_LIMIT).forEach { note -> append("  ").append(note.take(NOTE_LENGTH)).append('\n') }
        }
    }

    private companion object {
        const val DEFAULT_FINDINGS = 20
        const val MAX_FINDINGS = 50
        const val LIST_LIMIT = 40
        const val NOTES_LIMIT = 20
        const val OWNER_LENGTH = 160
        const val NOTE_LENGTH = 200
    }
}
