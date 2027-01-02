package com.f0x1d.logfox.feature.crashes.api.diagnosis

import java.util.Locale

/**
 * 结构化诊断器（移植自 CrashLens 1.5.8 的 `Diagnoser`，并扩展了症状规则引擎）。
 *
 * 输入一个已解析的崩溃事件，输出标题 / 严重级别 / 置信度 / 根因 / 责任模块 / 关键证据 / 修复步骤。
 * 匹配顺序：Native / ANR 专用分支 → [CrashSymptomRules]（异常类+消息+关键帧的症状规则）→
 * [CrashKnowledgeBase] 异常类词典 → 基于堆栈的通用推断。
 */
object CrashDiagnoser {

    /** native 帧里指向应用自带 so 的模式（原实现 `matches(".*#\\d+\\s+pc\\s+\\S+\\s+/data/(app|data)/.*")`）。 */
    private val nativeAppSoRegex = Regex(""".*#\d+\s+pc\s+\S+\s+/data/(app|data)/.*""")

    /** 预编译：堆栈帧里的顶层异常类名（inferModule 每次调用都要用）。 */
    private val topFrameClassRegex = Regex("""^at\s+([\p{L}\p{N}_$.]+)""")

    /**
     * 诊断一个崩溃事件。
     *
     * 任何内部异常都会被吞掉并返回原实现的「诊断未完成」结果（title=诊断未完成，confidence=40），
     * 保证调用方拿到的永远是一份可渲染的诊断。
     */
    fun diagnose(event: ParsedCrashEvent): CrashDiagnosis =
        try {
            diagnoseInner(event)
        } catch (throwable: Throwable) {
            CrashDiagnosis(
                title = "诊断未完成",
                severity = 2,
                confidence = 25,
                rootCause = "分析过程出现异常：" + throwable.javaClass.simpleName,
                module = "",
                evidence = "",
                steps = listOf("请复制原始堆栈反馈给作者"),
                confidenceBasis = "诊断引擎内部异常，未完成规则匹配",
            )
        }

