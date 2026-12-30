package com.f0x1d.logfox.feature.crashes.api.diagnosis

/**
 * 补充症状规则库（在 [CrashSymptomRules] 的 19 条核心规则之后执行）。
 *
 * 拆成单独对象而不动那条 500 行的 if 链：命中顺序不变（核心规则优先，这里只在都未命中时兜底），
 * 每条规则都是纯数据 + 纯函数，按需增补只要往 `match` 里加一段就行。规则的判据都来自真实崩溃
 * 文本里的稳定特征串（异常类名 / 系统报错原文），不依赖行号或版本号，误判时后面仍有知识库与
 * 堆栈推断兜底。
 */
object CrashSymptomRulesExtra {

    private val missingResRegex = Regex("""Resource ID #0x[0-9a-fA-F]+""")
    private val componentRegex = Regex("""(?:Unable to find explicit activity class|Activity class)\s*\{?([\w.]+/[\w.$]+)""")
    private val badTokenRegex = Regex("""android\.view\.WindowManager\${'$'}BadTokenException:\s*(.*)""")
    private val castRegex = Regex("""(?:class\s+)?([\w.$]+)\s+cannot be cast to\s+(?:class\s+)?([\w.$]+)""")
    private val inflateRegex = Regex("""Binary XML file line #(\d+)""")
    private val errnoRegex = Regex("""(EACCES|ENOSPC|EROFS|EPERM)""")

