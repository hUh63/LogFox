package com.f0x1d.logfox.feature.crashes.api.diagnosis

import java.util.Locale

/**
 * 崩溃报告格式化（移植自 CrashLens 1.5.8 的 `Reports`）。
 *
 * 提供 Markdown / JSON / 纯文本三种版式，以及统一的脱敏 [mask]。
 * JSON 为手写序列化（不引任何序列化库），输出 2 空格缩进的格式化文本。
 * 原实现里依赖 `Context` / `Prefs` 的部分（导出到 `getExternalFilesDir`、隐私开关）未移植：
 * 落盘由调用方用自己的 IO 层完成，[mask] 一律生效。
 */
object CrashReportFormatter {

    private val phoneRegex = Regex("""1[3-9]\d{9}""")
    // Bounded quantifiers keep masking O(N) even on huge strings without an '@'.
    private val emailRegex = Regex("""[\w.+-]{1,64}@[\w-]{1,64}\.[A-Za-z0-9]{1,32}(?:\.[A-Za-z]{2,10})?""")
    private val idCardRegex = Regex("""\b\d{17}[\dXx]\b""")
    private val secretRegex = Regex("""(?i)(token|password|pwd|secret|authorization|apikey)([=:]\s*)[^\s,;}]+""")
    private val userDirRegex = Regex("""/data/user/\d+/[\w.]+""")
    private val storageRegex = Regex("""/storage/emulated/0/[\w./-]+""")

    private const val ONE_LINE_LIMIT = 160

    /** 短摘要：`JAVA · java.lang.NullPointerException`（原始 `Reports.brief`）。 */
    fun brief(analysis: CrashAnalysis): String {
        val headline = analysis.headline.ifEmpty { analysis.typeTag }
        return analysis.typeTag + " · " + headline
    }

    /**
     * Markdown 报告（原始 `Reports.markdown`）。
     *
     * 分节：基本信息表 → 中文解读 → 堆栈翻译 → 一键诊断 → 异常链（非空时）→ 原始日志
     * → 崩溃前上下文（与原始日志不同且有内容时）→ 设备与环境（传入 snapshot 时）。
     *
     * @param snapshot 设备快照，为 null 时省略「设备与环境」一节
     * @param appInfo 可选的额外应用信息行（如 `1.2.3 (45) · com.foo`）
     */
    fun markdown(
        analysis: CrashAnalysis,
        snapshot: DeviceSnapshot? = null,
        appInfo: String? = null,
    ): String {
        val event = analysis.event

        val body = buildString {
            append("# 崩溃报告 · ").append(analysis.typeName).append("\n\n")
            append("| 项目 | 内容 |\n|---|---|\n")
            append("| 时间 | ").append(event.timeText.ifEmpty { "未知" }).append(" |\n")
            append("| 应用 | `").append(event.packageName.ifEmpty { "未知" }).append("` |\n")
            if (!appInfo.isNullOrEmpty()) {
                append("| 应用信息 | ").append(oneLine(appInfo)).append(" |\n")
            }
            append("| PID / 线程 | ").append(event.pid).append(" / ").append(event.thread).append(" |\n")
            append("| 异常 | `").append(event.headline).append("` |\n")
            append("| 中文名 | ").append(analysis.headlineText).append(" |\n")
            append("| 消息 | ").append(oneLine(event.message)).append(" |\n\n")

            append("## 中文解读\n\n").append(analysis.summary).append("\n\n")

            append("## 堆栈翻译\n\n```\n").append(analysis.translation).append("\n```\n\n")

            append("## 一键诊断\n\n```\n").append(analysis.diagnosis.toReportText()).append("```\n\n")

            if (analysis.causes.isNotEmpty()) {
                append("## 异常链\n\n")
                for (cause in analysis.causes) {
                    append("- `").append(oneLine(cause.cause)).append("`")
                    if (!cause.cn.isNullOrEmpty()) append(" ⇒ ").append(cause.cn)
                    append('\n')
                }
                append('\n')
            }

            append("## 原始日志\n\n```\n").append(event.raw).append("\n```\n\n")

            if (event.contextLog.isNotEmpty() && event.contextLog != event.raw) {
                append("## 崩溃前上下文\n\n```\n").append(event.contextLog).append("\n```\n\n")
            }

            snapshot?.let { append(it.toMarkdown()).append('\n') }

            append("\n> 本报告由 LogFox 在本地离线生成，未上传任何数据。\n")
        }

        return mask(body)
    }

