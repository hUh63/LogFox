package com.f0x1d.logfox.feature.crashes.api.diagnosis

/**
 * 逐帧中文翻译器（移植自 CrashLens 1.5.8 的 `Translator`）。
 *
 * 纯函数，无 Android 依赖：类名/方法名拆解、责任模块判断、异常链与堆栈的中文摘要。
 * 行号、方法语义、模块归属全部来自 [CrashKnowledgeBase]。
 */
object CrashTranslator {

    /** Java 帧：`at com.foo.Bar.baz(Bar.kt:12)`（类名/方法名允许 Unicode 与 D8 合成名里的 `-`） */
    private val javaFrameRegex = Regex("""^at\s+([\p{L}\p{N}_$.\-<>]+)\.([\p{L}\p{N}_$\-<>]+)\((.*?)\)$""")

    /** Native 帧：`#01 pc 00000000000123ab  /data/app/.../libfoo.so (Foo::bar+12)` */
    private val nativeFrameRegex = Regex("""^#(\d+)\s+pc\s+([0-9a-fA-F]+)\s+(\S+)(?:\s+\((.*?)\))?.*""")

    private val signalRegex = Regex("""signal (\d+)""")

    /** R8 内联帧的伪源文件（`at a.b(r8-map-id-xxxx:12)`）。 */
    private val r8SourceRegex = Regex("""\(r8-map-id-[0-9a-fA-F]+:""")

    /** 帧的类名前缀（`at com.foo.Bar.baz(` 的 `com.foo.Bar`）。 */
    private val frameClassPrefixRegex = Regex("""^at\s+([\p{L}\p{N}_$.\-]+)\.""")

    /** 真实源文件行号（`Foo.kt:12` / `Bar.java:34`）。 */
    private val sourceLineRegex = Regex("""\([^()\s]+\.(?:kt|java):\d+\)""")

    /**
     * 该帧是否已被 R8/ProGuard 混淆：伪源文件标记 `r8-map-id-…`、`Unknown Source`，或类名只剩
     * 1~3 个小写字母/数字（R8 默认把类重命名为 `a` / `b` / `uk` / `a0`）。
     *
     * 用于两件事：降低置信度（看不清真实位置），以及在诊断里提示导入 mapping.txt 还原。
     */
    fun isObfuscatedFrame(frame: String): Boolean {
        val trimmed = frame.trim()

        if (r8SourceRegex.containsMatchIn(trimmed) || trimmed.contains("(Unknown Source")) return true

        val className = frameClassPrefixRegex.find(trimmed)?.groupValues?.get(1) ?: return false
        val simple = className.substringAfterLast('.')

        return simple.length in 1..3 && simple.all { it.isLowerCase() || it.isDigit() }
    }

    /** 平台/官方库帧：这些帧的行号说明不了应用自己的代码位置。 */
    private val systemFrameRegex = Regex(
        """^at\s+(?:java\.|android\.|androidx\.|com\.android\.|com\.google\.|kotlin\.|kotlinx\.|dalvik\.)""",
    )

    /** 该帧是否带真实源码行号（排除混淆帧与无行号的系统帧）。 */
    fun hasSourceLine(frame: String): Boolean =
        !isObfuscatedFrame(frame) &&
            !systemFrameRegex.containsMatchIn(frame.trim()) &&
            sourceLineRegex.containsMatchIn(frame)

    private const val MAX_MESSAGE_CHARS = 300
    private const val MAX_CAUSE_CHARS = 220
    private const val SHORT_ROW_LIMIT = 12

    /**
     * 从 `java.lang.NullPointerException: msg` / `Foo$Bar.baz(Foo.java:12)` 里取异常类名或类名。
     * 与原始 `Translator.classOf` 一致：先砍掉 `: ` 之后，再砍掉 `(` 之后。
     */
    fun classOf(text: String?): String {
        if (text == null) return ""

        var value = text.trim()
        val colon = value.indexOf(": ")
        if (colon > 0) value = value.substring(0, colon)
        val paren = value.indexOf('(')
        if (paren > 0) value = value.substring(0, paren)
        return value.trim()
    }

    /** 取 so 路径最后一段（`/data/app/xx/libfoo.so` → `libfoo.so`）。空输入回落为「未知库」。 */
    fun shortLib(path: String?): String {
        if (path.isNullOrEmpty()) return "未知库"
        return path.substringAfterLast('/').ifEmpty { "未知库" }
    }

    /** 从 `signal 11 / SIGSEGV` 之类的消息里取 signal 编号，取不到按 11（SIGSEGV）算。 */
    fun parseSignal(message: String?): Int {
        if (message == null) return 11
        val match = signalRegex.find(message) ?: return 11
        return match.groupValues[1].toIntOrNull() ?: 11
    }

