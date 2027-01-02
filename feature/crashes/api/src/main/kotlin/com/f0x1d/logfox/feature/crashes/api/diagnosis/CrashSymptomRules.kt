package com.f0x1d.logfox.feature.crashes.api.diagnosis

import java.util.Locale

/**
 * 一条「症状」级别诊断的结论。
 *
 * 与 [CrashKnowledgeBase.ExceptionInfo]（按异常类名匹配）不同，这里匹配的是「异常类 + 消息 +
 * 关键堆栈帧」组合出来的具体故障模式：同样一个 IllegalStateException，Room schema 校验失败与
 * Fragment 状态异常需要完全不同的解释和修复步骤。
 */
data class CrashSymptom(
    val title: String,
    val severity: Int = 3,
    val confidenceBoost: Int = 35,
    val rootCause: String,
    val module: String,
    val evidence: String = "",
    val steps: List<String> = emptyList(),
)

/**
 * 崩溃症状规则库。
 *
 * 纯函数、无 Android 依赖。规则按「越具体越靠前」的顺序匹配，第一条命中即返回。
 */
object CrashSymptomRules {

    private val roomHashRegex = Regex(
        """Expected identity hash:\s*([0-9a-fA-F]+)\s*,\s*found:\s*([0-9a-fA-F]+)""",
    )
    private val missingTableRegex = Regex("""no such (?:table|column):?\s*([^\s,;)]+)""", RegexOption.IGNORE_CASE)
    private val constraintRegex = Regex("""constraint failed:\s*([^\s,;)]+(?:\.[^\s,;)]+)?)""", RegexOption.IGNORE_CASE)
    private val serviceNameRegex = Regex("""Unable to bind to service\s+([^\s@{]+)""")
    // `[\s\S]*` (not `.*`) so a multi-line message keeps everything after the code; anchored
    // on the first `[` so an unrelated `[2]` earlier in the message cannot be taken for the
    // code, and up to 12 digits because real business codes are not limited to six
    private val rpcCodeRegex = Regex("""^\s*\[(\d{1,12})]\s*:?\s*([\s\S]*)""")
    private val parcelSizeRegex = Regex("""data parcel size\s+(\d+)\s+bytes""", RegexOption.IGNORE_CASE)
    private val permissionRegex = Regex("""(?:requires|does not have|needs)\s+(android\.permission\.[A-Z0-9_]+)""")
    private val missingClassRegex = Regex("""Didn't find class\s+\"?([^\s\"]+)\"?(\s+on path:.*)?""")
    private val missingSoRegex = Regex("""(?:No implementation found for|dlopen failed:)\s*(?:library\s+\"?([^\s\"]+)\"?|(.+))""")
    // ART words the NPE for a method call as "Attempt to invoke ... method '...'", but for a
    // field it says "Attempt to read from field '...'" / "Attempt to write to field '...'" -
    // the old pattern only knew the method wording and the second group never matched anything
    private val npeTargetRegex = Regex(
        """Attempt to (?:invoke [a-z ]*?method|read from field|write to field)\s+'([^']+)'""",
    )

    // Kotlin's own non-null check (1.4+ throws java.lang.NullPointerException with this text):
    // names the method and the parameter instead of a field
    private val kotlinNpeRegex = Regex(
        """Parameter specified as non-null is null: method ([\w.$]+), parameter (\w+)""",
    )

    // Java's three wordings: "Index: 5, Size: 3", "Invalid index 3, size is 3", "length=5; index=-1"
    private val indexRegex = Regex(
        """(?:index[ :=]+(-?\d+).*?(?:length|size)(?:\s+is)?[ =:]+(\d+))|(?:length[ =]+(\d+);\s*index[ =]+(-?\d+))""",
        RegexOption.IGNORE_CASE,
    )
    private val activityComponentRegex = Regex("""Unable to (?:start|create|bind to) (?:activity|service|receiver)?\s*\{?[^}]*?([\w.]+/[\w.$]+)""")
    private val frameClassRegex = Regex("""^at\s+([\p{L}\p{N}_$.]+)""")

