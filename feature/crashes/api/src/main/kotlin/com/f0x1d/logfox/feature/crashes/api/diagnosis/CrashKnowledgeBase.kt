package com.f0x1d.logfox.feature.crashes.api.diagnosis

/**
 * 崩溃诊断知识库（由 CrashLens 1.5.8 的 `CnDictionary` 逐条移植）。
 *
 * 纯数据 + 纯函数，无 Android 依赖：异常知识库、模块前缀表、方法语义表、ANR 原因释义、signal 释义。
 *
 * 与原始实现的两点差异（均为 bug 修正）：
 * 1. [moduleFor] 改为**最长前缀优先**匹配。原实现按 Map 插入顺序 `startsWith`，
 *    于是 `com.tencent.mm` 会被前面的 `com.tencent.` 抢先命中（微信被误判成「腾讯 SDK」）、
 *    `com.google.android.material` 会被 `com.google.android.gms` 之类的短前缀遮蔽。
 *    词条数据本身不变，只在初始化时按前缀长度降序重排。
 * 2. 找不到的异常 / 没有语义的方法返回 null 而不是空串，交给调用方决定兜底文案
 *    （[exceptionInfo] / [methodSemantics] 的原始兜底规则保持不变）。
 */
object CrashKnowledgeBase {

    /** 单条异常的中文解读：中文名、含义、常见成因、修复建议。 */
    data class ExceptionInfo(
        val cn: String,
        val meaning: String,
        val cause: String,
        val fixes: List<String>,
    )

    /** 原始 `CnDictionary.module()` 对空输入返回的文案。 */
    const val MODULE_EMPTY: String = "未知来源"

    /** 原始 `CnDictionary.module()` 对未命中前缀返回的文案。 */
    const val MODULE_FALLBACK: String = "第三方/业务代码"

    private fun exc(
        cn: String,
        meaning: String,
        cause: String,
        vararg fixes: String,
    ): ExceptionInfo = ExceptionInfo(cn = cn, meaning = meaning, cause = cause, fixes = fixes.toList())

