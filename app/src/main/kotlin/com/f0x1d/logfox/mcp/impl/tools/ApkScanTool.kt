package com.f0x1d.logfox.mcp.impl.tools

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import com.f0x1d.logfox.mcp.api.McpTool
import com.f0x1d.logfox.mcp.api.ToolResult
import com.f0x1d.logfox.nativebridge.LogFoxNative
import com.f0x1d.logfox.mcp.impl.stringOrNull
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.util.Locale
import java.util.zip.ZipFile

/**
 * `apk_scan` tool: static analysis of an installed APK.
 *
 * Rewritten from the "DexScanner / SuperAnalysis" ideas of the reverse-log-monitor-app dump:
 * that implementation turned the raw dex bytes into chars one by one as Latin-1 (so non-ASCII
 * keywords could never match), read a whole multi-megabyte dex into the Java heap per entry and
 * looked for <uses-permission> inside decompiled .java sources. Here the permission/component
 * data comes from PackageManager (authoritative), and the dex scan searches the raw bytes directly
 * (single-pass ASCII case-folded Aho-Corasick automaton in Rust over the raw ByteArray, with a
 * Boyer-Moore-Horspool Kotlin fallback when the native library is absent, no ISO_8859_1 String +
 * lowercase String copies, one reusable read buffer per scan) so it cannot OOM and cannot be
 * fooled by the charset.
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
    } catch (e: IllegalArgumentException) {
        ToolResult.Error(e.message ?: "Invalid arguments", badRequest = true)
    } catch (throwable: Throwable) {
        if (throwable is CancellationException) throw throwable

        Timber.e(throwable, "MCP apk_scan failed")
        ToolResult.Error("Failed to scan package: ${throwable.message ?: throwable.javaClass.simpleName}")
    }

    private suspend fun scan(packageName: String): ToolResult? {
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

    private class ByteSlice(val buffer: ByteArray, val size: Int)

    private class KeywordPattern(
        val category: String,
        val keyword: String,
        val needle: ByteArray,
        val badChar: IntArray,
    )

    private suspend fun scanDex(apk: File): DexScan {
        var dexCount = 0
        var bytesScanned = 0
        val nativeLibs = LinkedHashSet<String>()

        // Per-keyword-index "found anywhere" flags (indexed by KEYWORD_PATTERNS index). Only a real
        // match sets its flag, so a keyword that misses classes.dex is STILL searched in
        // classes2.dex..classesN.dex (the old seenHits.add(key) marked misses as done and searched
        // only the first dex). Order is preserved when collecting `hits` below.
        val hitFound = BooleanArray(KEYWORD_PATTERNS.size)
        var remainingKeywords = KEYWORD_PATTERNS.size
        var readBuffer = ByteArray(0)

        if (!apk.isFile) return DexScan(0, 0, emptyList(), emptyList())

        try {
            ZipFile(apk).use { zip ->
                val entries = zip.entries()

                while (entries.hasMoreElements()) {
                    currentCoroutineContext().ensureActive()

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
                    val slice = readBounded(zip, entry.name, limit, readBuffer)
                    readBuffer = slice.buffer

                    bytesScanned += slice.size

                    // Rust: one linear pass over the folded byte stream finds all keywords at
                    // once (instead of ~48 separate BMH passes over the same megabytes).
                    val nativeHits = if (remainingKeywords > 0) {
                        LogFoxNative.apkKeywordScan(slice.buffer, slice.size, KEYWORD_STRINGS)
                    } else {
                        null
                    }

                    if (nativeHits != null) {
                        for (index in nativeHits) {
                            if (index in hitFound.indices && !hitFound[index]) {
                                hitFound[index] = true
                                remainingKeywords--
                            }
                        }
                    } else if (remainingKeywords > 0) {
                        // Fallback: scan the raw ByteArray directly with ASCII case-folding +
                        // precompiled BMH bad-character tables (no multi-megabyte String copies).
                        for (index in KEYWORD_PATTERNS.indices) {
                            if ((index and 0x07) == 0) currentCoroutineContext().ensureActive()
                            if (hitFound[index]) continue

                            val pattern = KEYWORD_PATTERNS[index]
                            if (containsAsciiFold(slice.buffer, slice.size, pattern)) {
                                hitFound[index] = true
                                remainingKeywords--
                            }
                        }
                    }
                }
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (e: Exception) {
            Timber.w(e, "APK scan of ${apk.name} failed")
        }

        val hits = ArrayList<Hit>(remainingKeywords.let { KEYWORD_PATTERNS.size - it })
        for (index in KEYWORD_PATTERNS.indices) {
            if (hitFound[index]) {
                val pattern = KEYWORD_PATTERNS[index]
                hits.add(Hit(pattern.category, pattern.keyword))
            }
        }

        return DexScan(
            dexCount = dexCount,
            bytesScanned = bytesScanned,
            nativeLibs = nativeLibs.toList(),
            hits = hits,
        )
    }

    /**
     * Reads up to `limit` bytes straight into a reusable [reuse] ByteArray (growing it once as needed
     * and never copying with ByteArrayOutputStream.toByteArray). Callers must consume [ByteSlice.size]
     * bytes before the next read overwrites the shared buffer.
     */
    private suspend fun readBounded(
        zip: ZipFile,
        name: String,
        limit: Int,
        reuse: ByteArray,
    ): ByteSlice {
        if (limit <= 0) return ByteSlice(reuse, 0)

        val entry = zip.getEntry(name) ?: return ByteSlice(reuse, 0)

        zip.getInputStream(entry).use { input ->
            var buffer = if (reuse.size >= minOf(limit, MIN_READ_CHUNK_BYTES)) {
                reuse
            } else {
                ByteArray(minOf(limit, maxOf(MIN_READ_CHUNK_BYTES, reuse.size)))
            }
            var offset = 0

            while (offset < limit) {
                if (offset == buffer.size) {
                    val grown = minOf(limit.toLong(), buffer.size.toLong() * 2L).toInt()
                    if (grown <= buffer.size) break
                    buffer = buffer.copyOf(grown)
                }

                currentCoroutineContext().ensureActive()

                val toRead = minOf(minOf(MAX_READ_CHUNK_BYTES, limit - offset), buffer.size - offset)
                val read = input.read(buffer, offset, toRead)
                if (read <= 0) break

                offset += read
            }

            return ByteSlice(buffer, offset)
        }
    }

    /**
     * Case-insensitive ASCII substring search (Horspool variant with ASCII case folding on the
     * window characters). Equivalent to searching an ISO_8859_1-decoded, lowercase copy of
     * `haystack[0 until length]` for `pattern.needle` (keywords are pure ASCII; non-ASCII bytes >=
     * 0x80 never match any keyword byte < 0x80).
     */
    private fun containsAsciiFold(haystack: ByteArray, length: Int, pattern: KeywordPattern): Boolean {
        val needle = pattern.needle
        val m = needle.size
        if (m == 0) return true
        if (length < m) return false

        val badChar = pattern.badChar
        val last = m - 1
        var pos = last

        while (pos < length) {
            var j = last
            var probe = pos

            while (j >= 0) {
                val b = haystack[probe].toInt() and 0xFF
                val folded = if (b in 'A'.code..'Z'.code) b + 32 else b
                if (folded != (needle[j].toInt() and 0xFF)) break
                j--
                probe--
            }

            if (j < 0) return true

            // badChar is indexed by folded (lowercase ASCII) bytes, so fold the window's
            // trailing byte before looking up the shift; otherwise an uppercase tail byte
            // misses the table and shifts by m, skipping possible matches.
            val tail = haystack[pos].toInt() and 0xFF
            val tailFolded = if (tail in 'A'.code..'Z'.code) tail + 32 else tail
            pos += badChar[tailFolded]
        }

        return false
    }

    private class Category(val name: String, val keywords: List<String>)

    private companion object {
        val DEX_NAME = Regex("""classes\d*\.dex""")

        const val MAX_DEX_FILES = 16
        const val MAX_TOTAL_DEX_BYTES = 24 * 1024 * 1024
        const val MIN_READ_CHUNK_BYTES = 256 * 1024
        const val MAX_READ_CHUNK_BYTES = 256 * 1024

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

        private fun toLowerAsciiBytes(keyword: String): ByteArray {
            val lower = keyword.lowercase(Locale.ROOT)
            return ByteArray(lower.length) { lower[it].code.toByte() }
        }

        private val KEYWORD_STRINGS: Array<String> =
            CATEGORIES.flatMap { it.keywords }.toTypedArray()

        private val KEYWORD_PATTERNS: List<KeywordPattern> = CATEGORIES.flatMap { category ->
            category.keywords.map { keyword ->
                val needle = toLowerAsciiBytes(keyword)
                val badChar = IntArray(256) { needle.size }
                for (i in 0 until needle.size - 1) {
                    badChar[needle[i].toInt() and 0xFF] = needle.size - 1 - i
                }

                KeywordPattern(category.name, keyword, needle, badChar)
            }
        }
    }
}
