package com.f0x1d.logfox.feature.crashes.api.diagnosis

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.SystemClock
import java.io.File
import java.util.Locale
import java.util.TimeZone

/**
 * 设备与环境快照（移植自 CrashLens 1.5.8 的 `DeviceSnap`）。
 *
 * 只收集**不需要任何权限、也不依赖 shell/root/Shizuku** 的信息：
 * `Build.*`、`ActivityManager.MemoryInfo`、`StatFs`、`resources.displayMetrics`、
 * 粘性广播 `ACTION_BATTERY_CHANGED`、`/proc/version`。
 * 原实现里的「日志通道 / Root / Shizuku / 日志读取权限 / 完整性自检」在 LogFox 里没有对应概念，未移植。
 *
 * 注意：`collect()` 会读 `/proc/version`（文件 IO），请在后台线程调用。
 */
data class DeviceSnapshot(
    val brand: String? = null,
    val manufacturer: String? = null,
    val model: String? = null,
    val device: String? = null,
    val product: String? = null,
    val androidRelease: String? = null,
    val sdkInt: Int? = null,
    val buildDisplay: String? = null,
    val fingerprint: String? = null,
    val securityPatch: String? = null,
    val supportedAbis: String? = null,
    val cpuCores: Int? = null,
    val kernelVersion: String? = null,
    val javaVm: String? = null,
    val totalMemBytes: Long? = null,
    val availMemBytes: Long? = null,
    val lowMemory: Boolean? = null,
    val heapMaxBytes: Long? = null,
    val heapUsedBytes: Long? = null,
    val storageTotalBytes: Long? = null,
    val storageFreeBytes: Long? = null,
    val screenWidthPx: Int? = null,
    val screenHeightPx: Int? = null,
    val densityDpi: Int? = null,
    val density: Float? = null,
    val batteryPercent: Int? = null,
    val batteryTemperatureC: Double? = null,
    val languageTag: String? = null,
    val timeZoneId: String? = null,
    val uptimeMillis: Long? = null,
    val appVersion: String? = null,
    val packageName: String? = null,
) {

    /**
     * 按原 `DeviceSnap.markdown` 的风格（`- **键**：值`）输出「设备与环境」一节。
     * 缺失（null / 空串）的字段直接跳过，不会出现空行。
     */
    fun toMarkdown(): String = buildString {
        append("### 设备与环境\n\n")
        for ((key, value) in entries()) {
            append("- **").append(key).append("**：").append(value).append('\n')
        }
    }

    /** 键值对列表（顺序即 Markdown 里的顺序），同时供 JSON 的 `device` 对象使用。 */
    fun entries(): List<Pair<String, String>> {        val items = mutableListOf<Pair<String, String>>()

        val brandModel = listOfNotNull(brand?.takeIf { it.isNotEmpty() }, model?.takeIf { it.isNotEmpty() })
            .joinToString(" ")
        if (brandModel.isNotEmpty()) items += "品牌 / 型号" to brandModel
        manufacturer?.takeIf { it.isNotEmpty() }?.let { items += "厂商" to it }

        val deviceCode = listOfNotNull(device?.takeIf { it.isNotEmpty() }, product?.takeIf { it.isNotEmpty() })
            .joinToString(" / ")
        if (deviceCode.isNotEmpty()) items += "设备代号" to deviceCode

        if (!androidRelease.isNullOrEmpty() || sdkInt != null) {
            items += "Android 版本" to buildString {
                append(androidRelease.orEmpty())
                sdkInt?.let { append("（SDK ").append(it).append("）") }
            }
        }

        val rom = listOfNotNull(buildDisplay?.ifEmpty { null }, fingerprint?.ifEmpty { null }).joinToString("  ")
        if (rom.isNotEmpty()) items += "ROM / 构建号" to rom
        securityPatch?.takeIf { it.isNotEmpty() }?.let { items += "系统补丁" to it }
        supportedAbis?.takeIf { it.isNotEmpty() }?.let { items += "CPU 架构" to it }
        cpuCores?.let { items += "CPU 核心" to "$it 核" }
        kernelVersion?.takeIf { it.isNotEmpty() }?.let { items += "内核" to it }
        javaVm?.takeIf { it.isNotEmpty() }?.let { items += "Java 运行时" to it }

        val totalMem = totalMemBytes
        if (totalMem != null) {
            items += "运行内存" to buildString {
                append(fmtBytes(totalMem))
                append("（可用 ").append(fmtBytes(availMemBytes ?: 0L)).append("，")
                append(if (lowMemory == true) "低内存状态" else "正常")
                append("）")
            }
        }
        heapMaxBytes?.let { items += "本进程堆上限" to fmtBytes(it) }
        heapUsedBytes?.let { items += "本进程已用堆" to fmtBytes(it) }

        val totalStorage = storageTotalBytes
        if (totalStorage != null) {
            items += "内部存储" to buildString {
                append(fmtBytes(totalStorage))
                append("（可用 ").append(fmtBytes(storageFreeBytes ?: 0L)).append("）")
            }
        }

        val width = screenWidthPx
        val height = screenHeightPx
        if (width != null && height != null) {
            items += "屏幕" to buildString {
                append(width).append('×').append(height)
                densityDpi?.let { append(" @ ").append(it).append("dpi") }
            }
        }

        batteryPercent?.let { percent ->
            items += "电量" to buildString {
                append(percent).append('%')
                batteryTemperatureC?.takeIf { it > 0.0 }?.let { append("，温度 ").append(it).append('℃') }
            }
        }

        val localeAndZone = listOfNotNull(
            languageTag?.takeIf { it.isNotEmpty() },
            timeZoneId?.takeIf { it.isNotEmpty() },
        ).joinToString(" / ")
        if (localeAndZone.isNotEmpty()) items += "系统语言 / 时区" to localeAndZone

        uptimeMillis?.let { items += "系统运行时长" to uptimeText(it) }
        appVersion?.takeIf { it.isNotEmpty() }?.let { items += "应用版本" to it }
        packageName?.takeIf { it.isNotEmpty() }?.let { items += "包名" to it }

        return items
    }

    /**
     * 与 [entries] 完全相同的行，只是键换成了稳定的 ASCII 标识（`brand_model`、`android`…）。
     *
     * 供机器可读的导出（CSV / JSON 的 `device` 对象）使用：键要能被 grep / jq 稳定命中，
     * 中文字段名在不同的输出编码下不可靠。映射表里没有的标签原样返回，所以以后 [entries]
     * 新增一行也不会在这里丢数据。
     */
    fun entriesAscii(): List<Pair<String, String>> = entries().map { (key, value) ->
        (ASCII_KEYS[key] ?: key) to value
    }

    companion object {

        /** [entries] 的中文标签 → 机器可读键。 */
        private val ASCII_KEYS: Map<String, String> = mapOf(
            "品牌 / 型号" to "brand_model",
            "厂商" to "manufacturer",
            "设备代号" to "device",
            "Android 版本" to "android",
            "ROM / 构建号" to "build",
            "系统补丁" to "security_patch",
            "CPU 架构" to "abis",
            "CPU 核心" to "cpu_cores",
            "内核" to "kernel",
            "Java 运行时" to "java_vm",
            "运行内存" to "memory",
            "本进程堆上限" to "heap_max",
            "本进程已用堆" to "heap_used",
            "内部存储" to "storage",
            "屏幕" to "screen",
            "电量" to "battery",
            "系统语言 / 时区" to "locale_timezone",
            "系统运行时长" to "uptime",
            "应用版本" to "app_version",
            "包名" to "package_name",
        )

        /**
         * 采集设备与环境快照。任何一项失败都只让那一项为 null，不会抛异常。
         *
         * @param context 任意 Context（只用到 getSystemService / resources / packageName）
         * @param appVersion 当前应用版本号（如 `1.2.3 (45)`），调用方从 PackageManager 取好传进来
         */
        fun collect(context: Context, appVersion: String? = null): DeviceSnapshot {
            var snapshot = DeviceSnapshot(
                appVersion = appVersion,
                packageName = runCatching { context.packageName }.getOrNull(),
            )

            snapshot = runCatching {
                snapshot.copy(
                    brand = Build.BRAND,
                    manufacturer = Build.MANUFACTURER,
                    model = Build.MODEL,
                    device = Build.DEVICE,
                    product = Build.PRODUCT,
                    androidRelease = Build.VERSION.RELEASE,
                    sdkInt = Build.VERSION.SDK_INT,
                    buildDisplay = Build.DISPLAY,
                    fingerprint = Build.FINGERPRINT,
                    securityPatch = Build.VERSION.SECURITY_PATCH,
                    supportedAbis = runCatching { Build.SUPPORTED_ABIS.joinToString(", ") }.getOrNull(),
                    cpuCores = runCatching { Runtime.getRuntime().availableProcessors() }.getOrNull(),
                )
            }.getOrDefault(snapshot)

            snapshot = snapshot.copy(
                kernelVersion = runCatching { kernelVersion() }.getOrNull(),
                javaVm = runCatching {
                    val version = System.getProperty("java.vm.version") ?: "?"
                    val name = System.getProperty("java.vm.name") ?: "?"
                    "$version ($name)"
                }.getOrNull(),
            )

            snapshot = runCatching { collectMemory(context, snapshot) }.getOrDefault(snapshot)
            snapshot = runCatching { collectStorage(snapshot) }.getOrDefault(snapshot)
            snapshot = runCatching { collectScreen(context, snapshot) }.getOrDefault(snapshot)
            snapshot = runCatching { collectBattery(context, snapshot) }.getOrDefault(snapshot)

            snapshot = runCatching {
                snapshot.copy(
                    languageTag = Locale.getDefault().toLanguageTag(),
                    timeZoneId = TimeZone.getDefault().id,
                    uptimeMillis = SystemClock.elapsedRealtime(),
                )
            }.getOrDefault(snapshot)

            return snapshot
        }

        /** 字节数格式化（原始 `Proc.fmtBytes`）。 */
        fun fmtBytes(bytes: Long): String {
            if (bytes < 1024) return "$bytes B"

            val kb = bytes / 1024.0
            if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)

            val mb = kb / 1024.0
            if (mb < 1024.0) return String.format(Locale.US, "%.1f MB", mb)

            return String.format(Locale.US, "%.2f GB", mb / 1024.0)
        }

        /** uptime 毫秒 → 「X 天 Y 小时 Z 分」（原始 `DeviceSnap.uptime`）。 */
        fun uptimeText(uptimeMillis: Long): String {
            val days = uptimeMillis / 86_400_000L
            val hours = (uptimeMillis / 3_600_000L) % 24
            val minutes = (uptimeMillis / 60_000L) % 60

            return buildString {
                if (days > 0) append(days).append(" 天 ")
                append(hours).append(" 小时 ")
                append(minutes).append(" 分")
            }
        }

        /** 内核版本：先取 `os.version` 系统属性，读不到再退到 `/proc/version`。 */
        private fun kernelVersion(): String? {
            val property = System.getProperty("os.version")
            if (!property.isNullOrBlank()) return property

            val fromProc = runCatching {
                File("/proc/version").readLines().firstOrNull { it.isNotBlank() }?.trim()
            }.getOrNull()

            return fromProc?.takeIf { it.isNotEmpty() }
        }

        private fun collectMemory(context: Context, snapshot: DeviceSnapshot): DeviceSnapshot {
            var result = snapshot

            val activityManager = runCatching {
                context.getSystemService(ActivityManager::class.java)
            }.getOrNull()

            if (activityManager != null) {
                val info = ActivityManager.MemoryInfo()
                if (runCatching { activityManager.getMemoryInfo(info) }.isSuccess) {
                    result = result.copy(
                        totalMemBytes = info.totalMem,
                        availMemBytes = info.availMem,
                        lowMemory = info.lowMemory,
                    )
                }
            }

            runCatching {
                val runtime = Runtime.getRuntime()
                result = result.copy(
                    heapMaxBytes = runtime.maxMemory(),
                    heapUsedBytes = runtime.totalMemory() - runtime.freeMemory(),
                )
            }

            return result
        }

        private fun collectStorage(snapshot: DeviceSnapshot): DeviceSnapshot {
            val statFs = StatFs(Environment.getDataDirectory().absolutePath)
            return snapshot.copy(
                storageTotalBytes = statFs.blockCountLong * statFs.blockSizeLong,
                storageFreeBytes = statFs.availableBlocksLong * statFs.blockSizeLong,
            )
        }

        private fun collectScreen(context: Context, snapshot: DeviceSnapshot): DeviceSnapshot {
            val metrics = context.resources.displayMetrics
            return snapshot.copy(
                screenWidthPx = metrics.widthPixels,
                screenHeightPx = metrics.heightPixels,
                densityDpi = metrics.densityDpi,
                density = metrics.density,
            )
        }

        private fun collectBattery(context: Context, snapshot: DeviceSnapshot): DeviceSnapshot {
            val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                ?: return snapshot

            val level = intent.getIntExtra("level", -1)
            val scale = intent.getIntExtra("scale", 100)
            val temperature = intent.getIntExtra("temperature", 0)

            if (level < 0) return snapshot

            return snapshot.copy(
                batteryPercent = level * 100 / maxOf(1, scale),
                batteryTemperatureC = if (temperature > 0) temperature / 10.0 else null,
            )
        }
    }
}