    /** 60 条异常四元组（中文名 / 含义 / 常见成因 / 修复建议），键为简单类名（含 `$` 内部类名）。 */
    private val exceptions: Map<String, ExceptionInfo> = linkedMapOf(
        "NullPointerException" to exc(
            "空指针异常",
            "代码在访问一个 null 对象的方法或属性（对象还不存在）",
            "可空对象未判空、lateinit 未初始化、findViewById 返回 null、异步回调拿到的数据为 null",
            "在取值前加空值判断或使用可空类型标注（Kotlin 的 ?. / ?:）",
            "检查 lateinit 变量是否在 onViewCreated / onCreate 中赋值",
            "给依赖注入或网络回调结果加兜底默认值",
        ),
        "IllegalStateException" to exc(
            "状态异常",
            "组件处于非法状态，或方法调用顺序不符合要求",
            "Fragment 事务在 onSaveInstanceState 之后执行、MediaPlayer/相机未初始化就调用、RecyclerView 布局期间修改适配器",
            "把 UI 操作放进 post/生命周期安全时机，Fragment 事务前判断 isStateSaved",
            "检查组件初始化顺序，避免在 onCreate 之前触发布局刷新",
        ),
        "IllegalArgumentException" to exc(
            "参数非法",
            "传入了方法不接受的值或类型",
            "参数为 null、数值越界、枚举/Intent 传错类型、颜色或资源 id 不匹配",
            "校验入参范围，绑定数据时统一类型转换",
        ),
        "IndexOutOfBoundsException" to exc(
            "下标越界",
            "访问列表/数组/字符串时下标超过实际长度",
            "数据源在刷新时被并发修改、删除后索引未更新、空列表直接取 0 号",
            "操作前判断 size，遍历改用 for-each 或倒序删除",
            "列表刷新与读取放在同一线程或加锁",
        ),
        "ArrayIndexOutOfBoundsException" to exc(
            "数组下标越界",
            "数组访问下标超出范围",
            "批量数据长度不一致、分割字符串后未判空",
            "使用 length 做边界校验，split 后过滤空串",
        ),
        "StringIndexOutOfBoundsException" to exc(
            "字符串截取越界",
            "substring / charAt 的位置超出字符串长度",
            "对可能为空的字符串做截取、编码后长度变化",
            "先判断 length，使用 TextUtils 或先判空再截取",
        ),
        "ClassNotFoundException" to exc(
            "类未找到",
            "运行时尝试加载一个不存在的类",
            "混淆规则缺失、依赖库被裁剪、动态加载 dex/插件失败、反射类名写错",
            "补全 keep 规则，确认该依赖打进 APK，检查反射类名",
        ),
        "NoClassDefFoundError" to exc(
            "类定义缺失",
            "编译期存在但运行时缺失该类（多见于静态初始化失败）",
            "依赖被 R8 裁剪、同包类初始化抛异常、multiDex 未生效",
            "检查 R8 规则与初始化块，确认多 dex 配置",
        ),
        "NoSuchMethodError" to exc(
            "方法不存在",
            "调用的方法在运行时版本里不存在",
            "依赖库版本冲突（同一库两个版本）、编译器内联了不存在的方法",
            "统一依赖版本，执行 dependencies 冲突排查",
        ),
        "NoSuchFieldError" to exc(
            "字段不存在",
            "运行时缺少目标字段",
            "SDK 版本差异、依赖版本冲突",
            "按实际 SDK 版本降级 API 调用，统一依赖版本",
        ),
        "OutOfMemoryError" to exc(
            "内存溢出",
            "进程申请内存超过上限，系统无法再分配",
            "大图未压缩、列表无限增长、Bitmap/Stream 未回收、内存泄漏累积",
            "图片按目标尺寸采样解码并及时 recycle，列表分页加载",
            "用 LeakCanary 排查泄漏，避免静态集合长期持有 Activity",
        ),
        "StackOverflowError" to exc(
            "栈溢出",
            "递归过深或方法互相调用形成死循环",
            "递归缺少终止条件、布局无限嵌套测量、JSON 循环引用序列化",
            "为递归加终止条件，限制布局层级，序列化排除循环引用",
        ),
        "ANR" to exc(
            "应用无响应",
            "主线程被长时间阻塞，系统判定无响应",
            "主线程做磁盘/网络 IO、等待锁、Broadcast 超时、ContentProvider 慢查询",
            "把耗时操作移出主线程，减少锁竞争，避免在 onReceive 里做重活",
        ),
        "NetworkOnMainThreadException" to exc(
            "主线程网络请求",
            "在 UI 线程直接发起了网络操作",
            "忘记切线程、同步 HTTP 调用写在主线程",
            "改用协程 / 线程池 / Retrofit 异步接口",
        ),
        "SecurityException" to exc(
            "权限或安全检查失败",
            "缺少权限，或访问了不允许的资源",
            "运行时权限未申请、后台启动 Activity 受限、访问他人私有目录、调用系统受限 API",
            "按需申请运行时权限，遵循 Android 10+ 分区存储与后台限制",
        ),
        "FileNotFoundException" to exc(
            "文件不存在",
            "目标路径的文件或目录不存在 / 无读取权限",
            "路径拼错、外部存储未授权、缓存被系统清理、URI 权限未持久化",
            "确认路径存在并处理异常兜底，必要时申请存储权限",
        ),
        "IOException" to exc(
            "输入输出异常",
            "读写文件、网络或流时出错",
            "连接中断、磁盘已满、流被提前关闭、SD 卡被移除",
            "增加重试与超时，使用 try-with-resources 正确关闭流",
        ),
        "SocketTimeoutException" to exc(
            "网络超时",
            "请求在超时时间内没有响应",
            "弱网、服务端响应慢、超时时间设置过短",
            "调整 connect/read 超时，增加重试与降级策略",
        ),
        "UnknownHostException" to exc(
            "域名解析失败",
            "DNS 无法解析目标域名",
            "无网络、DNS 被劫持、域名配置错误",
            "检查网络状态并提示用户，域名增加备用线路",
        ),
        "ConnectException" to exc(
            "连接被拒绝",
            "目标地址端口未监听或被拒绝",
            "服务端未启动、端口错误、防火墙拦截",
            "核对地址端口，检查服务端状态",
        ),
        "SSLHandshakeException" to exc(
            "HTTPS 握手失败",
            "证书链校验不通过或协议不匹配",
            "证书过期/域名不匹配、抓包代理证书、服务器 TLS 配置过旧",
            "更新证书与 TLS 配置，抓包时使用可信证书",
        ),
        "JSONException" to exc(
            "JSON 解析失败",
            "返回的字符串不是合法 JSON，或字段缺失/类型不符",
            "接口返回 HTML 错误页、字段为 null、前后端类型不一致",
            "校验返回内容与字段类型，为缺失字段设置默认值",
        ),
        "NumberFormatException" to exc(
            "数字格式错误",
            "把非数字字符串转成数字",
            "用户输入含空格/单位、接口返回空串、千分位逗号",
            "转换前 trim + 正则校验，使用安全解析方法",
        ),
        "ConcurrentModificationException" to exc(
            "并发修改异常",
            "遍历集合的同时被另一个线程（或回调）修改",
            "异步回调更新列表、遍历中 remove、多线程共享 List",
            "改用 CopyOnWriteArrayList / 迭代器 remove / 单线程串行处理",
        ),
        "SQLiteException" to exc(
            "数据库异常",
            "SQLite 执行出错",
            "表结构变更未升级版本、数据库文件损坏、并发写冲突、SQL 语法错误",
            "提升 databaseVersion 并写迁移，开启 WAL，避免主线程写库",
        ),
        "SQLiteDatabaseCorruptException" to exc(
            "数据库损坏",
            "数据库文件内容损坏无法读取",
            "异常断电写库、磁盘写满、并发写导致页损坏",
            "捕获后重建数据库并做数据备份恢复，开启事务与 WAL",
        ),
        "TransactionTooLargeException" to exc(
            "事务数据过大",
            "跨进程传递的数据（Bundle/Intent）超过 1MB 限制",
            "Intent 里塞大 Bitmap / 大列表、onSaveInstanceState 保存过多状态",
            "改传 URI 或 id，落盘后传路径，状态只保存必要字段",
        ),
        "BadTokenException" to exc(
            "窗口令牌失效",
            "弹窗/悬浮窗依附的窗口已经销毁",
            "Activity 已 finish 还 showDialog、在非 Activity Context 弹窗、悬浮窗权限被收回",
            "使用 Activity Context 并判断 isFinishing/isDestroyed，悬浮窗用 TYPE_APPLICATION_OVERLAY",
        ),
        "WindowManager\$BadTokenException" to exc(
            "窗口令牌失效",
            "弹窗依附的窗口已销毁（WindowManager 层）",
            "Activity 销毁后仍尝试添加/更新窗口",
            "添加窗口前检查 isAdded，销毁时同步 removeView",
        ),
        "InflateException" to exc(
            "布局加载失败",
            "XML 布局解析或实例化 View 出错",
            "自定义 View 缺少 (Context, AttributeSet) 构造、资源 id 错误、主题属性不匹配",
            "补全自定义 View 构造方法，检查资源与主题引用",
        ),
        "Resources\$NotFoundException" to exc(
            "资源未找到",
            "引用的资源在当前配置下不存在",
            "drawable/string 未提供该密度或语言、资源被 shrinkResources 误删、getIdentifier 拼错",
            "提供默认资源，补 keep 规则，避免动态资源名",
        ),
        "UnsupportedOperationException" to exc(
            "不支持的操作",
            "调用了集合或接口未实现的方法",
            "对不可变集合做修改、Arrays.asList 后 add、抽象方法未实现",
            "改用可变集合，或按接口约定实现方法",
        ),
        "ClassCastException" to exc(
            "类型转换失败",
            "把对象强转成不兼容的类型",
            "Adapter / ViewHolder 复用错位、泛型擦除、跨进程反序列化类型不一致",
            "转换前 instanceof 判断，检查 ViewHolder 类型",
        ),
        "ArithmeticException" to exc(
            "算术异常",
            "数学运算非法（如除以 0）",
            "分母为 0、取模 0、比例计算未判空",
            "计算前校验分母，使用安全除法工具方法",
        ),
        "DeadObjectException" to exc(
            "远程对象已死亡",
            "Binder 对端进程已经退出",
            "绑定的 Service 被系统杀死、跨进程调用期间对方崩溃",
            "重连 Binder，捕获后重建连接",
        ),
        "RemoteServiceException" to exc(
            "远程服务异常",
            "系统服务在处理请求时异常",
            "通知 / 前台服务 / JobScheduler 参数非法、BadNotification",
            "核对通知渠道与前台服务类型声明",
        ),
        "ForegroundServiceStartNotAllowedException" to exc(
            "禁止后台启动前台服务",
            "Android 12+ 限制在后台启动前台服务",
            "从后台广播/定时任务直接 startForegroundService",
            "改为在用户可见时机启动，或用 WorkManager 承担任务",
        ),
        "StartForegroundException" to exc(
            "前台服务启动失败",
            "startForeground 调用不合法",
            "缺少 FOREGROUND_SERVICE 权限、未声明 foregroundServiceType、通知渠道缺失",
            "补齐权限与类型声明，创建通知渠道后再 startForeground",
        ),
        "SecurityException\$Permission" to exc(
            "权限被拒绝",
            "运行时权限未授予",
            "申请权限并处理拒绝分支",
        ),
        "TimeoutException" to exc(
            "等待超时",
            "同步等待超过预期时间",
            "设置合理超时并做降级处理",
        ),
        "InterruptedException" to exc(
            "线程被中断",
            "线程在阻塞时被 interrupt",
            "捕获后恢复中断标记并退出任务",
        ),
        "UnsatisfiedLinkError" to exc(
            "本地库加载失败",
            "so 库缺失或 ABI 不匹配",
            "未打包对应 ABI 的 so、so 依赖其他库缺失、签名校验失败",
            "补齐 arm64-v8a 等 ABI，检查 so 依赖与加载顺序",
        ),
        "VerifyError" to exc(
            "字节码校验失败",
            "类文件结构不合法",
            "热修复/插件 dex 版本不匹配、加固壳与 dex 冲突、字节码被篡改",
            "统一 dex 版本，检查加固/热修复兼容性",
        ),
        "IncompatibleClassChangeError" to exc(
            "类结构不兼容",
            "运行期类结构与编译期不一致",
            "依赖版本冲突、接口默认方法被移除",
            "统一依赖版本，重新编译全部模块",
        ),
        "ArrayStoreException" to exc(
            "数组存储类型错误",
            "向数组写入不兼容类型",
            "Object[] 中混入不同类型、泛型数组强转",
            "使用具体类型数组或 List",
        ),
        "AssertionError" to exc(
            "断言失败",
            "代码中的 assert 校验未通过",
            "内部状态与预期不符、测试断言在生产环境触发",
            "上线包关闭断言，修正状态判断逻辑",
        ),
        "RuntimeException" to exc(
            "运行时异常",
            "运行期间抛出的通用异常",
            "多为业务逻辑未处理的分支",
            "根据堆栈定位具体代码行并补异常分支",
        ),
        "Exception" to exc(
            "通用异常",
            "代码抛出的异常（需看 Caused by 定位真因）",
            "业务 / 框架层错误",
            "查看 Caused by 链最底层原因",
        ),
        "Error" to exc(
            "严重错误",
            "虚拟机层面的错误，通常不可恢复",
            "内存/链路层问题",
            "结合具体错误类型与堆栈分析",
        ),
        "InflateException\$Binary" to exc(
            "二进制布局加载失败",
            "预编译布局或资源表损坏",
            "清理构建缓存重新打包",
        ),
        "ActivityNotFoundException" to exc(
            "未找到可处理的应用",
            "Intent 没有匹配的目标组件",
            "隐式 Intent 没有应用可响应、跳转目标未安装",
            "跳转前 resolveActivity 判断并提示",
        ),
        "PackageManager\$NameNotFoundException" to exc(
            "包名不存在",
            "查询的包未安装",
            "包名拼错、应用被卸载",
            "查询前判断包是否存在",
        ),
        "OperationCanceledException" to exc(
            "操作被取消",
            "协程/请求被主动取消",
            "页面销毁时取消协程、请求被新请求覆盖",
            "在取消处吞掉 CancellationException，勿当作崩溃上报",
        ),
        "CancellationException" to exc(
            "任务已取消",
            "协程或异步任务已被取消",
            "作用域结束、手动 cancel",
            "这是正常流程，不应计入崩溃",
        ),
        "IllegalMonitorStateException" to exc(
            "监视器状态非法",
            "在没有持有锁的情况下 wait/notify",
            "锁对象不一致、synchronized 块外调用",
            "确保 wait/notify 在同一个锁对象内",
        ),
        "NoSuchElementException" to exc(
            "元素不存在",
            "从空集合/迭代器中取元素",
            "队列为空仍 poll 后取值、迭代器越界",
            "取值前判断 hasNext / isEmpty",
        ),
        "ParseException" to exc(
            "解析失败",
            "字符串格式不符合预期",
            "日期/数字格式与模板不一致",
            "解析前做格式校验",
        ),
        "GeneralSecurityException" to exc(
            "加密相关异常",
            "加解密、证书或密钥操作失败",
            "密钥无效、算法不支持、Provider 缺失",
            "核对算法与密钥，捕获后降级处理",
        ),
        "SecurityException\$Denied" to exc(
            "被系统拒绝",
            "系统拒绝该调用",
            "后台限制、权限缺失、SELinux 拦截",
            "按官方限制调整调用时机",
        ),
        "NullPointerException\$Kotlin" to exc(
            "Kotlin 空指针",
            "访问了 !! 强制非空的 null 值",
            "!! 断言失败、平台类型未判空",
            "去掉 !!，改用 ?. / ?: 或 requireNotNull + 明确提示",
        ),
        "SQLiteConstraintException" to exc(
            "数据库约束冲突",
            "插入/更新违反了表约束（UNIQUE / NOT NULL / FOREIGN KEY / CHECK）",
            "重复主键或唯一索引、必填字段为 null、外键指向不存在的行",
            "使用 OnConflictStrategy.REPLACE/IGNORE，写入前校验唯一键与必填字段",
            "检查迁移脚本中的约束定义是否与实体一致",
        ),
        "SQLiteFullException" to exc(
            "数据库已满",
            "SQLite 无法继续写入（磁盘空间不足或数据文件损坏）",
            "设备存储耗尽、数据库无限增长、事务过大",
            "清理缓存与历史记录，检查磁盘剩余空间",
        ),
        "SQLiteDatabaseLockedException" to exc(
            "数据库被锁",
            "等待数据库锁超时（多线程/多进程同时写同一数据库）",
            "长事务持有写锁、主线程与后台线程并发写入、跨进程访问",
            "缩短事务，所有写操作收敛到单一写入队列/IO 线程",
        ),
        "DeadSystemException" to exc(
            "系统进程已死",
            "system_server 发生异常重启，Binder 调用随之中断",
            "系统层崩溃或 watchdog 杀死 system_server",
            "属于系统级故障，应用侧按 Binder 断开处理并重试/降级",
        ),
        "RemoteException" to exc(
            "跨进程调用失败",
            "Binder IPC 调用在远端失败",
            "目标服务已退出、权限不足、远端抛异常",
            "捕获后检查服务是否存活并重试，避免在 UI 线程同步调用",
        ),
        "BadParcelableException" to exc(
            "Parcelable 反序列化失败",
            "Intent/Bundle 里的 Parcelable 类无法被正确恢复",
            "类被混淆或 ProGuard 裁剪、跨版本字段不兼容、类加载器不一致",
            "为 Parcelable 添加 keep 规则，跨进程传值做兼容校验",
        ),
        "ParcelFormatException" to exc(
            "Parcel 格式错误",
            "Parcel 读取到的字节流与写入时不一致",
            "跨进程版本不一致、Parcelable 实现错误、数据被截断",
            "核对 writeToParcel/createFromParcel 字段顺序与类型",
        ),
        "RejectedExecutionException" to exc(
            "任务被线程池拒绝",
            "线程池已关闭或队列已满时提交任务",
            "协程/线程池已被销毁、短时间内提交大量任务",
            "检查生命周期再提交，队列满时降级或丢弃可合并任务",
        ),
        "ExecutionException" to exc(
            "异步任务执行失败",
            "Future/异步任务内部抛出异常，被包装成 ExecutionException",
            "真实原因在 cause 里，常见于网络/解析/线程池任务失败",
            "查看 Caused by 定位真实异常并补 try/catch",
        ),
        "InvocationTargetException" to exc(
            "反射调用目标抛出异常",
            "通过反射/注解框架调用的方法内部抛出了异常",
            "反射目标方法空指针/参数错误、框架回调异常",
            "查看 Caused by 找到真实抛出点",
        ),
        "UndeclaredThrowableException" to exc(
            "代理调用抛出未声明异常",
            "动态代理（如 Retrofit/Hook）方法内部抛出了未声明的受检异常",
            "接口实现抛出意外异常、拦截器/回调出错",
            "查看 Caused by，并在代理实现内捕获处理",
        ),
        "ProtocolException" to exc(
            "协议错误",
            "HTTP 请求方法或协议状态不合法",
            "重定向/复用连接时方法不匹配、服务端返回非法响应",
            "检查请求方式与重定向处理，必要时禁用连接复用",
        ),
        "MalformedURLException" to exc(
            "URL 格式错误",
            "传入的 URL 字符串不符合格式",
            "缺少协议头、包含空格/非法字符、相对地址直接拼接",
            "构造 URL 前校验并做 encode",
        ),
        "SocketException" to exc(
            "连接异常",
            "Socket 读写时连接被重置或关闭",
            "服务端主动断开、网络切换、连接池复用了失效连接",
            "增加重试与连接有效性检查，网络切换时重建连接",
        ),
        "SSLException" to exc(
            "SSL/TLS 握手失败",
            "安全连接建立或读写失败",
            "证书过期/域名不匹配、TLS 版本不兼容、中间人代理",
            "检查服务端证书与 TLS 配置，不要关闭证书校验",
        ),
        "WindowManager\$InvalidDisplayException" to exc(
            "无效的 Display",
            "在不存在或已释放的 Display 上创建窗口",
            "虚拟屏已释放、display id 被复用、创建顺序错误",
            "创建窗口前确认 Display 存在并在释放时按序移除窗口",
        ),
        "Toast\$BadTokenException" to exc(
            "Toast 令牌失效",
            "Toast 使用了已销毁的窗口令牌",
            "后台/应用退出后仍尝试弹 Toast（Android 11+ 限制）",
            "后台环境不要直接弹 Toast，改用通知或前台服务",
        ),
    )