    private fun diagnoseInner(event: ParsedCrashEvent): CrashDiagnosis {
        val headline = event.headline
        val lowerHeadline = headline.lowercase(Locale.ROOT)
        val topFrame = CrashTranslator.topUserFrame(event)
        // The top frame's translation (module + semantics, several regexes and a lower-case per
        // frame) was rebuilt three times per diagnosis: once here for the module guess, once
        // for the "top frame is framework/ROM" check and once more inside the fallback branch.
        val topFrameRow = topFrame?.let { frame ->
            runCatching { CrashTranslator.toFrame(0, frame, event.packageName) }.getOrNull()
        }
        val packageName = event.packageName
        val contextLog = event.contextLog

        var severity = 3

        // Confidence starts low and is earned by concrete evidence. It used to start at 55 and
        // gain a flat 30 for "has frames + has a top frame", so every crash with a stack trace
        // ended up clamped at 92-96% and the number told the user nothing. The weights below
        // follow what actually makes a rule more or less certain (specific sig rule > known
        // exception class > generic stack guess), and the penalties cover the cases that make it
        // blurrier (obfuscated frames, top frame inside the framework). Final range: 25..95.
        var confidence = CONFIDENCE_BASE

        if (event.frames.isNotEmpty()) confidence += 8
        if (event.causes.isNotEmpty()) confidence += 5
        if (topFrame != null) confidence += 10

        val topFrameObfuscated = topFrame != null && CrashTranslator.isObfuscatedFrame(topFrame)
        val hasLocatedFrame = event.frames.any { CrashTranslator.hasSourceLine(it) }
        val hasAppFrame = packageName.isNotEmpty() &&
            event.frames.any { it.contains(packageName.substringBefore(':')) }

        if (hasLocatedFrame && !topFrameObfuscated) confidence += 6
        if (hasAppFrame) confidence += 5

        val basis = mutableListOf<String>()
        val penalties = mutableListOf<String>()

        if (event.frames.isNotEmpty()) basis += "含堆栈帧"
        if (event.causes.isNotEmpty()) basis += "含 Caused by 异常链"
        if (topFrame != null) {
            basis += if (topFrameObfuscated) "存在已混淆的工程帧" else "顶层帧可定位"
        }
        if (hasAppFrame) basis += "含应用自身代码帧"
        if (hasLocatedFrame && !topFrameObfuscated) basis += "堆栈带源码行号"

        var title = ""
        var root = ""
        var module = ""
        var evidence = ""
        val steps = mutableListOf<String>()
        var symptomMatched = false

        when (event.kind) {
            CrashKind.NATIVE -> {
                title = "Native 层崩溃"
                severity = 3

                var keyFrame = ""
                for (frame in event.frames) {
                    if (frame.contains("/data/app") || frame.contains("lib")) {
                        keyFrame = frame
                        break
                    }
                }

                val appSo = event.frames.any { nativeAppSoRegex.matches(it) }

                root = buildString {
                    append("崩溃发生在 C/C++ 层（")
                    append(CrashKnowledgeBase.signalText(CrashTranslator.parseSignal(event.message)))
                    append("），")
                    append(
                        if (appSo) {
                            "堆栈中包含应用自带的 so 库，很可能是 so 内部空指针/野指针或与系统 ABI 不匹配。"
                        } else {
                            "堆栈主要落在系统库，常见于 GPU/驱动、WebView/Chromium 或第三方 SDK 的 so。"
                        },
                    )
                }
                module = if (appSo) "应用 native 库（.so）" else "系统库 / 第三方 SDK so"
                basis += if (appSo) "崩溃帧命中应用自带 so" else "崩溃帧落在系统/第三方 so"
                confidence += if (appSo) 46 else 30
                confidence = minOf(92, confidence)
                evidence = if (keyFrame.isEmpty()) "见原始 tombstone 段" else "关键帧：" + CrashTranslator.shortLib(keyFrame)
                steps += "确认 APK 是否包含全部 ABI（尤其 arm64-v8a），并核对 so 版本与加载顺序"
                steps += "用 addr2line 解析崩溃 pc 地址，定位到具体源码行"
                steps += "若涉及 GPU/WebView，尝试关闭硬件加速或升级 WebView 内核复测"
                steps += "开启 tombstone 日志（logcat -b crash）保留完整 native backtrace"
            }

            CrashKind.ANR -> {
                title = "主线程阻塞导致 ANR"
                severity = 3

                val reason = event.message
                root = CrashKnowledgeBase.anrReason(reason) +
                    "。ANR 的本质是主线程在 5 秒内没有处理完输入事件（或广播/服务超时）。"

                val lockWait = contextLog.contains("held by") || contextLog.contains("waiting to lock")
                val mainThreadIo = contextLog.contains("FileInputStream") ||
                    contextLog.contains("SQLite") ||
                    contextLog.contains("SharedPreferences") ||
                    contextLog.contains("open(")

                if (reason.isNotEmpty()) {
                    basis += "有 ANR reason"
                    confidence += 10
                }
                if (lockWait) {
                    root += " 日志中出现锁等待（held by / waiting to lock），高度怀疑锁竞争或死锁。"
                    steps += "排查 synchronized / ReentrantLock 的持有时长，避免在主线程等待后台锁"
                    basis += "日志存在锁等待证据"
                    confidence += 16
                }
                if (mainThreadIo) {
                    root += " 日志中出现主线程 IO 调用，主线程磁盘读写是 ANR 的常见来源。"
                    steps += "把 SharedPreferences / 数据库 / 文件读写搬到子线程（apply、协程 IO 调度器）"
                    basis += "日志存在主线程 IO 证据"
                    confidence += 12
                }

                module = "主线程任务 / 业务逻辑"
                evidence = if (reason.isEmpty()) "见 ANR reason 段" else "Reason：$reason"
                steps += "用 StrictMode 检测主线程磁盘与网络调用"
                steps += "检查 onReceive / onStartCommand / onCreate 中的耗时操作并异步化"
                steps += "关注耗时曲线：可用 Perfetto / Trace 抓取主线程调用栈"
                confidence = minOf(93, confidence + 8)
            }

            else -> {
                val symptom = CrashSymptomRules.match(event)
                if (symptom != null) {
                    symptomMatched = true
                    basis += "命中症状规则「" + symptom.title + "」"
                    title = symptom.title
                    severity = symptom.severity
                    root = symptom.rootCause
                    module = symptom.module.ifEmpty { inferModule(topFrame, packageName, topFrameRow?.module) }
                    evidence = symptom.evidence.ifEmpty {
                        if (topFrame != null) "最可能位置：$topFrame" else ""
                    }
                    steps += symptom.steps
                    confidence += symptom.confidenceBoost
                } else {
                    val info = CrashKnowledgeBase.exceptionInfo(headline)
                    title = when {
                        info != null -> info.cn
                        headline.isEmpty() -> "未分类崩溃"
                        else -> headline
                    }

                    if (info != null) {
                        root = info.meaning
                        steps += info.fixes
                        basis += "异常类词典匹配（" + info.cn + "）"
                        confidence += 20
                    } else {
                        penalties += "异常类未收录（按堆栈推断）"
                        root = buildString {
                            append("内置异常词典未收录 ")
                            append(headline.ifEmpty { "该异常" })
                            append("；")
                            if (topFrame != null) {
                                append("根据调用栈推断，最可能出错位置见关键证据，建议优先修复其中最内层 Caused by 对应的代码。")
                            } else {
                                append("日志中没有可用的堆栈帧，需结合 Caused by 与崩溃前日志判断。")
                            }
                        }
                    }

                    module = inferModule(topFrame, packageName, topFrameRow?.module)
                    if (topFrame != null) {
                        evidence = "最可能位置：$topFrame"
                    }

                    when {
                        lowerHeadline.contains("outofmemory") -> {
                            root = "内存申请失败：堆内存或 native 内存耗尽。多为大图/大集合/泄漏累积导致。"
                            basis += "堆内存耗尽特征"
                            steps.add(0, "用 Android Studio Memory Profiler / LeakCanary 抓取内存快照")
                            steps += "图片按目标尺寸采样（inSampleSize / Glide override）并及时释放"
                            steps += "避免在静态变量中长期持有 Activity / View / Context"
                            confidence = minOf(95, confidence + 6)
                        }

                        lowerHeadline.contains("stackoverflow") -> {
                            root = "调用栈溢出：递归没有终止条件，或布局/依赖无限展开。"
                            steps.add(0, "为递归补充终止条件，改用迭代实现")
                            steps += "检查布局层级与 ConstraintLayout 循环引用"
                            confidence = minOf(95, confidence + 6)
                        }

                        lowerHeadline.contains("networkonmainthread") -> {
                            root = "在 UI 线程执行了网络请求（Android 3.0+ 直接抛异常）。"
                            steps.add(0, "把请求放进协程 / 线程池 / Retrofit 异步接口")
                            confidence = minOf(95, confidence + 8)
                        }
                    }

                    if (topFrame != null) {
                        val owner = topFrameRow?.module.orEmpty()
                        if (owner.contains("系统框架") || owner.contains("ROM")) {
                            root += " 顶层帧位于系统框架，可能是 ROM 兼容问题或应用传入参数非法。"
                            penalties += "顶层帧位于系统框架"
                            confidence -= 8
                        }
                    }
                }
            }
        }

        if (!symptomMatched && event.causes.isNotEmpty()) {
            // Prefer the deepest cause that actually carries a message: the very last link is
            // often a bare `Caused by: java.lang.RuntimeException` without any explanation.
            val deepest = event.rootCause.ifEmpty { event.causes.last() }
            val deepestClass = CrashTranslator.classOf(deepest)
            val info = CrashKnowledgeBase.exceptionInfo(deepestClass)
            if (info != null) {
                root += " 深层真因：" + deepestClass + "（" + info.cn + "）"
                steps.add(
                    0,
                    "优先修复深层原因：" + if (info.fixes.isEmpty()) info.cause else info.fixes[0],
                )
            }
            if (evidence.isEmpty() && event.causes.isNotEmpty()) {
                evidence = "异常链：${CrashTranslator.trimText(deepest, 200)}"
            }
        }

        if (topFrameObfuscated) {
            penalties += "顶层帧是混淆帧"
            confidence -= 8

            if (evidence.isNotEmpty()) evidence += "（混淆后的帧，导入 mapping.txt 后可还原）"

            steps += "在「崩溃详情 → 菜单 → 清除 mapping / 导入 mapping」导入构建对应的 mapping.txt，堆栈会自动还原成真实类名与方法名"
        }

        if (steps.isEmpty()) {
            steps += "复查崩溃前 10 秒的业务操作路径，定位触发入口"
            steps += "在可疑代码处添加 try/catch 与日志，缩小范围"
        }

        confidence = maxOf(25, minOf(95, confidence))

        val basisText = buildString {
            if (basis.isNotEmpty()) append(basis.joinToString("、"))
            if (penalties.isNotEmpty()) {
                if (isNotEmpty()) append("；")
                append("扣分项：").append(penalties.joinToString("、"))
            }
        }

        return CrashDiagnosis(
            title = title,
            severity = severity,
            confidence = confidence,
            rootCause = root,
            module = module.ifEmpty { "未知模块" },
            evidence = evidence,
            steps = steps.toList(),
            confidenceBasis = basisText,
        )
    }

    private const val CONFIDENCE_BASE = 20

    /** 责任模块兜底：优先用顶层帧的类名判断，其次按包名，最后给通用文案。 */
    private fun inferModule(topFrame: String?, packageName: String, translatedModule: String? = null): String {
        if (topFrame != null) {
            val owner = translatedModule
                ?: runCatching { CrashTranslator.toFrame(0, topFrame, packageName).module }.getOrNull()
            if (!owner.isNullOrEmpty()) return owner
            val classMatch = topFrameClassRegex.find(topFrame)
            if (classMatch != null) {
                val byPrefix = CrashKnowledgeBase.moduleFor(classMatch.groupValues[1])
                if (!byPrefix.isNullOrEmpty()) return byPrefix
            }
        }
        return if (packageName.isNotEmpty()) "业务代码（${packageName.substringBefore(':')}）" else "未知模块"
    }
}