    /**
     * 这一帧是否属于用户自己的代码（类名命中包名或其前两段）。
     *
     * 与原始 `Translator.isUser` 一致：`com.foo.bar` 的包名会退化成 `com.foo` 前缀来比较。
     */
    fun isUserCode(className: String, packageName: String?): Boolean {
        if (packageName.isNullOrEmpty()) return false

        val firstDot = packageName.indexOf('.')
        val secondDot = if (firstDot <= 0) -1 else packageName.indexOf('.', firstDot + 1)
        val shortPackage = if (firstDot <= 0 || secondDot <= 0) packageName else packageName.substring(0, secondDot)

        return className.startsWith(shortPackage) || className.startsWith(packageName)
    }

    /**
     * 翻译单帧（CrashLens `Translator.toRow`）。
     *
     * @param index 帧序号
     * @param frame 帧原文
     * @param packageName 当前崩溃应用的包名，用来判断 `userCode`
     */
    fun toFrame(index: Int, frame: String, packageName: String?): TranslatedFrame {
        val raw = frame.trim()

        val javaMatch = javaFrameRegex.matchEntire(raw)
        if (javaMatch == null) {
            val nativeMatch = nativeFrameRegex.matchEntire(raw)
                ?: return TranslatedFrame(
                    index = index,
                    frame = raw,
                    semantics = null,
                    module = CrashKnowledgeBase.moduleFor(raw),
                    userCode = false,
                )

            val path = nativeMatch.groupValues[3]
            val symbol = nativeMatch.groupValues.getOrElse(4) { "" }
            val userLib = path.contains("lib") && !path.contains("/system/") && !path.contains("/apex/")

            val semantics = buildString {
                append("本地库调用 ").append(shortLib(path))
                if (symbol.isNotEmpty()) append("，符号 ").append(symbol)
                append("（无 Java 行号，需 so 符号表）")
            }

            return TranslatedFrame(
                index = index,
                frame = raw,
                semantics = semantics,
                module = if (userLib) "应用自带 native 库" else "Native 库",
                userCode = userLib,
            )
        }

        val className = javaMatch.groupValues[1]
        val methodName = javaMatch.groupValues[2]
        val sourceLine = javaMatch.groupValues[3]
        val userCode = isUserCode(className, packageName)

        val methodSemantics = CrashKnowledgeBase.methodSemantics(methodName)
        val semantics = buildString {
            if (!methodSemantics.isNullOrEmpty()) append(methodSemantics).append(" · ")
            append(className).append('.').append(methodName)
            if (sourceLine.isNotEmpty()) append('（').append(sourceLine).append('）')
        }

        return TranslatedFrame(
            index = index,
            frame = raw,
            semantics = semantics,
            module = if (userCode) "你的应用代码（优先检查这里）" else CrashKnowledgeBase.moduleOrFallback(className),
            userCode = userCode,
        )
    }

    /** 翻译整个堆栈（CrashLens `Translator.rows`）。 */
    fun rows(event: ParsedCrashEvent): List<TranslatedFrame> =
        event.frames.mapIndexed { index, frame -> toFrame(index, frame, event.packageName) }

    /**
     * 最可能的出错位置（CrashLens `Translator.topUserFrame`）。
     *
     * 优先返回第一帧命中应用包名的 Java 帧；没有则回落到最顶层帧；堆栈为空时返回 null。
     */
    fun topUserFrame(event: ParsedCrashEvent): String? {
        var firstBusinessFrame: String? = null

        for (frame in event.frames) {
            val match = javaFrameRegex.matchEntire(frame.trim())

            if (match != null) {
                val className = match.groupValues[1]
                if (isUserCode(className, event.packageName)) return frame

                val system = className.startsWith("java.") ||
                    className.startsWith("android.") ||
                    className.startsWith("androidx.") ||
                    className.startsWith("com.android.") ||
                    className.startsWith("com.google.") ||
                    className.startsWith("kotlin.") ||
                    className.startsWith("kotlinx.") ||
                    className.startsWith("dalvik.")
                if (!system && firstBusinessFrame == null) firstBusinessFrame = frame
            } else if (firstBusinessFrame == null && frame.trim().startsWith("at ")) {
                firstBusinessFrame = frame
            }
        }

        return firstBusinessFrame ?: event.frames.firstOrNull()
    }

    /** 异常标题的中文名（CrashLens `Translator.headline`）。 */
    fun headlineText(event: ParsedCrashEvent): String {
        CrashKnowledgeBase.exceptionInfo(event.headline)?.let { return it.cn }

        return when (event.kind) {
            CrashKind.ANR -> "应用无响应（ANR）"
            CrashKind.NATIVE -> "Native 层崩溃"
            else -> if (event.headline.isEmpty()) "未分类异常" else event.headline
        }
    }

    /** 异常链逐层翻译（`Caused by:` 由外到内）。 */
    fun translateCauses(event: ParsedCrashEvent): List<CauseTranslation> =
        event.causes.map { cause ->
            CauseTranslation(cause = cause, cn = CrashKnowledgeBase.exceptionInfo(classOf(cause))?.cn)
        }