    /**
     * JSON 报告（原始 `Reports.json`，含 `device` / `cnSummary` / `cnFrames` / `diagnosis` 字段）。
     *
     * 手写序列化 + 2 空格缩进；输出前统一过 [mask]。
     */
    fun json(analysis: CrashAnalysis, snapshot: DeviceSnapshot? = null): String {
        val event = analysis.event
        val diagnosis = analysis.diagnosis

        val diagnosisJson = jsonObject(
            entries = listOf(
                "title" to quote(diagnosis.title),
                "severity" to diagnosis.severity.toString(),
                "severityText" to quote(diagnosis.severityText),
                "confidence" to diagnosis.confidence.toString(),
                "rootCause" to quote(diagnosis.rootCause),
                "module" to quote(diagnosis.module),
                "evidence" to quote(diagnosis.evidence),
                "steps" to jsonArray(diagnosis.steps.map { quote(it) }, "    "),
            ),
            indent = "  ",
        )

        val translatedFramesJson = jsonArray(
            values = analysis.frames.map { frame ->
                jsonObject(
                    entries = listOf(
                        "index" to frame.index.toString(),
                        "frame" to quote(frame.frame),
                        "module" to quote(frame.module.orEmpty()),
                        "semantics" to quote(frame.semantics.orEmpty()),
                        "userCode" to frame.userCode.toString(),
                    ),
                    indent = "    ",
                )
            },
            indent = "  ",
        )

        val deviceJson = jsonObject(
            entries = (snapshot?.entries() ?: emptyList()).map { (key, value) -> key to quote(value) },
            indent = "  ",
        )

        val fields = listOf(
            "type" to quote(analysis.typeTag),
            "typeName" to quote(analysis.typeName),
            "timeText" to quote(event.timeText),
            "pkg" to quote(event.packageName),
            "pid" to event.pid.toString(),
            "thread" to quote(event.thread),
            "headline" to quote(event.headline),
            "headlineText" to quote(analysis.headlineText),
            "message" to quote(event.message),
            "severity" to diagnosis.severity.toString(),
            "confidence" to diagnosis.confidence.toString(),
            "frames" to jsonArray(event.frames.map { quote(it) }, "  "),
            "causes" to jsonArray(event.causes.map { quote(it) }, "  "),
            "translatedFrames" to translatedFramesJson,
            "diagnosis" to diagnosisJson,
            "diagnosisText" to quote(diagnosis.toReportText()),
            "cnSummary" to quote(analysis.summary),
            "cnFrames" to quote(analysis.translation),
            "device" to deviceJson,
            "raw" to quote(event.raw),
        )

        return mask(jsonObject(fields, indent = ""))
    }

    /**
     * 纯文本报告（原始 `Reports.plain`）。
     *
     * @param snapshot 设备快照，为 null 时省略「设备信息」一节
     * @param appInfo 可选的额外应用信息行
     */
    fun plain(
        analysis: CrashAnalysis,
        snapshot: DeviceSnapshot? = null,
        appInfo: String? = null,
    ): String {
        val event = analysis.event

        val body = buildString {
            append("═══ 崩溃报告 ═══\n")
            append("时间：").append(event.timeText.ifEmpty { "未知" }).append('\n')
            append("类型：").append(analysis.typeName).append('\n')
            append("应用：").append(event.packageName.ifEmpty { "未知" })
            append("（PID ").append(event.pid).append("）\n")
            append("线程：").append(event.thread).append('\n')
            append("异常：").append(event.headline).append('\n')
            if (event.message.isNotEmpty()) {
                append("消息：").append(event.message).append('\n')
            }
            if (!appInfo.isNullOrEmpty()) {
                append("应用信息：").append(appInfo).append('\n')
            }
            append('\n')

            append(analysis.summary).append("\n\n")
            append(analysis.translation).append('\n')

            append("\n──────── 一键诊断 ────────\n")
            append(analysis.diagnosis.toReportText()).append('\n')

            if (event.causes.isNotEmpty()) {
                append("\n──────── 异常链 ────────\n")
                for (cause in event.causes) {
                    append(cause).append('\n')
                }
            }

            append("\n──────── 原始堆栈 ────────\n")
            append(event.raw).append('\n')

            if (event.contextLog.isNotEmpty() && event.contextLog != event.raw) {
                append("\n──────── 崩溃前上下文 ────────\n")
                append(event.contextLog).append('\n')
            }

            if (snapshot != null) {
                append("\n──────── 设备信息 ────────\n")
                for ((key, value) in snapshot.entries()) {
                    append(key).append('：').append(value).append('\n')
                }
            }

            append("\n由 LogFox 生成 · 本地离线 · 无任何数据上传\n")
        }

        return mask(body)
    }

    /**
     * 脱敏（原始 `Reports.mask` 的 6 条正则，顺序一致）。
     *
     * 手机号 / 邮箱 / 身份证 / token 等凭据 / `/data/user/<id>/…` / `/storage/emulated/0/…`。
     * 空输入返回空串。
     */
    fun mask(text: String): String {
        var result = text

        result = phoneRegex.replace(result, "1**********")
        if ('@' in result) {
            result = emailRegex.replace(result, "***@***.***")
        }
        result = idCardRegex.replace(result, "******************")
        result = secretRegex.replace(result) { match ->
            val key = match.groupValues[1]
            val separator = match.groupValues[2]
            key + separator + "***"
        }
        result = userDirRegex.replace(result, "/data/user/0/***")
        result = storageRegex.replace(result, "/storage/emulated/0/***")

        return result
    }

    // ── 内部工具 ────────────────────────────────────────────────────────────────

    /** 单行化 + 截断（原始 `Reports.oneLine`）。 */
    private fun oneLine(text: String?): String {
        if (text == null) return ""
        val single = text.replace("\n", " ").replace("|", "\\|")
        if (single.length <= ONE_LINE_LIMIT) return single
        return single.substring(0, ONE_LINE_LIMIT) + "…"
    }

    /** JSON 对象：`indent` 为闭合大括号那一行的缩进，成员行再缩进 2 格（键自动加引号）。 */
    private fun jsonObject(entries: List<Pair<String, String>>, indent: String): String {
        if (entries.isEmpty()) return "{}"

        return entries.joinToString(separator = ",\n", prefix = "{\n", postfix = "\n$indent}") { (key, value) ->
            "$indent  ${quote(key)}: $value"
        }
    }

    /** JSON 数组：元素已是 JSON 字面量文本。 */
    private fun jsonArray(values: List<String>, indent: String): String {
        if (values.isEmpty()) return "[]"

        return values.joinToString(separator = ",\n", prefix = "[\n", postfix = "\n$indent]") { value ->
            "$indent  $value"
        }
    }

    /** 字符串字面量转义（含控制字符）。 */
    private fun quote(value: String): String = buildString {
        append('"')
        for (char in value) {
            when (char) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                else -> if (char < ' ') {
                    append("\\u").append(String.format(Locale.US, "%04x", char.code))
                } else {
                    append(char)
                }
            }
        }
        append('"')
    }
}