    /** 模块前缀表，按前缀长度降序（最长前缀优先）。 */
    private val modulePrefixes: List<Pair<String, String>> = listOf(
        "com.google.android.material" to "Material 组件库",
        "com.google.android.gms" to "Google 服务框架",
        "com.google.firebase" to "Firebase 服务",
        "kotlinx.coroutines" to "Kotlin 协程",
        "com.bumptech.glide" to "Glide 图片加载",
        "com.yg.crashlens" to "本工具自身",
        "com.f0x1d.logfox" to "本工具自身",
        "com.google.gson" to "Gson JSON 解析",
        "com.tencent.smtt" to "腾讯 X5/TBS WebView 内核",
        "com.tencent.tbs" to "腾讯 X5/TBS WebView 内核",
        "com.tencent.mobileqq" to "QQ",
        "com.eg.android.AlipayGphone" to "支付宝",
        "org.conscrypt" to "Conscrypt TLS",
        "com.flyfishxu.kadb" to "Kadb 无线 ADB",
        "com.bytedance." to "字节跳动 SDK",
        "com.tencent.mm" to "微信",
        "com.ss.android" to "字节系应用",
        "com.squareup." to "Square 开源库",
        "com.facebook." to "Facebook SDK",
        "com.android." to "Android 系统组件",
        "io.reactivex" to "RxJava 响应式库",
        "org.chromium" to "Chromium WebView 内核",
        "com.tencent." to "腾讯 SDK",
        "com.coloros." to "ColorOS 系统服务",
        "com.alipay." to "支付宝 SDK",
        "com.huawei." to "华为 HMS",
        "com.xiaomi." to "小米服务",
        "retrofit2." to "Retrofit 网络框架",
        "com.umeng." to "友盟统计 SDK",
        "com.oplus." to "OPPO/一加 系统服务",
        "androidx." to "Jetpack 兼容库",
        "com.vivo." to "vivo 系统服务",
        "com.miui." to "MIUI 系统服务",
        "android." to "Android 系统框架（ROM）",
        "libcore." to "Android 核心库",
        "okhttp3." to "OkHttp 网络库",
        "org.json" to "JSON 解析",
        "kotlin." to "Kotlin 标准库",
        "dalvik." to "Dalvik/ART 虚拟机",
        "javax." to "Java 扩展库",
        "java." to "Java 标准库",
        "okio." to "Okio IO 库",
    ).sortedByDescending { it.first.length }