    /**
     * 中文摘要（CrashLens `Translator.summary`）：类型/应用/PID/时间 + 异常释义 + 异常链 + 最可能出错位置。
     *
     * @param detailed 是否追加「常见成因」（原实现的 `z` 参数）
     */
    fun summary(event: ParsedCrashEvent, detailed: Boolean = true): String = buildString {
        append("【").append(event.typeName).append("】")
        append(event.packageName.ifEmpty { "未知应用" })
        if (event.pid > 0) append("（PID ").append(event.pid).append("）")
        append(" 于 ").append(event.timeText).append(" 崩溃。\n")

        when (event.kind) {
            CrashKind.NATIVE -> {
                append("崩溃类型：")
                append(CrashKnowledgeBase.signalText(parseSignal(event.message)))
                append('\n')
            }

            CrashKind.ANR -> {
                append("阻塞原因：")
                append(CrashKnowledgeBase.anrReason(event.message))
                append('\n')
            }

            else -> {
                val info = CrashKnowledgeBase.exceptionInfo(event.headline)
                if (info != null) {
                    append("异常类型：").append(event.headline).append(" —— ").append(info.cn)
                    append("\n含义：").append(info.meaning).append('\n')
                    if (event.message.isNotEmpty()) {
                        append("系统消息：").append(trimText(event.message, MAX_MESSAGE_CHARS)).append('\n')
                    }
                    if (detailed) {
                        append("常见成因：").append(info.cause).append('\n')
                    }
                } else {
                    append("异常类型：").append(event.headline.ifEmpty { "未识别" }).append('\n')
                    if (event.message.isNotEmpty()) {
                        append("系统消息：").append(trimText(event.message, MAX_MESSAGE_CHARS)).append('\n')
                    }
                }
            }
        }

        if (event.causes.isNotEmpty()) {
            append("异常链（由外到内，最后一层通常才是真因）：\n")
            event.causes.forEachIndexed { index, cause ->
                append("  ").append(index + 1).append(". ").append(trimText(cause, MAX_CAUSE_CHARS))
                CrashKnowledgeBase.exceptionInfo(classOf(cause))?.let { append("  ⇒ ").append(it.cn) }
                append('\n')
            }
        }

        val topFrame = topUserFrame(event)
        if (topFrame != null) {
            val row = toFrame(0, topFrame, event.packageName)
            append("最可能的出错位置：").append(row.frame).append('\n')
            val module = row.module.orEmpty()
            if (module.isNotEmpty()) append("责任模块：").append(module)
            val semantics = row.semantics.orEmpty()
            if (semantics.isNotEmpty()) append("，动作：").append(semantics)
            append('\n')
        } else if (event.frames.isNotEmpty()) {
            append("最顶层调用：").append(event.frames[0]).append('\n')
        }
    }.trim()

    /**
     * 完整中文翻译（CrashLens `Translator.full`）：摘要 + 修复建议 + 逐帧对照。
     *
     * @param detailed 为 false 时逐帧对照只列前 12 帧（原实现行为）
     */
    fun full(
        event: ParsedCrashEvent,
        detailed: Boolean = true,
        // Reusable inputs: `analyze` already computed both and the old signature recomputed
        // them here (every frame translated twice, two summaries built, one of each discarded)
        frameRows: List<TranslatedFrame> = rows(event),
        summaryText: String = summary(event, detailed),
    ): String = buildString {
        append("──────── 中文翻译 ────────\n")
        append(summaryText)
        append('\n')

        val info = CrashKnowledgeBase.exceptionInfo(event.headline)
        if (info != null && info.fixes.isNotEmpty()) {
            append("\n修复建议：\n")
            info.fixes.forEachIndexed { index, fix ->
                append("  ").append(index + 1).append(". ").append(fix).append('\n')
            }
        }

        if (event.frames.isNotEmpty()) {
            append("\n堆栈逐帧对照：\n")
            val size = if (detailed) frameRows.size else minOf(frameRows.size, SHORT_ROW_LIMIT)
            for (index in 0 until size) {
                val row = frameRows[index]
                append("  #").append(index).append(' ')
                val module = row.module
                if (!module.isNullOrEmpty()) append('[').append(module).append("] ")
                append(row.semantics?.takeIf { it.isNotEmpty() } ?: row.frame)
                append('\n')
            }
            if (size < frameRows.size) {
                append("  … 其余 ").append(frameRows.size - size).append(" 帧为框架/系统内部调用\n")
            }
        }
    }

    /** 单行化并截断（原始 `Translator.trim`）。 */
    internal fun trimText(text: String?, maxChars: Int): String {
        if (text == null) return ""
        val single = text.replace("\n", " ")
        if (single.length <= maxChars) return single
        return single.substring(0, maxChars) + "…"
    }
}