    /** 匹配一条症状规则；没有命中返回 null。 */
    fun match(event: ParsedCrashEvent): CrashSymptom? {
        if (event.kind == CrashKind.NATIVE || event.kind == CrashKind.ANR) return null

        val headline = event.headline
        val message = event.message
        val lowerHeadline = headline.lowercase(Locale.ROOT)
        val lowerMessage = message.lowercase(Locale.ROOT)
        val causeText = event.rootCause.ifEmpty { event.causes.lastOrNull().orEmpty() }
        val allText = buildString {
            append(headline).append('\n').append(message)
            if (causeText.isNotEmpty()) append('\n').append(causeText)
            for (cause in event.causes) append('\n').append(cause)
            for (frame in event.frames) append('\n').append(frame)
        }
        val lowerAll = allText.lowercase(Locale.ROOT)
        val topFrame = relevantFrame(event)

        // ── 0. 堆内存耗尽（OutOfMemoryError） ──────────────────────────────────
        // Was left to the generic dictionary entry, whose fix list is about bitmaps and static
        // leaks. The message itself says what is full ("<1% of heap free", "until OOM") and the
        // stack says where the last allocation happened: a view inflater for a list row means a
        // collection/cache grew without a bound, not an oversized image.
        if (lowerHeadline.contains("outofmemoryerror") ||
            (lowerAll.contains("failed to allocate") && lowerAll.contains("until oom"))
        ) {
            val allocationFailure = lowerMessage.contains("failed to allocate") ||
                lowerMessage.contains("until oom") || lowerMessage.contains("heap free")
            val inflatePath = lowerAll.contains("layoutinflater") || lowerAll.contains("recyclerview") ||
                lowerAll.contains("materialtextview") || lowerAll.contains("typeface") ||
                lowerAll.contains("textview")
            val collectionPath = lowerAll.contains("arraylist") || lowerAll.contains("linkedhashmap") ||
                lowerAll.contains("hashmap") || lowerAll.contains("copyof") ||
                lowerAll.contains("arraydeque")
            // OutOfMemoryError is not only the Java heap: a thread slot, a file descriptor, a
            // CursorWindow or a large native allocation can be the resource that ran out, and
            // the message says which one (this used to live in a second, unreachable OOM rule)
            val nativeResource = when {
                lowerMessage.contains("unable to create new native thread") ||
                    lowerMessage.contains("pthread_create") ->
                    "线程创建失败（每个线程约 1MB 栈 + 内核资源）"
                lowerMessage.contains("cursorwindow") -> "CursorWindow 分配失败（一次读出过大的结果集）"
                lowerMessage.contains("file descriptor") || lowerMessage.contains("too many open files") ->
                    "文件描述符耗尽（句柄未关闭）"
                lowerMessage.contains("bitmap") -> "Bitmap / 图形缓冲的大块分配失败"
                else -> null
            }
            val oomTitle = if (allocationFailure) "内存耗尽（堆已满，分配失败）" else "内存溢出（OutOfMemoryError）"
            val oomRoot = buildString {
                append("进程申请内存时堆已占满")
                if (allocationFailure) {
                    append("（日志里的 \"Failed to allocate … until OOM\" / \"<1% of heap free\" 表示最后一次分配失败，GC 已经腾不出空间）")
                }
                append("。")
                when {
                    nativeResource != null -> append("本次具体是「").append(nativeResource)
                        .append("」：Java 堆未耗尽时也可能因为线程数、文件描述符或 native 分配上限而抛 OOM。")
                    inflatePath -> append("堆栈落在视图构建/列表布局阶段（LayoutInflater / RecyclerView / TextView），通常是某个列表、缓冲或缓存没有上限地累积，" +
                        "给新行 inflate 时连几百字节都申请不到，而不是单张大图。")
                    collectionPath -> append("堆栈里有集合扩容（Arrays.copyOf / ArrayList / HashMap 等），多为某个集合或缓存只增不减。")
                    else -> append("常见成因：大图未压缩、列表/缓存无限增长、流未关闭或内存泄漏累积。")
                }
                append("优先检查：日志缓冲区、历史记录、图片/预览缓存、静态集合与持有 Activity 的单例。")
            }
            val oomSteps = mutableListOf(
                "用 Android Studio Memory Profiler 抓取 hprof，按类排序看哪一个集合/字符串占了最多堆内存",
                "给所有缓冲/缓存/列表加容量与内存预算：超出时淘汰最旧的数据，而不是只增不减",
                "列表不要一次提交整份超大数据集；分页或只保留可见窗口，并避免为每一行再保存一份格式化副本",
            )
            if (inflatePath) {
                oomSteps += "在列表 layout 前检查数据量；列表项布局尽量扁平、少嵌套，避免 inflate 时再分配"
            }
            oomSteps += "排查静态变量 / 单例是否持有 Activity、View、Context，改为 ApplicationContext 或在生命周期结束时释放"

            return CrashSymptom(
                title = oomTitle,
                severity = 3,
                confidenceBoost = 40,
                rootCause = oomRoot,
                module = moduleOfFrame(topFrame) ?: "内存占用（缓冲 / 缓存 / 集合）",
                evidence = buildEvidence("分配失败", message.take(200), topFrame),
                steps = oomSteps,
            )
        }

        // ── 1. Room 结构校验失败（hash 不一致） ─────────────────────────────────
        if (lowerAll.contains("room cannot verify the data integrity")) {
            val hash = roomHashRegex.find(allText)
            val detail = if (hash != null) {
                "期望哈希 ${hash.groupValues[1]}，实际 ${hash.groupValues[2]}。"
            } else {
                ""
            }
            return CrashSymptom(
                title = "Room 数据库结构校验失败（schema 版本不匹配）",
                confidenceBoost = 42,
                rootCause = "Room 打开数据库时校验身份哈希不一致：实体/表结构被修改，但 @Database 的 version 没有提升，" +
                    "或迁移脚本不完整、覆盖安装/降级安装后数据文件与当前版本不匹配。$detail",
                module = "应用数据库（Room/SQLite）",
                evidence = buildEvidence("Room identity hash", hash?.value, topFrame),
                steps = listOf(
                    "提升 @Database(version = N) 的版本号，并为每个版本补齐 Migration（核对导出的 schema JSON）",
                    "不要把 fallbackToDestructiveMigration 当作正式修复，它会在线上抹掉用户数据",
                    "若只是开发调试阶段，清理应用数据或卸载重装可恢复；线上需发布修复版本迁移旧库",
                ),
            )
        }

        // ── 2. Room / SQLite 表或列缺失、迁移不完整 ────────────────────────────
        if (lowerAll.contains("no such table") ||
            lowerAll.contains("no such column") ||
            lowerAll.contains("migration didn't properly handle")
        ) {
            val missing = missingTableRegex.find(allText)?.groupValues?.get(1)
            return CrashSymptom(
                title = "数据库表结构缺失或迁移不完整",
                confidenceBoost = 40,
                rootCause = "SQLite 找不到期望的表或列" +
                    (if (missing != null) "（$missing）" else "") +
                    "：升级后迁移脚本漏建表/漏加列，或读取的是旧版本数据库文件。",
                module = "应用数据库（Room/SQLite）",
                evidence = buildEvidence("缺失对象", missing, topFrame),
                steps = listOf(
                    "对照 Room 导出的 schema 检查所有 Migration 是否建表、加列、补索引",
                    "确认 @Database 的 entities 与当前版本的迁移链完整（不要跳版本）",
                    "检查是否存在多进程同时打开数据库或从备份恢复了旧库文件",
                ),
            )
        }

        // ── 3. SQLite 约束冲突 ────────────────────────────────────────────────
        if (lowerHeadline.contains("sqliteconstraintexception") ||
            lowerAll.contains("unique constraint failed") ||
            lowerAll.contains("not null constraint failed") ||
            lowerAll.contains("foreign key constraint failed") ||
            lowerAll.contains("check constraint failed")
        ) {
            val constraint = constraintRegex.find(allText)?.groupValues?.get(1)
            return CrashSymptom(
                title = "数据库约束冲突（写入违反表约束）",
                confidenceBoost = 38,
                rootCause = "SQLite 拒绝了写入：" + (constraint?.let { "违反约束 $it" } ?: message.ifEmpty { "约束条件不满足" }) +
                    "。常见于重复主键/唯一索引、必填列为 null 或外键指向不存在的行。",
                module = "应用数据库（Room/SQLite）",
                evidence = buildEvidence("约束", constraint, topFrame),
                steps = listOf(
                    "DAO 的 @Insert/@Update 使用合适的 OnConflictStrategy（REPLACE / IGNORE），或在写入前先判重",
                    "核对实体的 NOT NULL 默认值与写入对象，避免把 null 塞进非空列",
                    "检查外键级联与外键对象的写入顺序",
                ),
            )
        }

        // ── 4. X5 / TBS WebView 子进程服务绑定失败 ─────────────────────────────
        if (lowerMessage.contains("unable to bind to service") &&
            (lowerAll.contains("com.tencent.smtt") || lowerAll.contains("x5childprocessservice") ||
                lowerAll.contains("childprocessservice"))
        ) {
            val service = serviceNameRegex.find(message)?.groupValues?.get(1)
            val x5Frame = event.frames.firstOrNull {
                it.contains("ChildProcessService") || it.contains("X5ChildProcessService")
            }
            return CrashSymptom(
                title = "WebView（X5/TBS）沙箱进程服务绑定失败",
                confidenceBoost = 46,
                rootCause = "沙箱子进程在绑定 WebView 服务 " + (service ?: "ChildProcessService") +
                    " 时 onBind 抛出 RuntimeException（原生内核抛出或被系统限制）：X5 内核解压/校验失败、" +
                    "内核文件缺失或被清理、或 WebView 子进程环境异常都会触发。",
                module = "腾讯 X5/TBS WebView 内核",
                evidence = buildEvidence("异常帧", x5Frame, topFrame),
                steps = listOf(
                    "清理应用 WebView/X5 内核缓存后重试，确认存储空间充足（内核解压需要空间）",
                    "升级 TBS/X5 内核或关闭 X5 改用系统 WebView，并核对设备 ABI 与内核版本",
                    "检查是否在 onBind 前主进程被系统杀进程/清理数据；对子进程崩溃做隔离上报",
                    "若应用不需要 WebView 沙箱，可关闭 WebView 多进程（android:process 配置）规避",
                ),
            )
        }

        // ── 5. 通用 Service 绑定失败 ───────────────────────────────────────────
        if (lowerMessage.contains("unable to bind to service")) {
            val service = serviceNameRegex.find(message)?.groupValues?.get(1)
            return CrashSymptom(
                title = "Service 绑定失败（onBind 抛出异常）",
                confidenceBoost = 34,
                rootCause = "绑定 Service " + (service ?: "") +
                    " 时其 onBind() 抛出异常，异常栈在 Caused by 中；Android 会把 onBind 的异常包装成" +
                    " RuntimeException 导致进程退出。",
                module = moduleOfFrame(topFrame) ?: "Service 所在进程",
                evidence = buildEvidence("绑定目标", service, topFrame),
                steps = listOf(
                    "检查该 Service 的 onBind() 实现，不要在 onBind 中执行可能抛异常/耗时的初始化",
                    "在 onBind 内部 try/catch 并返回 null，把错误状态暴露给调用方",
                    "确认 Intent 参数、Service 是否在同一进程以及权限声明是否正确",
                ),
            )
        }

        // ── 6. RPC 业务异常（如 RpcException） ─────────────────────────────────
        // The class name has to END with RpcException: `contains` also matched a class such as
        // `NotRpcExceptionImpl`, and the two endsWith branches it used to be OR-ed with were
        // always implied by the contains
        if (headline.endsWith("RpcException") || headline.endsWith("RPCException")) {
            val rpc = rpcCodeRegex.find(message)
            val code = rpc?.groupValues?.get(1)
            val detail = rpc?.groupValues?.get(2)?.trim().orEmpty().ifEmpty { message }
            return CrashSymptom(
                title = "远程服务调用失败（RPC 业务异常）",
                confidenceBoost = 42,
                rootCause = "RPC 调用返回业务错误" + (if (code != null) " [$code]" else "") + "：" + detail +
                    "。通常由服务端限流/超时/登录态失效引起，也可能是客户端未按约定处理业务异常，" +
                    "在子线程被直接抛出导致进程退出。",
                module = moduleOfFrame(topFrame) ?: "第三方 SDK / 远程服务（RPC）",
                evidence = buildEvidence("RPC 错误码", code, topFrame),
                steps = listOf(
                    "在 RPC 调用外层统一识别业务错误码（如超时/限流），做重试、降级或提示用户而不是抛出",
                    "检查触发帧（见关键证据）是否有网络可用性/登录态判断",
                    "若异常来自第三方 SDK 内部线程，升级 SDK 并携带错误码与服务端排查",
                ),
            )
        }

        // ── 7. Activity / Service / Receiver / Application 启动失败 ────────────
        if (lowerMessage.contains("unable to start activity") ||
            lowerMessage.contains("unable to create activity") ||
            lowerMessage.contains("unable to instantiate activity")
        ) {
            val component = activityComponentRegex.find(message)?.groupValues?.get(1)
            return CrashSymptom(
                title = "Activity 启动失败（启动阶段抛出异常）",
                confidenceBoost = 34,
                rootCause = "启动 Activity " + (component ?: "") +
                    " 时在 onCreate / 视图初始化阶段抛出异常，并被包装成 RuntimeException；真正根因在 Caused by。",
                module = moduleOfFrame(topFrame) ?: "Activity 业务代码",
                evidence = buildEvidence("目标组件", component, topFrame),
                steps = listOf(
                    "优先修复 Caused by 中的真实异常（空指针、资源缺失、初始化顺序等）",
                    "检查 onCreate 中的 setContentView / ViewBinding / Intent 参数解析是否缺少判空",
                    "检查启动时依赖的初始化（数据库、SDK）是否在主线程之外完成或已就绪",
                ),
            )
        }
        if (lowerMessage.contains("unable to create service") ||
            lowerMessage.contains("unable to start service") ||
            lowerMessage.contains("unable to instantiate service")
        ) {
            val component = activityComponentRegex.find(message)?.groupValues?.get(1)
            return CrashSymptom(
                title = "Service 创建/启动失败",
                confidenceBoost = 34,
                rootCause = "Service " + (component ?: "") +
                    " 在 onCreate / onStartCommand 阶段抛出异常，被包装成 RuntimeException；根因见 Caused by。",
                module = moduleOfFrame(topFrame) ?: "Service 业务代码",
                evidence = buildEvidence("目标组件", component, topFrame),
                steps = listOf(
                    "优先修复 Caused by 中的真实异常",
                    "检查 onStartCommand 中的启动参数解析、前台通知渠道与 startForeground 调用",
                    "把耗时初始化移出 Service 创建流程，避免 ANR/启动超时",
                ),
            )
        }
        if (lowerMessage.contains("unable to start receiver") ||
            lowerMessage.contains("unable to instantiate receiver")
        ) {
            val component = activityComponentRegex.find(message)?.groupValues?.get(1)
            return CrashSymptom(
                title = "广播接收器处理失败（onReceive 抛出异常）",
                confidenceBoost = 34,
                rootCause = "BroadcastReceiver " + (component ?: "") +
                    " 在 onReceive 中抛出异常；广播接收器运行在主线程且不允许耗时操作。",
                module = moduleOfFrame(topFrame) ?: "广播接收业务代码",
                evidence = buildEvidence("目标组件", component, topFrame),
                steps = listOf(
                    "把 onReceive 中的耗时操作交给 WorkManager/协程/前台服务",
                    "修复 Caused by 中的真实异常并对 Intent extras 判空",
                ),
            )
        }
        if (lowerMessage.contains("unable to create application") || lowerMessage.contains("unable to instantiate application")) {
            return CrashSymptom(
                title = "Application 初始化失败",
                confidenceBoost = 36,
                rootCause = "Application.onCreate 或自定义 Application 构造阶段抛出异常，进程在启动最开始就退出。",
                module = moduleOfFrame(topFrame) ?: "Application 初始化代码",
                evidence = buildEvidence("首帧", topFrame, null),
                steps = listOf(
                    "逐步排查 Application.onCreate 中的初始化（崩溃统计、数据库、推送、热更新等 SDK）",
                    "为每个初始化步骤加上独立 try/catch，避免单个 SDK 初始化失败拖垮整个进程",
                    "检查多进程场景下只应在主进程初始化的组件是否被重复初始化",
                ),
            )
        }

        // ── 8. Binder 事务过大 ─────────────────────────────────────────────────
        if (lowerAll.contains("transactiontoolargeexception") || lowerAll.contains("data parcel size")) {
            val size = parcelSizeRegex.find(allText)?.groupValues?.get(1)
            return CrashSymptom(
                title = "Binder 事务过大（超过 1MB 上限）",
                confidenceBoost = 40,
                rootCause = "跨进程传递的数据超过 Binder 事务缓冲区上限" + (if (size != null) "（本次 $size 字节）" else "") +
                    "。常见于 Intent/Bundle 携带大图片、长字符串、大列表，或保存状态过大。",
                module = moduleOfFrame(topFrame) ?: "IPC / 页面传参",
                evidence = buildEvidence("parcel 大小", size?.let { "$it bytes" }, topFrame),
                steps = listOf(
                    "大对象改为落盘/数据库/文件 URI，跨页面只传 id 或路径",
                    "检查 onSaveInstanceState 里保存的数据体积（不要保存大 Bitmap/列表）",
                    "把大结果拆成小批次或使用 ContentProvider/Pipe 传输",
                ),
            )
        }

        // ── 9. 前台服务启动限制（Android 12+/14+） ─────────────────────────────
        if (lowerAll.contains("foregroundservicedidnotstartintimeexception") ||
            lowerAll.contains("foregroundservicestartnotallowedexception") ||
            lowerAll.contains("did not then call startforeground") ||
            lowerAll.contains("foreground service did not start in time")
        ) {
            return CrashSymptom(
                title = "前台服务启动超时或被系统限制",
                confidenceBoost = 42,
                rootCause = "通过 startForegroundService() 启动服务后没有在超时时间内调用 startForeground()，" +
                    "或在后台/后台启动限制场景下不允许启动前台服务（Android 12+ / 14+ 更严格）。",
                module = moduleOfFrame(topFrame) ?: "前台服务 / 通知代码",
                evidence = buildEvidence("约束点", "startForegroundService → startForeground 超时", topFrame),
                steps = listOf(
                    "在 Service.onStartCommand 的第一时间调用 startForeground(通知 id, 通知)，不要放在异步回调里",
                    "检查通知渠道是否已创建、通知 id 是否合法（为 0 会直接抛异常）",
                    "在 Android 12+ / 14+ 上先判断前台服务启动限制（ForegroundServiceStartNotAllowedException），按场景改用 WorkManager 或用户交互触发",
                ),
            )
        }

        // ── 10. 窗口令牌 / 弹窗失败 ─────────────────────────────────────────────
        // The condition used to end with a bare `lowerAll.contains("windowmanager")`, and
        // `lowerAll` includes every stack frame: `android.view.WindowManagerGlobal` /
        // `WindowManagerImpl` are in the stack of almost every dialog, toast or popup crash, so
        // any unrelated NPE/IndexOutOfBounds with such a frame - and every WindowLeaked - was
        // diagnosed as "invalid window token" and masked rules 16/17/18 and all of Extra.
        // WindowLeaked itself is handled by the dedicated rule in CrashSymptomRulesExtra.
        if (lowerHeadline.contains("badtoken") ||
            lowerMessage.contains("unable to add window") ||
            lowerMessage.contains("is not valid; is your activity running") ||
            lowerMessage.contains("token null is not valid")
        ) {
            val detail = message.take(200)
            return CrashSymptom(
                title = "窗口令牌失效（弹窗/悬浮窗无法显示）",
                confidenceBoost = 36,
                rootCause = "创建窗口或弹窗时使用的 Activity/Window token 已失效：Activity 已销毁、" +
                    "使用了非 Activity Context（Application Context），或悬浮窗权限/类型不正确。" +
                    (if (detail.isNotEmpty()) " 系统消息：$detail" else ""),
                module = moduleOfFrame(topFrame) ?: "UI / 弹窗代码",
                evidence = buildEvidence("系统消息", detail.take(180), topFrame),
                steps = listOf(
                    "弹窗前检查 Activity 的 isFinishing / isDestroyed / isChangingConfigurations，并使用 Activity Context",
                    "避免在后台或页面销毁后的回调里展示 Dialog/Toast",
                    "悬浮窗使用 TYPE_APPLICATION_OVERLAY（Android 8+），并在 show 之前用 Settings.canDrawOverlays(context) 动态检查权限",
                ),
            )
        }

        // ── 11. Fragment 生命周期状态异常 ──────────────────────────────────────
        if (lowerAll.contains("can not perform this action after onsaveinstancestate") ||
            (lowerAll.contains("fragment") && (
                lowerAll.contains("not attached") || lowerAll.contains("already added") ||
                    lowerAll.contains("is not attached") || lowerAll.contains("no view found for id")
                ))
        ) {
            return CrashSymptom(
                title = "Fragment 生命周期状态异常",
                confidenceBoost = 34,
                rootCause = "Fragment 事务或访问发生在非法生命周期阶段：状态已保存（onSaveInstanceState 之后）仍 commit、" +
                    "Fragment 已 detach 仍访问 View/Activity，或重复 add 同一 Fragment。",
                module = moduleOfFrame(topFrame) ?: "Fragment / 页面导航代码",
                evidence = buildEvidence("首帧", topFrame, null),
                steps = listOf(
                    "事务提交前判断 isStateSaved / isAdded，必要时用 commitAllowingStateLoss（并评估状态丢失）",
                    "在 Fragment 中使用 viewLifecycleOwner 并在 onDestroyView 清理视图引用",
                    "页面导航统一走 Navigation 组件，避免重复 add / 手动替换引起状态不一致",
                ),
            )
        }

        // ── 12. 权限拒绝 ────────────────────────────────────────────────────────
        // Android 14's foreground-service message ("Starting FGS with type ... requires
        // permissions: ...") also says "requires permission": without the exclusion this
        // generic rule swallowed it before the dedicated rule in CrashSymptomRulesExtra could
        // explain the FGS type/permission requirement
        if (lowerHeadline.contains("securityexception") &&
            !lowerAll.contains("starting fgs") &&
            (lowerAll.contains("permission denial") || lowerAll.contains("does not have") ||
                lowerAll.contains("requires android.permission") || lowerAll.contains("requires permission"))
        ) {
            val permission = permissionRegex.find(allText)?.groupValues?.get(1)
            return CrashSymptom(
                title = "缺少权限被系统拒绝",
                confidenceBoost = 40,
                rootCause = "调用受保护 API 缺少权限" + (if (permission != null) "（$permission）" else "") +
                    "：Manifest 未声明、运行时未授予，或 Android 新版本对后台/敏感权限的限制。" +
                    "详情：" + message.take(160),
                module = moduleOfFrame(topFrame) ?: "系统权限相关代码",
                evidence = buildEvidence("权限", permission, topFrame),
                steps = listOf(
                    "确认 AndroidManifest 声明了所需权限，并在运行时按 Android 版本申请/检查",
                    "对 Android 11+ / 13+ / 14+ 的新受限权限（后台定位、通知、媒体、附近设备）做版本分支",
                    "调用前用 ContextCompat.checkSelfPermission 判断，缺少时走降级分支而不是直接调用",
                ),
            )
        }

        // ── 13. 存储 / 文件系统错误 ─────────────────────────────────────────────
        if (lowerAll.contains("no space left on device") || lowerAll.contains("enospc") ||
            lowerAll.contains("eacces (permission denied)") || lowerAll.contains("read-only file system")
        ) {
            val noSpace = lowerAll.contains("no space") || lowerAll.contains("enospc")
            return CrashSymptom(
                title = if (noSpace) "存储空间不足（ENOSPC）" else "文件访问被拒绝（EACCES）",
                confidenceBoost = 38,
                rootCause = if (noSpace) {
                    "写入文件/数据库时设备存储已满或 inode 耗尽，I/O 操作失败。"
                } else {
                    "应用没有访问目标路径的权限或路径处于只读分区（分区权限、Scoped Storage、SELinux）。"
                },
                module = moduleOfFrame(topFrame) ?: "存储 / 文件读写代码",
                evidence = buildEvidence("线索", message.take(160), topFrame),
                steps = if (noSpace) {
                    listOf(
                        "写入前检查可用空间并给出清理提示，分批写入避免超大文件",
                        "捕获 IOException 后清理临时文件并回退，不要直接抛出到主线程",
                    )
                } else {
                    listOf(
                        "应用私有数据写到 filesDir/cacheDir，共享文件使用 MediaStore/SAF",
                        "检查 Android 11+ 分区存储与目标路径权限，读写前做可访问性判断",
                    )
                },
            )
        }

        // ── 14. JNI / so 加载失败 ───────────────────────────────────────────────
        if (lowerHeadline.contains("unsatisfiedlinkerror") || lowerHeadline.contains("nolinkageerror")) {
            val symbol = missingSoRegex.find(message)?.let { it.groupValues[1].ifEmpty { it.groupValues[2] } }
            return CrashSymptom(
                title = "本地库（JNI .so）加载或符号缺失",
                confidenceBoost = 40,
                rootCause = "System.loadLibrary / JNI 调用失败" + (if (symbol != null) "：$symbol" else "") +
                    "。常见于 APK 缺少对应 ABI 的 so、so 依赖链缺失、架构不匹配（32/64 位）或符号被裁剪。",
                module = moduleOfFrame(topFrame) ?: "应用 native 库（.so）",
                evidence = buildEvidence("缺失项", symbol, topFrame),
                steps = listOf(
                    "确认 APK 打包了设备 ABI（arm64-v8a / armeabi-v7a）对应的 so，且依赖 so 完整",
                    "检查 build.gradle 的 ndk abiFilters 与 packaging 是否把必需 so 排除掉",
                    "核对 JNI 方法签名/包名（No implementation found for 通常是 RegisterNatives 或签名不一致）",
                ),
            )
        }

        // ── 15. 类加载失败 ──────────────────────────────────────────────────────
        if (lowerHeadline.contains("classnotfoundexception") || lowerHeadline.contains("noclassdeffounderror")) {
            val missing = missingClassRegex.find(message)?.groupValues?.get(1)
            return CrashSymptom(
                title = "类加载失败（运行时找不到类）",
                confidenceBoost = 36,
                rootCause = "运行时找不到类" + (if (missing != null) " $missing" else "") +
                    "：依赖未打包、被 R8/ProGuard 裁剪/混淆，或反射使用的类名与 keep 规则不一致。",
                module = moduleOfFrame(topFrame) ?: "类加载 / 依赖配置",
                evidence = buildEvidence("缺失类", missing, topFrame),
                steps = listOf(
                    "为反射/序列化使用的类补充正确的 keep 规则，确认依赖已进入 APK",
                    "检查是否启用了 minify 后出现（release-only），对比 debug 包验证",
                    "多 dex 场景确认该类的 dex 被正确加载（必要时检查 multidex 配置）",
                ),
            )
        }

        // ── 16. 空指针：提取出具体的调用点 ──────────────────────────────────────
        // `NullPointerException$Kotlin` is not a class that exists in ART: Kotlin <= 1.3 threw
        // kotlin.KotlinNullPointerException and 1.4+ throws java.lang.NullPointerException with
        // the "Parameter specified as non-null" message
        if (headline.endsWith("NullPointerException") || headline.endsWith("KotlinNullPointerException")) {
            val target = npeTargetRegex.find(message)?.let {
                it.groupValues[1]
            } ?: kotlinNpeRegex.find(message)?.let {
                it.groupValues[1] + "#" + it.groupValues[2]
            }
            if (target != null) {
                val kt = headline.contains("Kotlin") || message.contains("Parameter specified as non-null")
                return CrashSymptom(
                    title = if (kt) "空指针异常（Kotlin 非空断言失败）" else "空指针异常（访问了 null 对象）",
                    confidenceBoost = 34,
                    rootCause = (if (kt) "Kotlin 的 !! 非空断言在运行时遇到 null" else "代码对一个 null 对象调用了方法/字段") +
                        "：$target。结合关键帧定位该对象为什么没有初始化。",
                    module = moduleOfFrame(topFrame) ?: "业务代码",
                    evidence = buildEvidence("空对象调用", target.take(200), topFrame),
                    steps = listOf(
                        "在关键帧附近检查该对象的创建/注入/异步赋值路径，访问前判空或使用 ?. / ?:",
                        "如果是 findViewById/回调结果，确认生命周期与数据返回时机（可能在页面销毁后才到达）",
                        "必要时用 requireNotNull/checkNotNull 在赋值处尽早暴露问题并给出清晰信息",
                    ),
                )
            }
        }

        // ── 17. 下标越界：提取出具体 index/length ───────────────────────────────
        if (lowerHeadline.endsWith("indexoutofboundsexception") ||
            lowerHeadline.contains("arrayindexoutofbounds") || lowerHeadline.contains("stringindexoutofbounds")
        ) {
            val idx = indexRegex.find(message)
            val detail = if (idx != null) {
                val first = idx.groupValues[1].ifEmpty { idx.groupValues[4] }
                val second = idx.groupValues[2].ifEmpty { idx.groupValues[3] }
                "index=$first, length=$second"
            } else {
                message.take(160)
            }
            return CrashSymptom(
                title = "下标越界（IndexOutOfBounds）",
                confidenceBoost = 32,
                rootCause = "越界位置（$detail）：数据被并发修改、删除后索引未更新，" +
                    "或长度判断缺失。",
                module = moduleOfFrame(topFrame) ?: "业务代码",
                evidence = buildEvidence("越界位置", detail, topFrame),
                steps = listOf(
                    "访问前判断 size/length，遍历时避免边遍历边删除（用迭代器或倒序）",
                    "跨线程共享的集合使用 CopyOnWriteArrayList/ConcurrentHashMap 或加锁，或统一在单线程访问",
                    "检查 setAdapter/diff 更新时数据列表是否在 UI 线程被同时修改",
                ),
            )
        }

        // ── 18. 系统服务/Binder 断开 ────────────────────────────────────────────
        if (lowerAll.contains("deadsystemexception") || lowerAll.contains("deadobjectexception")) {
            return CrashSymptom(
                title = "系统服务进程重启（Binder 对象已死）",
                confidenceBoost = 38,
                rootCause = "system_server 发生崩溃/重启，或目标 Binder 对象已销毁，后续 IPC 调用抛 DeadObjectException/DeadSystemException。" +
                    "这类崩溃通常是系统层故障的连锁反应，而非应用自身逻辑错误。",
                module = moduleOfFrame(topFrame) ?: "Android 系统服务",
                evidence = buildEvidence("首帧", topFrame, null),
                steps = listOf(
                    "在 Binder 调用处捕获 DeadObjectException/RemoteException 并重建连接",
                    "把系统服务调用结果为空/失效视为可恢复状态，不要假设远端一直存活",
                    "如果频繁出现，结合系统日志排查 ROM/内存压力问题",
                ),
            )
        }

        // 19 条核心规则都没命中：交给按需补充的规则库（OOM/Binder/资源/并发/布局等），
        // 仍不命中时由 CrashDiagnoser 的知识库与堆栈推断兜底
        return CrashSymptomRulesExtra.match(event)
    }