    /** 方法名语义表。 */
    private val methodMeanings: Map<String, String> = linkedMapOf(
        "onCreate" to "页面/组件创建",
        "onCreateView" to "创建视图",
        "onViewCreated" to "视图创建完成",
        "onStart" to "页面可见",
        "onResume" to "页面回到前台",
        "onPause" to "页面失去焦点",
        "onStop" to "页面不可见",
        "onDestroy" to "页面销毁",
        "onDestroyView" to "视图销毁",
        "onSaveInstanceState" to "保存页面状态",
        "onRestoreInstanceState" to "恢复页面状态",
        "onClick" to "点击事件回调",
        "onItemClick" to "列表项点击",
        "onBindViewHolder" to "列表项绑定数据",
        "onCreateViewHolder" to "创建列表项视图",
        "onBind" to "服务绑定",
        "onReceive" to "广播接收",
        "doInBackground" to "后台任务执行",
        "onPostExecute" to "后台任务完成回调",
        "run" to "线程/任务主体",
        "call" to "异步调用体",
        "handleMessage" to "主线程消息处理",
        "dispatchMessage" to "消息分发",
        "performTraversals" to "视图测量/布局/绘制",
        "draw" to "视图绘制",
        "onDraw" to "自定义绘制",
        "measure" to "视图测量",
        "layout" to "视图布局",
        "inflate" to "加载布局",
        "setContentView" to "设置页面布局",
        "findViewById" to "查找控件",
        "startActivity" to "启动页面",
        "startService" to "启动服务",
        "bindService" to "绑定服务",
        "show" to "显示弹窗",
        "dismiss" to "关闭弹窗",
        "update" to "更新界面/数据",
        "refresh" to "刷新数据",
        "load" to "加载数据",
        "parse" to "解析数据",
        "decode" to "解码",
        "encode" to "编码",
        "execute" to "执行任务",
        "query" to "查询数据",
        "insert" to "写入数据",
        "requestLayout" to "请求重新布局",
        "invalidate" to "请求重绘",
        "post" to "投递到主线程",
        "lambda\$" to "匿名内部类 / Lambda 回调",
        "access\$" to "内部类访问外部成员",
        "<init>" to "构造方法",
        "<clinit>" to "静态初始化块",
        "main" to "主入口",
    )

