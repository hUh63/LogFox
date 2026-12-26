package com.f0x1d.logfox.feature.crashes.api.diagnosis

/**
 * 崩溃诊断引擎的数据模型（纯 Kotlin 数据类，无 Android 依赖）。
 *
 * 移植自 CrashLens 1.5.8 的 `CrashEvent` / `Diagnoser.Result` / `Translator.Row`：
 * 去掉了存储与 UI 字段（id / starred / note / channelName …），只保留诊断链路需要的部分。
 */

/** 崩溃大类（对应 CrashLens `CrashEvent.type`：0 JAVA / 1 ANR / 2 NATIVE / 3 OTHER）。 */
enum class CrashKind {
    JAVA,
    ANR,
    NATIVE,
    UNKNOWN,
    ;

    /** 中文类型名（CrashLens `CrashEvent.typeName()`）。 */
    val typeName: String
        get() = when (this) {
            JAVA -> "Java 崩溃"
            ANR -> "应用无响应"
            NATIVE -> "Native 崩溃"
            UNKNOWN -> "异常终止"
        }

    /** 英文短标签（CrashLens `CrashEvent.typeTag()`）。 */
    val typeTag: String
        get() = when (this) {
            JAVA -> "JAVA"
            ANR -> "ANR"
            NATIVE -> "NATIVE"
            UNKNOWN -> "OTHER"
        }

    companion object {
        /** 由 CrashLens 的整型 type 转换（0/1/2/其他）。 */
        fun fromType(type: Int): CrashKind = when (type) {
            0 -> JAVA
            1 -> ANR
            2 -> NATIVE
            else -> UNKNOWN
        }
    }
}

/**
 * 从日志文本解析出的崩溃事件（CrashLens `CrashEvent` 的只读子集）。
 *
 * @property kind 崩溃大类
 * @property headline 异常名 / 标题（如 `java.lang.NullPointerException`、`应用无响应（ANR）`）
 * @property message 异常消息（如 `Attempt to invoke … on a null object reference`、`signal 11 / SIGSEGV`）
 * @property packageName 出崩溃的包名（解析不到时为空串）
 * @property pid 进程号（解析不到时为 0）
 * @property thread 出错线程名，默认 `main`
 * @property causes `Caused by:` 异常链，由外到内
 * @property rootCause 最深层、且带可读消息的 `Caused by:` 原文（没有异常链时为空串）
 * @property frames 堆栈帧原文（已去掉日志前缀，Java 帧上限 120、Native 帧上限 160）
 * @property raw 原始日志文本（已做长度上限保护）
 * @property contextLog 崩溃前后的上下文日志（CrashLens 的 `CrashEvent.contextLog`，ANR 的锁等待 / 主线程 IO 判定用它）
 * @property timeText 崩溃时间文本，解析不到时为空串
 */
data class ParsedCrashEvent(
    val kind: CrashKind = CrashKind.UNKNOWN,
    val headline: String = "",
    val message: String = "",
    val packageName: String = "",
    val pid: Int = 0,
    val thread: String = "main",
    val causes: List<String> = emptyList(),
    val rootCause: String = "",
    val frames: List<String> = emptyList(),
    val raw: String = "",
    val contextLog: String = "",
    val timeText: String = "",
) {

    /** 类型中文名。 */
    val typeName: String get() = kind.typeName

    /** 类型英文标签。 */
    val typeTag: String get() = kind.typeTag

    /** 应用标签（包名为空时回落为「未知进程」）。 */
    val appLabel: String get() = packageName.ifEmpty { "未知进程" }

    /** 是否解析出了任何有价值的内容。 */
    val hasContent: Boolean
        get() = headline.isNotEmpty() ||
            message.isNotEmpty() ||
            frames.isNotEmpty() ||
            causes.isNotEmpty()
}

/**
 * 结构化诊断结果（CrashLens `Diagnoser.Result`）。
 *
 * @property title 诊断结论标题（如「空指针异常」「主线程阻塞导致 ANR」）
 * @property severity 严重级别：3 严重 / 2 警告 / 1 提示
 * @property confidence 置信度百分比（25..95）
 * @property confidenceBasis 置信度的判定依据（命中哪条规则、有哪些证据 / 扣分项）
 * @property rootCause 根因分析
 * @property module 责任模块
 * @property evidence 关键证据（可能为空串）
 * @property steps 修复步骤（有序）
 */