    /** 第一帧「应用/业务」代码：跳过 java./android./androidx./com.android./com.google./kotlin. 等系统与库帧。 */
    private fun relevantFrame(event: ParsedCrashEvent): String? {
        for (frame in event.frames) {
            val trimmed = frame.trim()
            if (!trimmed.startsWith("at ")) continue
            val body = trimmed.removePrefix("at ").trimStart()
            if (body.startsWith("java.") || body.startsWith("android.") || body.startsWith("androidx.") ||
                body.startsWith("com.android.") || body.startsWith("com.google.") ||
                body.startsWith("kotlin.") || body.startsWith("kotlinx.") ||
                body.startsWith("dalvik.")
            ) {
                continue
            }
            return trimmed
        }
        return event.frames.firstOrNull()?.trim()
    }

    private fun moduleOfFrame(frame: String?): String? {
        if (frame.isNullOrEmpty()) return null
        val match = frameClassRegex.find(frame) ?: return null
        return CrashKnowledgeBase.moduleFor(match.groupValues[1])
    }

    private fun buildEvidence(label: String, value: String?, frame: String?): String = buildString {
        if (!value.isNullOrEmpty()) append(label).append("：").append(value)
        if (!frame.isNullOrEmpty()) {
            if (isNotEmpty()) append("；")
            append("关键帧：").append(frame.take(200))
        }
    }
}