    /**
     * 按异常（或 Error）名字查中文解读。
     *
     * 规则与原始 `CnDictionary.lookup` 一致：逐段剥掉包名（`java.lang.NullPointerException`
     * → `NullPointerException`），精确命中；未命中则 `*Exception` 落到通用「Exception」条目、
     * `*Error` 落到通用「Error」条目；再不行返回 null。
     */
    fun exceptionInfo(name: String?): ExceptionInfo? {
        if (name == null) return null

        var key = name.trim()
        if (key.isEmpty()) return null

        while (key.contains('.')) {
            key = key.substring(key.indexOf('.') + 1)
        }

        exceptions[key]?.let { return it }

        if (key.endsWith("Exception")) return exceptions["Exception"]
        if (key.endsWith("Error")) return exceptions["Error"]

        return null
    }

    /**
     * 按一帧（类名 / 原始帧）匹配责任模块，**最长前缀优先**。
     *
     * @return 命中的模块中文名；空输入或未命中返回 null（调用方用 [moduleOrFallback] 做原始兜底）。
     */
    fun moduleFor(frame: String?): String? {
        if (frame.isNullOrEmpty()) return null

        for ((prefix, label) in modulePrefixes) {
            if (frame.startsWith(prefix)) return label
        }

        return null
    }