data class CrashDiagnosis(
    val title: String = "",
    val severity: Int = 2,
    val confidence: Int = 60,
    val rootCause: String = "",
    val module: String = "",
    val evidence: String = "",
    val steps: List<String> = emptyList(),
    val confidenceBasis: String = "",
) {

    /** 置信度的定性档位：≥80 高，≥55 中，其余低。 */
    val confidenceLevelText: String
        get() = when {
            confidence >= 80 -> "高"
            confidence >= 55 -> "中"
            else -> "低"
        }

    /** 严重级别中文（CrashLens：3 严重 / 2 警告 / 其他 提示）。 */
    val severityText: String
        get() = when (severity) {
            3 -> "严重"
            2 -> "警告"
            else -> "提示"
        }

    /**
     * 生成与原实现 `Diagnoser.Result.sb` 完全一致的「一键诊断」正文：
     * 诊断结论 / 严重级别 / 置信度 / 根因分析 / 责任模块 / 关键证据（非空时）/ 修复步骤。
     */
    fun toReportText(): String = buildString {
        append("诊断结论：").append(title).append('\n')
        append("严重级别：").append(severityText).append('\n')
        append("置信度：").append(confidence).append("%（").append(confidenceLevelText).append("）\n")
        if (confidenceBasis.isNotEmpty()) {
            append("置信度依据：").append(confidenceBasis).append('\n')
        }
        append("根因分析：").append(rootCause).append('\n')
        append("责任模块：").append(module).append('\n')
        if (evidence.isNotEmpty()) {
            append("关键证据：").append(evidence).append('\n')
        }
        append("修复步骤：\n")
        steps.forEachIndexed { index, step ->
            append("  ").append(index + 1).append(". ").append(step).append('\n')
        }
    }
}

/**
 * 单帧的中文翻译（CrashLens `Translator.Row`）。
 *
 * @property index 帧序号（从 0 开始）
 * @property frame 帧原文（已 trim）
 * @property semantics 语义：方法语义 + 类名.方法名（+ 行号），或 native 帧的中文说明；无法解读时为 null
 * @property module 责任模块（如「你的应用代码（优先检查这里）」「Android 系统框架（ROM）」）；无法判断时为 null
 * @property userCode 是否命中当前应用自己的包名（优先排查的帧）
 */
data class TranslatedFrame(
    val index: Int,
    val frame: String,
    val semantics: String? = null,
    val module: String? = null,
    val userCode: Boolean = false,
) {
    /** 一行式展示（对应原实现 `  #i [模块] 语义` 的正文部分）。 */
    fun toDisplayText(): String = buildString {
        append('#').append(index).append(' ')
        if (!module.isNullOrEmpty()) append('[').append(module).append("] ")
        append(semantics ?: frame)
    }
}

/**
 * 一条异常链的中文解读（CrashLens `Translator.summary` 里「异常链」段用到的数据）。
 *
 * @property cause `Caused by:` 后的原文
 * @property cn 命中的中文异常名，未命中时为 null
 */
data class CauseTranslation(
    val cause: String,
    val cn: String? = null,
)

/**
 * 一次崩溃日志分析的完整结果，供 UI / 报告直接消费。
 *
 * @property event 解析出的崩溃事件
 * @property diagnosis 结构化诊断
 * @property frames 逐帧中文翻译
 * @property headlineText 异常中文名（CrashLens `Translator.headline`）
 * @property summary 中文摘要（CrashLens `Translator.summary`）
 * @property translation 完整中文翻译（CrashLens `Translator.full`，含逐帧对照）
 * @property causes 异常链中文解读
 */
data class CrashAnalysis(
    val event: ParsedCrashEvent = ParsedCrashEvent(),
    val diagnosis: CrashDiagnosis = CrashDiagnosis(),
    val frames: List<TranslatedFrame> = emptyList(),
    val headlineText: String = "",
    val summary: String = "",
    val translation: String = "",
    val causes: List<CauseTranslation> = emptyList(),
) {

    val kind: CrashKind get() = event.kind
    val typeName: String get() = event.kind.typeName
    val typeTag: String get() = event.kind.typeTag
    val headline: String get() = event.headline
    val message: String get() = event.message
    val packageName: String get() = event.packageName
    val pid: Int get() = event.pid
    val thread: String get() = event.thread
    val raw: String get() = event.raw
    val timeText: String get() = event.timeText
    val appLabel: String get() = event.appLabel

    /**
     * 这段日志是否真的解析出了崩溃内容。
     *
     * 为 false 时 UI 应展示「未识别到崩溃信息」而不是一份空报告
     * （对应原实现 `CrashParser.build` 返回 null 的情形）。
     */
    val hasContent: Boolean get() = event.hasContent

    companion object {
        /** 解析不出任何内容时的空结果。 */
        val EMPTY: CrashAnalysis = CrashAnalysis(
            event = ParsedCrashEvent(),
            diagnosis = CrashDiagnosis(
                title = "未识别到崩溃信息",
                severity = 1,
                confidence = 40,
                rootCause = "这段日志里没有出现异常类型、堆栈帧或 ANR/Native 崩溃标记，无法给出诊断。",
                module = "未知",
                evidence = "",
                steps = listOf(
                    "确认日志中是否包含 FATAL EXCEPTION / ANR in / Fatal signal 等崩溃标记",
                    "若只有应用自定义日志，请直接查看原始上下文",
                ),
            ),
            frames = emptyList(),
            headlineText = "",
            summary = "",
            translation = "",
            causes = emptyList(),
        )
    }
}
