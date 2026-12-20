package com.f0x1d.logfox.mcp.impl.tools

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import com.f0x1d.logfox.mcp.api.McpTool
import com.f0x1d.logfox.mcp.api.ToolResult
import com.f0x1d.logfox.mcp.impl.stringOrNull
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipFile
import java.util.Locale

/**
 * `apk_scan` tool: static analysis of an installed APK.
 *
 * Rewritten from the "DexScanner / SuperAnalysis" ideas of the reverse-log-monitor-app dump:
 * that implementation turned the raw dex bytes into chars one by one as Latin-1 (so non-ASCII
 * keywords could never match), read a whole multi-megabyte dex into the Java heap per entry and
 * looked for <uses-permission> inside decompiled .java sources. Here the permission/component
 * data comes from PackageManager (authoritative), and the dex scan searches the raw bytes as
 * ISO-8859-1 (ASCII keywords only, no decoding step, bounded read) so it cannot OOM and cannot
 * be fooled by the charset.
 */
class ApkScanTool(
    private val context: Context,
) : McpTool {

    override val name: String = "apk_scan"

    override val description: String =
        "Static analysis of an installed APK: version/target/abi, permissions, exported " +
            "components, native libraries and a keyword scan of the dex bytecode (root/hook " +
            "detection, crypto, TLS/proxy, telemetry SDKs, dynamic loading). Useful to assess an " +
            "app that shows up in the logs or produces a crash."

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
        "dex_bytes_scanned" to prop("integer"),
        "permissions" to arraySchema("string"),
        "native_libs" to arraySchema("string"),
        "activities" to prop("integer"),
        "services" to prop("integer"),
        "receivers" to prop("integer"),
        "providers" to prop("integer"),
        "hits" to arraySchema("object"),
    )

    override suspend fun call(params: JsonObject): ToolResult = try {
        val packageName = params.stringOrNull("package")?.trim().orEmpty()

        if (packageName.isEmpty()) {
            return ToolResult.Error("'package' is required", badRequest = true)
        }

        val result = withContext(Dispatchers.IO) { scan(packageName) }

        result ?: ToolResult.Error("Package '$packageName' is not installed", badRequest = true)
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (throwable: Throwable) {
        if (throwable is CancellationException) throw throwable

        Timber.e(throwable, "MCP apk_scan failed")
        ToolResult.Error("Failed to scan package: ${throwable.message ?: throwable.javaClass.simpleName}")
    }

    private fun scan(packageName: String): ToolResult? {
        val pm = context.packageManager
        val info = runCatching {
            pm.getPackageInfo(
                packageName,
                PackageManager.GET_PERMISSIONS or
                    PackageManager.GET_ACTIVITIES or
                    PackageManager.GET_SERVICES or
                    PackageManager.GET_RECEIVERS or
                    PackageManager.GET_PROVIDERS,
            )
        }.getOrNull() ?: return null

        val appInfo: ApplicationInfo = info.applicationInfo ?: return null
        val apkFile = File(appInfo.sourceDir)

        val permissions = info.requestedPermissions?.toList().orEmpty()
        val dexScan = scanDex(apkFile)

        val structured = JsonObject().apply {
            addProperty("package", packageName)
            addProperty("label", runCatching { pm.getApplicationLabel(appInfo).toString() }.getOrDefault(""))
            addProperty("version_name", info.versionName ?: "")
            addProperty("version_code", versionCodeOf(info))
            addProperty("min_sdk", appInfo.minSdkVersion)
            addProperty("target_sdk", appInfo.targetSdkVersion)
            addProperty("debuggable", (appInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0)
            addProperty("apk_size", apkFile.length())
            addProperty("dex_count", dexScan.dexCount)
            addProperty("dex_bytes_scanned", dexScan.bytesScanned)
            add("permissions", JsonArray().apply { permissions.forEach { add(it) } })
            add("native_libs", JsonArray().apply { dexScan.nativeLibs.forEach { add(it) } })
            addProperty("activities", info.activities?.size ?: 0)
            addProperty("services", info.services?.size ?: 0)
            addProperty("receivers", info.receivers?.size ?: 0)
            addProperty("providers", info.providers?.size ?: 0)
            add(
                "hits",
                JsonArray().apply {
                    dexScan.hits.forEach { hit ->
                        add(
                            JsonObject().apply {
                                addProperty("category", hit.category)
                                addProperty("keyword", hit.keyword)
                            },
                        )
                    }
                },
            )
        }

        val text = buildString {
            append("Package: ").append(packageName)
            append(" v").append(info.versionName ?: "?").append(" (").append(versionCodeOf(info)).append(")\n")
            append("SDK: min ").append(appInfo.minSdkVersion).append(", target ").append(appInfo.targetSdkVersion)
            append(", debuggable=").append((appInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0).append('\n')
            append("APK: ").append(dexScan.dexCount).append(" dex, ")
            append(dexScan.bytesScanned / 1024).append(" KB scanned, ")
            append(permissions.size).append(" permissions, ")
            append(dexScan.nativeLibs.size).append(" native libs\n")

            if (dexScan.hits.isNotEmpty()) {
                append("Hits:\n")
                dexScan.hits.forEach { hit ->
                    append("  [").append(hit.category).append("] ").append(hit.keyword).append('\n')
                }
            } else {
                append("No category keywords found in the dex strings.")
            }
        }

        return ToolResult.text(text, structured)
    }

    @Suppress("DEPRECATION")
    private fun versionCodeOf(info: android.content.pm.PackageInfo): Long =
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            info.versionCode.toLong()
        }

    private class Hit(val category: String, val keyword: String)

    private class DexScan(
        val dexCount: Int,
        val bytesScanned: Int,
        val nativeLibs: List<String>,
        val hits: List<Hit>,
    )

    private fun scanDex(apk: File): DexScan {
        var dexCount = 0
        var bytesScanned = 0
        val nativeLibs = LinkedHashSet<String>()
        val hits = ArrayList<Hit>()
        val seenHits = HashSet<String>()

        if (!apk.isFile) return DexScan(0, 0, emptyList(), emptyList())

        runCatching {
            ZipFile(apk).use { zip ->
                val entries = zip.entries()

                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()

                    if (entry.isDirectory) continue

                    if (entry.name.startsWith("lib/") && entry.name.endsWith(".so")) {
                        nativeLibs.add(entry.name.substringAfterLast('/'))
                        continue
                    }

                    if (!DEX_NAME.matches(entry.name)) continue
                    if (dexCount >= MAX_DEX_FILES || bytesScanned >= MAX_TOTAL_DEX_BYTES) continue

                    dexCount++

                    val budget = (MAX_TOTAL_DEX_BYTES - bytesScanned).coerceAtLeast(0)
                    val sizeKnown = entry.size
                    val limit = if (sizeKnown > 0) minOf(sizeKnown, budget.toLong()).toInt() else budget
                    val bytes = readBounded(zip, entry.name, limit)

                    bytesScanned += bytes.size

                    // ISO-8859-1 maps every byte to one char: no decoding step, every ASCII keyword
                    // matches exactly as it appears in the dex string table (the old per-byte
                    // Latin-1 loop broke on multi-byte UTF-8 and lowered non-ASCII bytes into
                    // unrelated characters)
                    val text = String(bytes, Charsets.ISO_8859_1).lowercase(Locale.ROOT)

                    for (category in CATEGORIES) {
                        for (keyword in category.keywords) {
                            if (seenHits.add(category.name + "\u0000" + keyword) && text.contains(keyword)) {
                                hits.add(Hit(category.name, keyword))
                            }
                        }
                    }
                }
            }
        }.onFailure { Timber.w(it, "APK scan of ${apk.name} failed") }

        return DexScan(
            dexCount = dexCount,
            bytesScanned = bytesScanned,
            nativeLibs = nativeLibs.toList(),
            hits = hits,
        )
    }

    private fun readBounded(zip: ZipFile, name: String, limit: Int): ByteArray {
        if (limit <= 0) return ByteArray(0)

        val entry = zip.getEntry(name) ?: return ByteArray(0)

        zip.getInputStream(entry).use { input ->
            val out = ByteArrayOutputStream(minOf(limit, 1 shl 20))

            val buffer = ByteArray(64 * 1024)
            var remaining = limit

            while (remaining > 0) {
                val read = input.read(buffer, 0, minOf(buffer.size, remaining))
                if (read <= 0) break

                out.write(buffer, 0, read)
                remaining -= read
            }

            return out.toByteArray()
        }
    }

    private class Category(val name: String, val keywords: List<String>)

    private companion object {
        val DEX_NAME = Regex("""classes\d*\.dex""")

        const val MAX_DEX_FILES = 16
        const val MAX_TOTAL_DEX_BYTES = 24 * 1024 * 1024

        val CATEGORIES = listOf(
            Category(
                "root_or_hook_detection",
                listOf(
                    "frida", "xposed", "magisk", "superuser", "/system/xbin/su",
                    "ro.debuggable", "ro.secure", "isrooted", "rootbeer",
                ),
            ),
            Category(
                "crypto",
                listOf(
                    "aes/", "rsa/", "desede", "cipher.getinstance", "messagedigest",
                    "hmacsha", "sha-256", "ecdsa", "keystore",
                ),
            ),
            Category(
                "tls_or_proxy",
                listOf(
                    "trustmanager", "hostnameverifier", "okhttp", "http_proxy",
                    "x-forwarded-for", "sslcontext", "certificatepinner",
                ),
            ),
            Category(
                "dynamic_loading",
                listOf(
                    "dexclassloader", "inmemorydexclassloader", "dalvik.system.pathclassloader",
                    "loadedapk", "java.lang.reflect.method",
                ),
            ),
            Category(
                "telemetry_sdk",
                listOf(
                    "firebase", "umeng", "appsflyer", "bugly", "talkingdata",
                    "sensorsdata", "getui", "jpush",
                ),
            ),
            Category(
                "network_capture",
                listOf(
                    "vpnservice", "packetdroid", "zdtun", "socks5", "httpproxy",
                ),
            ),
        )
    }
}