    /** 原始 `CnDictionary.module()` 的语义：空 → [MODULE_EMPTY]，未命中 → [MODULE_FALLBACK]。 */
    fun moduleOrFallback(frame: String?): String {
        if (frame.isNullOrEmpty()) return MODULE_EMPTY
        return moduleFor(frame) ?: MODULE_FALLBACK
    }

    /**
     * 方法名 → 中文语义。
     *
     * 先查表，再按前缀猜（get/set/is|has/load/init/handle/on），猜不出来返回 null
     * （原始实现返回空串）。
     */
    fun methodSemantics(method: String?): String? {
        if (method == null) return null

        methodMeanings[method]?.let { return it }

        val lower = method.lowercase()
        return when {
            lower.startsWith("get") -> "读取属性 " + method.substring(3)
            lower.startsWith("set") -> "设置属性 " + method.substring(3)
            lower.startsWith("is") || lower.startsWith("has") -> "状态判断 $method"
            lower.startsWith("load") -> "加载 " + method.substring(4)
            lower.startsWith("init") -> "初始化 " + method.substring(4)
            lower.startsWith("handle") -> "处理 " + method.substring(6)
            lower.startsWith("on") -> "事件回调 " + method.substring(2)
            else -> null
        }
    }

    /**
     * ANR reason → 中文释义。判断顺序与原始实现完全一致（输入 null 返回空串）。
     */
    fun anrReason(reason: String?): String {
        if (reason == null) return ""

        val lower = reason.lowercase()
        return when {
            lower.contains("input dispatching timed out") -> "输入事件分发超时：主线程 5 秒内没处理完点击/触摸事件"
            lower.contains("broadcast of intent") -> "广播接收超时：广播在限定时间内没有执行完"
            lower.contains("executing service") -> "服务执行超时：Service 的 onStartCommand/onCreate 卡住"
            lower.contains("contentprovider") || lower.contains("content provider") -> "ContentProvider 发布超时：初始化阶段耗时过长"
            lower.contains("no focused window") -> "无焦点窗口：应用可能卡在启动或界面未就绪"
            lower.contains("key dispatching timed out") -> "按键事件分发超时：主线程处理按键卡住"
            lower.contains("waiting") -> "主线程等待锁/资源未返回"
            else -> "主线程长时间未响应"
        }
    }

    /** signal 编号 → 中文释义（11/31/4/5/6/7/8 有专门文案，其余回落为「信号 N」）。 */
    fun signalText(signal: Int?): String = when (signal) {
        null -> "未知信号"
        11 -> "SIGSEGV：段错误（空指针或野指针访问内存）"
        31 -> "SIGSYS：非法系统调用"
        4 -> "SIGILL：执行了非法指令（常见于 ABI/CPU 不兼容或 so 损坏）"
        5 -> "SIGTRAP：断点/陷阱（调试或断言触发）"
        6 -> "SIGABRT：主动 abort（通常由断言、C++ 异常、堆损坏引起）"
        7 -> "SIGBUS：总线错误（内存映射文件被截断）"
        8 -> "SIGFPE：算术错误（整数除零）"
        else -> "信号 $signal"
    }
}