    fun match(event: ParsedCrashEvent): CrashSymptom? {
        if (event.kind == CrashKind.NATIVE || event.kind == CrashKind.ANR) return null

        val head = event.headline.lowercase()
        val msg = event.message.lowercase()
        val causes = event.causes.joinToString("\n").lowercase()
        val frames = event.frames.joinToString("\n").lowercase()
        val all = (head + "\n" + msg + "\n" + causes + "\n" + frames).lowercase()
        val top = event.frames.firstOrNull { it.trimStart().startsWith("at ") }?.trim().orEmpty()
        val frameEvidence = if (top.isEmpty()) "" else "关键帧：${top.take(160)}"

        // 19. SELinux 策略拒绝
        if (all.contains("avc: denied") || all.contains("avc:  denied") || event.contextLog.contains("avc: denied")) {
            return CrashSymptom(
                title = "SELinux 策略拒绝（avc denied）",
                severity = 4,
                confidenceBoost = 30,
                rootCause = "内核 SELinux 拒绝了该次访问（avc: denied { … } for … scontext=u:r:<域>），" +
                    "常见于厂商 ROM 收紧策略、三方 so 落在错误的域，或 root 工具改了文件标签。",
                module = "SELinux 策略 / ROM 域",
                evidence = frameEvidence,
                steps = listOf(
                    "用 dmesg | grep avc 取完整 avc 行，记录 scontext/tcontext/tclass",
                    "文件被 chown/chmod 到错误域时执行 restorecon -R <路径> 恢复标签",
                    "三方 so 场景改走标准 SDK/公开 API，不要自建私有目录里执行",
                ),
            )
        }

        // 20. 主线程网络
        if (head.contains("networkonmainthread")) {
            return CrashSymptom(
                title = "主线程发起网络请求（NetworkOnMainThreadException）",
                severity = 3,
                confidenceBoost = 40,
                rootCause = "Android 3.0+ 禁止在主线程做网络 IO：请求必须放在 IO 线程或在挂起函数里 withContext(Dispatchers.IO)。",
                module = "网络调用 / 主线程阻塞",
                evidence = frameEvidence,
                steps = listOf(
                    "把网络调用移到 withContext(Dispatchers.IO) 或 Retrofit suspend 接口",
                    "打开 StrictMode 复跑一次，确认没有其它主线程 IO",
                ),
            )
        }

        // 21. 明文 HTTP 被拦
        if (msg.contains("cleartext http traffic") || causes.contains("cleartext http traffic")) {
            return CrashSymptom(
                title = "明文 HTTP 被系统拦截（Cleartext not permitted）",
                severity = 3,
                confidenceBoost = 40,
                rootCause = "Android 9+ 默认禁止明文 HTTP：应用未配置 networkSecurityConfig，或仍在访问 http:// 地址。",
                module = "网络安全配置 / 后端地址",
                evidence = frameEvidence,
                steps = listOf(
                    "把地址改成 https",
                    "仅测试环境时用 android:usesCleartextTraffic 或 networkSecurityConfig 白名单",
                ),
            )
        }

        // 22. 前台服务类型缺失（Android 14+）
        if (head.contains("missingforegroundservicetype") ||
            msg.contains("foreground service type") ||
            msg.contains("startforeground") && msg.contains("permission")
        ) {
            return CrashSymptom(
                title = "前台服务声明/权限缺失（Android 14+）",
                severity = 3,
                confidenceBoost = 38,
                rootCause = "Android 14 起启动前台服务必须在清单里声明 foregroundServiceType 并配齐对应运行时权限，" +
                    "否则 startForeground 抛 MissingForegroundServiceTypeException / SecurityException。",
                module = "Service / 清单声明",
                evidence = frameEvidence,
                steps = listOf(
                    "在 <service> 上补 android:foregroundServiceType",
                    "补对应权限：FOREGROUND_SERVICE_<TYPE> 以及该类型要求的运行时权限",
                ),
            )
        }

        // 23. StackOverflowError
        if (head.contains("stackoverflowerror")) {
            return CrashSymptom(
                title = "栈溢出（StackOverflowError）",
                severity = 4,
                confidenceBoost = 40,
                rootCause = "调用链无限递归或过深（常见：布局嵌套/自定义 View 的 onMeasure 互相调用、equals/hashCode 循环、" +
                    "JSON 序列化循环引用），单线程栈耗尽。",
                module = "递归 / 深调用链",
                evidence = frameEvidence,
                steps = listOf(
                    "在堆栈里找重复出现的同一批帧，那就是递归环",
                    "循环引用模型换为树形结构或加访问集合去重",
                    "确需深递归时改为显式队列/栈迭代",
                ),
            )
        }

        // 24. OOM（非堆耗尽类：Bitmap / 线程 / 文件描述符）
        if (head.contains("outofmemoryerror")) {
            val specific = when {
                msg.contains("unable to create new native thread") -> "线程创建失败（每个线程占 1MB 栈 + 内核资源）"
                msg.contains("failed to allocate") || msg.contains("bitmap") -> "大块 native 分配失败（Bitmap / 图形缓冲）"
                msg.contains("cursorwindow") -> "CursorWindow 分配失败（一次读出过大的结果集）"
                msg.contains("pthread_create") || msg.contains("fd") || msg.contains("file descriptor") -> "文件描述符/线程句柄耗尽"
                else -> "内存分配失败"
            }
            return CrashSymptom(
                title = "内存不足（OutOfMemoryError - $specific）",
                severity = 5,
                confidenceBoost = 38,
                rootCause = "本次 OOM 是「$specific」：Java 堆未耗尽时也可能因为 native 分配、线程数或 fd 上限而抛 OOM。",
                module = "内存 / 资源上限",
                evidence = frameEvidence,
                steps = listOf(
                    "按信息里的具体资源方向排查：Bitmap 采样解码、线程池上限、Cursor 分页、fd 是否泄漏",
                    "用 Android Studio Profiler 看 Java heap 与 native heap 谁在涨",
                    "大对象流式处理（缓冲区复用、分块读），避免一次性分配",
                ),
            )
        }

        // 25. Binder 事务过大
        if (head.contains("transactiontoolarge") || all.contains("transactiontoo large")) {
            return CrashSymptom(
                title = "Binder 事务过大（TransactionTooLargeException）",
                severity = 3,
                confidenceBoost = 40,
                rootCause = "一次 Binder 调用传输的数据超过 1MB 左右的上限：典型是把大 Bitmap/长字符串/大 Bundle 塞进 Intent、" +
                    "SavedState 或系统服务调用。",
                module = "Binder / Intent 参数",
                evidence = frameEvidence,
                steps = listOf(
                    "把大对象改为存文件/数据库后传 URI 或 id",
                    "onSaveInstanceState 只保存轻量 id，不保存大段文本",
                    "跨进程调用分批传或改走 ContentProvider/文件描述符",
                ),
            )
        }

        // 26. 资源找不到
        if (head.contains("resources${'$'}notfoundexception")) {
            val resource = missingResRegex.find(event.message + "\n" + event.rootCause)?.value
            return CrashSymptom(
                title = "资源找不到（Resources\$NotFoundException）",
                severity = 3,
                confidenceBoost = 40,
                rootCause = "运行时按 id 找不到资源：" +
                    (if (resource != null) "（$resource）" else "") +
                    "多见于主题里缺属性、资源被 shrinkResources 裁掉、或热更/插件包的资源表没合进来。",
                module = "资源 / 主题属性",
                evidence = frameEvidence,
                steps = listOf(
                    "检查主题是否提供了该 android: 属性（ActionBar/Theme.Material 差异）",
                    "release 包被 shrinkResources 时在 keep 规则里保留该资源",
                    "插件/多包场景确认资源 id 在做包时的映射一致",
                ),
            )
        }

        // 27. Activity 找不到
        if (head.contains("activitynotfoundexception")) {
            val component = componentRegex.find(event.message + "\n" + event.rootCause)?.groupValues?.getOrNull(1)
            return CrashSymptom(
                title = "目标 Activity 不存在（ActivityNotFoundException）",
                severity = 3,
                confidenceBoost = 40,
                rootCause = "隐式 Intent 没匹配到可处理的 Activity" +
                    (if (component != null) "（$component）" else "") +
                    "：组件未在清单注册、被其他应用禁用、或隐式 action 在本机无处理者。",
                module = "Intent / 清单声明",
                evidence = frameEvidence,
                steps = listOf(
                    "先 resolveActivity != null 再 startActivity，缺失时给可读提示",
                    "需要启动外部应用时用显式检查或 try/catch ActivityNotFoundException",
                    "确认清单里 activity 的 intent-filter 与 exported 声明",
                ),
            )
        }

        // 28. 权限拒绝（未带具体权限名的形式）
        if (head.contains("securityexception") &&
            (msg.contains("permission denial") || msg.contains("permission denied") ||
                msg.contains("not allowed to") || msg.contains("requires "))
        ) {
            return CrashSymptom(
                title = "权限被拒绝（SecurityException）",
                severity = 3,
                confidenceBoost = 36,
                rootCause = "调用方缺少某项权限，或被系统策略拒绝：" +
                    (event.message.take(160).ifEmpty { "无详细信息" }),
                module = "权限 / 系统策略",
                evidence = frameEvidence,
                steps = listOf(
                    "确认清单已声明、运行时权限已申请（含 Android 13+ 细分权限）",
                    "查看完整异常里的 permission name 与 uid/IPC 归属",
                    "跨进程调用确认对方 exported 且授予了对应权限",
                ),
            )
        }

        // 29. 窗口泄漏 / 无效令牌
        if (head.contains("windowleaked") || head.contains("badtoken") ||
            msg.contains("window leak") || msg.contains("has leaked window")
        ) {
            val tokenDetail = badTokenRegex.find(event.raw)?.groupValues?.getOrNull(1)?.take(120)
            return CrashSymptom(
                title = "窗口泄漏 / 无效窗口令牌（WindowLeaked / BadToken）",
                severity = 3,
                confidenceBoost = 38,
                rootCause = "Dialog/PopupWindow 没有在 Activity 销毁前 dismiss，或用了已失效的令牌去加窗" +
                    (if (!tokenDetail.isNullOrEmpty()) "（$tokenDetail）" else "") + "。",
                module = "Dialog / 窗口生命周期",
                evidence = frameEvidence,
                steps = listOf(
                    "Activity onDestroy/onStop 时 dismiss 所有持有中的 Dialog 与 Popup",
                    "避免用 application context 展示带主题的 Dialog",
                    "异步回调里先检查 isFinishing/isDestroyed 再 show",
                ),
            )
        }

        // 30. Parcelable/序列化反序列化失败
        if (head.contains("badparcelableexception") || head.contains("parcelableexception") ||
            (head.contains("classnotfoundexception") && all.contains("parcel"))
        ) {
            return CrashSymptom(
                title = "Parcelable / Bundle 反序列化失败（BadParcelableException）",
                severity = 3,
                confidenceBoost = 36,
                rootCause = "Bundle/Intent 里某个 Parcelable 的类加载失败（类被改名/删除/混淆）或写入与读取的类版本不一致。",
                module = "Parcelable / 混淆",
                evidence = frameEvidence,
                steps = listOf(
                    "在 proguard 规则里保留该 Parcelable 的 CREATOR 与构造器",
                    "跨版本/跨进程传递的 Parcelable 不要在中间版本改字段顺序",
                    "改用可演进的格式（JSON/Proto）传递复杂数据",
                ),
            )
        }

        // 31. 数据库磁盘/锁错误
        if (head.contains("sqlite") &&
            (all.contains("disk i/o") || all.contains("database is locked") || all.contains("disk is full") ||
                all.contains("sqlitefull") || all.contains("readonly database") || all.contains("unable to open database"))
        ) {
            return CrashSymptom(
                title = "SQLite 磁盘/锁异常",
                severity = 3,
                confidenceBoost = 38,
                rootCause = "数据库写入失败：磁盘写满、所在卷只读、被其它事务长期持锁，或数据库文件损坏。",
                module = "数据库 / 存储",
                evidence = frameEvidence,
                steps = listOf(
                    "检查剩余存储空间与 app 私有目录是否可写",
                    "开启 WAL 并把长事务拆短，避免主线程持锁",
                    "打开失败时对本地缓存库做重建（删库重初始化）兜底",
                ),
            )
        }

        // 32. 文件权限/空间
        if (head.contains("filenotfoundexception") || head.contains("ioexception")) {
            val errno = errnoRegex.find(event.message + "\n" + event.rootCause)?.value
            if (errno != null || msg.contains("open failed") || msg.contains("no such file")) {
                return CrashSymptom(
                    title = "文件访问失败（FileNotFoundException / IOException）",
                    severity = 3,
                    confidenceBoost = 36,
                    rootCause = "文件打开失败：" +
                        when (errno) {
                            "EACCES", "EPERM" -> "没有权限（Scoped Storage 下没走 SAF/MediaStore，或路径落到了不可写目录）"
                            "ENOSPC" -> "存储空间已满"
                            "EROFS" -> "目标文件系统只读"
                            else -> "路径不存在或父目录未创建"
                        } + "。",
                    module = "存储 / 文件权限",
                    evidence = frameEvidence,
                    steps = listOf(
                        "Android 10+ 访问公共目录改用 MediaStore 或 SAF，不要硬编码外部存储路径",
                        "写文件前确保父目录已创建，写前检查可用空间",
                        "区分「文件不存在」与「无权限」给用户可读提示，不要假定一定存在",
                    ),
                )
            }
        }

        // 33. 算术异常
        if (head.contains("arithmeticexception") || msg.contains("divide by zero")) {
            return CrashSymptom(
                title = "算术异常（ArithmeticException）",
                severity = 3,
                confidenceBoost = 36,
                rootCause = "整数除零或取模为零：除数来自外部输入/计算结果（例如按 0 个样本计算平均值、尺寸为 0 时求比例）。",
                module = "计算 / 边界值",
                evidence = frameEvidence,
                steps = listOf(
                    "除数先判 0 并短路返回默认值",
                    "尺寸/比例计算前校验正数，避免 0 作为除数",
                ),
            )
        }

        // 34. 类型转换异常
        if (head.contains("classcastexception")) {
            val cast = castRegex.find(event.message)?.let { "${it.groupValues[1]} -> ${it.groupValues[2]}" }
            return CrashSymptom(
                title = "类型转换失败（ClassCastException）",
                severity = 3,
                confidenceBoost = 36,
                rootCause = "运行时对象实际类型与强转目标不符" + (if (cast != null) "（$cast）" else "") +
                    "：常见于视图层级/Adapter 复用、Parcelable 跨版本字段变更、反射读取泛型擦除的容器。",
                module = "类型 / 视图层级",
                evidence = frameEvidence,
                steps = listOf(
                    "强转前用 is 判断或改用公共父接口",
                    "RecyclerView 的 ViewHolder 类型与 itemViewType 一一对应",
                    "跨进程/持久化数据反序列化后校验字段类型",
                ),
            )
        }

        // 35. 并发修改异常
        if (head.contains("concurrentmodificationexception")) {
            return CrashSymptom(
                title = "并发修改异常（ConcurrentModificationException）",
                severity = 3,
                confidenceBoost = 36,
                rootCause = "在遍历集合的过程中被其它线程（或同一线程的回调）修改了结构：回调里增删正在迭代的容器、" +
                    "多个线程共享普通 ArrayList/HashMap。",
                module = "并发 / 集合遍历",
                evidence = frameEvidence,
                steps = listOf(
                    "遍历前复制一份（toList()）或用 CopyOnWriteArrayList/ConcurrentHashMap",
                    "跨线程共享改为不可变快照或加锁",
                    "回调里只把改动入队，遍历结束后统一应用",
                ),
            )
        }

        // 36. 数字格式/JSON 解析
        if (head.contains("numberformatexception") || head.contains("jsonexception") ||
            head.contains("malformedjson")
        ) {
            return CrashSymptom(
                title = "解析失败（NumberFormatException / JSONException）",
                severity = 3,
                confidenceBoost = 34,
                rootCause = "把外部/持久化数据按固定格式解析失败：空串、少数字段、服务端返回体变化、旧版本保存的数据格式变了。",
                module = "解析 / 外部数据",
                evidence = frameEvidence,
                steps = listOf(
                    "解析前判空并在失败时给可读兜底值",
                    "服务端/本地数据带版本号，字段缺失时按默认值处理",
                    "不要假定 JSON 一定是对象，先判类型",
                ),
            )
        }

        // 37. 布局膨胀失败
        if (head.contains("inflateexception")) {
            val line = inflateRegex.find(event.raw)?.groupValues?.getOrNull(1)
            return CrashSymptom(
                title = "布局膨胀失败（InflateException）",
                severity = 3,
                confidenceBoost = 38,
                rootCause = "XML 布局解析/实例化失败" + (if (line != null) "（Binary XML file line #$line）" else "") +
                    "：自定义 View 构造器签名不对、缺少 layout_width/height、style 引用的属性不存在。",
                module = "布局 / 自定义 View",
                evidence = frameEvidence,
                steps = listOf(
                    "按提示的 XML 行号检查该元素（宽度/高度、类名、style）",
                    "自定义 View 提供 (Context, AttributeSet) 构造器",
                    "主题里引用的 attr 在所用主题下必须存在",
                ),
            )
        }

        // 38. 页面已保存状态后的 Fragment 事务
        if (all.contains("can not perform this action after onsaveinstancestate") ||
            all.contains("fragment not attached") || all.contains("not attached to an activity")
        ) {
            return CrashSymptom(
                title = "Fragment 事务发生在状态保存之后",
                severity = 3,
                confidenceBoost = 38,
                rootCause = "commit() 在 onSaveInstanceState 之后执行（异步回调/广播/定时器在页面不可见时触发），" +
                    "或使用了已 detach 的 Fragment 的 Activity 上下文。",
                module = "Fragment 生命周期",
                evidence = frameEvidence,
                steps = listOf(
                    "改用 commitNow/commitAllowingStateLoss 仅在确认可丢的状态下使用",
                    "回调里判断 isAdded / viewLifecycleOwner 是否活跃",
                    "后台事件用 StateFlow/队列，待 RESUMED 时再执行 UI 事务",
                ),
            )
        }

        // 39. 严格模式 / 无操作异常兜底
        if (head.contains("timeoutexception") || head.contains("interruptedioexception") ||
            head.contains("sockettimeoutexception")
        ) {
            return CrashSymptom(
                title = "网络/等待超时（TimeoutException）",
                severity = 2,
                confidenceBoost = 32,
                rootCause = "等待结果超过超时阈值：远端不回包、连接被中间设备掐断，或等待方未设置合理超时。",
                module = "网络 / 超时",
                evidence = frameEvidence,
                steps = listOf(
                    "所有网络调用都设置 connect/read/call 超时并有重试上限",
                    "前台可见时再重试，避免后台无限重试",
                    "服务端/网关侧确认是否存在慢查询或连接重置",
                ),
            )
        }

        return null
    }
}
