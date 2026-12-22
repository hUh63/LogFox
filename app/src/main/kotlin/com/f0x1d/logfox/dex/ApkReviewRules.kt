package com.f0x1d.logfox.dex

/**
 * One SuperAnalysis dimension that is answered from the dex instead of from the manifest.
 *
 * [needles] are lowercase substrings looked up in the string tables (a literal such as
 * `http://` or `frida`); [apis] are references looked up in the instruction index
 * (`java.lang.Class#forName`, or a bare type name for "this class is used"). A rule may use
 * either or both - the result is merged into one finding.
 */
internal class ApkRule(
    val id: String,
    val severity: ApkSeverity,
    val titleKey: String,
    val score: Int,
    val needles: List<String> = emptyList(),
    val apis: List<String> = emptyList(),
)

/**
 * The rule table of the review, plus the two facts only the package manager knows: the
 * dangerous permission groups and the cleartext-traffic flag.
 *
 * A note on the permission list: `PackageManager` reports which permissions an app requests but
 * not their protection level (that needs the `protectionLevel` of the permission's own
 * `PackageInfo`, which is not readable for permissions LogFox does not hold). So the dangerous
 * ones are listed here by name and group - the list is the documented `dangerous` set of the
 * platform and changes rarely.
 */
internal object ApkReviewRules {

    /** Finding ids, also used as the `key` of the string resource of the title. */
    const val ID_EXPORTED = "exported_components"
    const val ID_PERMISSIONS = "dangerous_permissions"
    const val ID_CLEARTEXT_ALLOWED = "cleartext_allowed"
    const val ID_CLEARTEXT_URLS = "cleartext_urls"
    const val ID_WEBVIEW_JS = "webview_js"
    const val ID_DYNAMIC_LOADING = "dynamic_loading"
    const val ID_REFLECTION = "reflection"
    const val ID_WEAK_CRYPTO = "weak_crypto"
    const val ID_SENSITIVE_API = "sensitive_api"
    const val ID_SQL_RAW = "sql_raw"
    const val ID_EXTERNAL_STORAGE = "external_storage"
    const val ID_NETWORK = "network"
    const val ID_ANTI_ANALYSIS = "anti_analysis"
    const val ID_NATIVE_LIBS = "native_libs"

    /** `android:usesCleartextTraffic` of the application, as ApplicationInfo.flags stores it. */
    const val FLAG_USES_CLEARTEXT_TRAFFIC = 1 shl 27

    /** API 28 was the release where the default of cleartext traffic flipped to "not allowed". */
    const val TARGET_SDK_CLEARTEXT_DEFAULT = 28

    /** `android.permission.*` -> group name, for the permissions the platform rates dangerous. */
    val DANGEROUS_PERMISSIONS: Map<String, String> = linkedMapOf(
        "android.permission.READ_SMS" to "sms",
        "android.permission.RECEIVE_SMS" to "sms",
        "android.permission.SEND_SMS" to "sms",
        "android.permission.RECEIVE_MMS" to "sms",
        "android.permission.RECEIVE_WAP_PUSH" to "sms",
        "android.permission.READ_CALL_LOG" to "call_log",
        "android.permission.WRITE_CALL_LOG" to "call_log",
        "android.permission.PROCESS_OUTGOING_CALLS" to "call_log",
        "android.permission.READ_PHONE_STATE" to "phone",
        "android.permission.READ_PHONE_NUMBERS" to "phone",
        "android.permission.CALL_PHONE" to "phone",
        "android.permission.ANSWER_PHONE_CALLS" to "phone",
        "android.permission.READ_CONTACTS" to "contacts",
        "android.permission.WRITE_CONTACTS" to "contacts",
        "android.permission.GET_ACCOUNTS" to "contacts",
        "android.permission.ACCESS_FINE_LOCATION" to "location",
        "android.permission.ACCESS_COARSE_LOCATION" to "location",
        "android.permission.ACCESS_BACKGROUND_LOCATION" to "location",
        "android.permission.CAMERA" to "camera",
        "android.permission.RECORD_AUDIO" to "microphone",
        "android.permission.READ_EXTERNAL_STORAGE" to "storage",
        "android.permission.WRITE_EXTERNAL_STORAGE" to "storage",
        "android.permission.READ_CALENDAR" to "calendar",
        "android.permission.WRITE_CALENDAR" to "calendar",
        "android.permission.BODY_SENSORS" to "sensors",
        "android.permission.READ_MEDIA_IMAGES" to "media",
        "android.permission.READ_MEDIA_VIDEO" to "media",
        "android.permission.READ_MEDIA_AUDIO" to "media",
        "android.permission.POST_NOTIFICATIONS" to "notifications",
        "android.permission.SYSTEM_ALERT_WINDOW" to "overlay",
        "android.permission.REQUEST_INSTALL_PACKAGES" to "packages",
        "android.permission.QUERY_ALL_PACKAGES" to "packages",
    )

    /** The dex rules, in the order the report lists them (before it sorts by score). */
    val RULES: List<ApkRule> = listOf(
        ApkRule(
            id = ID_CLEARTEXT_URLS,
            severity = ApkSeverity.MEDIUM,
            titleKey = "dex_rule_cleartext_urls",
            score = 6,
            needles = listOf("http://", "ws://"),
        ),
        ApkRule(
            id = ID_WEBVIEW_JS,
            severity = ApkSeverity.HIGH,
            titleKey = "dex_rule_webview_js",
            score = 12,
            needles = listOf("javascript:"),
            apis = listOf(
                "android.webkit.WebView#addJavascriptInterface",
                "android.webkit.WebView#loadUrl",
                "android.webkit.WebSettings#setJavaScriptEnabled",
                "android.webkit.WebSettings#setAllowFileAccess",
                "android.webkit.WebSettings#setAllowFileAccessFromFileURLs",
                "android.webkit.WebSettings#setAllowUniversalAccessFromFileURLs",
                "android.webkit.WebSettings#setSupportMultipleWindows",
            ),
        ),
        ApkRule(
            id = ID_DYNAMIC_LOADING,
            severity = ApkSeverity.HIGH,
            titleKey = "dex_rule_dynamic_loading",
            score = 12,
            needles = listOf("dexclassloader", "inmemorydexclassloader", "libdvm"),
            apis = listOf(
                "dalvik.system.DexClassLoader",
                "dalvik.system.PathClassLoader",
                "dalvik.system.InMemoryDexClassLoader",
                "dalvik.system.DexFile",
                "java.lang.System#loadLibrary",
                "java.lang.System#load",
                "java.lang.Runtime#loadLibrary",
            ),
        ),
        ApkRule(
            id = ID_REFLECTION,
            severity = ApkSeverity.LOW,
            titleKey = "dex_rule_reflection",
            score = 5,
            apis = listOf(
                "java.lang.Class#forName",
                "java.lang.reflect.Method#invoke",
                "java.lang.reflect.Field#get",
                "java.lang.reflect.Field#set",
                "java.lang.reflect.Constructor#newInstance",
            ),
        ),
        ApkRule(
            id = ID_WEAK_CRYPTO,
            severity = ApkSeverity.MEDIUM,
            titleKey = "dex_rule_weak_crypto",
            score = 8,
            needles = listOf("aes/ecb", "/ecb/", "desede", "des/ede", "rc4", "md5", "sha-1", "sha1"),
            apis = listOf(
                "javax.crypto.Cipher#getInstance",
                "java.security.MessageDigest#getInstance",
                "javax.crypto.Cipher#getIV",
            ),
        ),
        ApkRule(
            id = ID_SENSITIVE_API,
            severity = ApkSeverity.MEDIUM,
            titleKey = "dex_rule_sensitive_api",
            score = 10,
            apis = listOf(
                "android.telephony.TelephonyManager#getDeviceId",
                "android.telephony.TelephonyManager#getImei",
                "android.telephony.TelephonyManager#getSubscriberId",
                "android.telephony.TelephonyManager#getLine1Number",
                "android.telephony.TelephonyManager",
                "android.telephony.SmsManager",
                "android.provider.ContactsContract",
                "android.provider.CalendarContract",
                "android.provider.MediaStore",
                "android.provider.Settings\$Secure#getString",
                "android.content.ClipboardManager",
                "android.location.LocationManager",
                "android.accounts.AccountManager",
                "android.media.MediaRecorder",
                "android.content.ContentResolver#query",
            ),
        ),
        ApkRule(
            id = ID_SQL_RAW,
            severity = ApkSeverity.LOW,
            titleKey = "dex_rule_sql_raw",
            score = 4,
            needles = listOf(" or 1=1", " or 1 = 1", "' or '1'='1", "\" or \"1\"=\"1"),
            apis = listOf(
                "android.database.sqlite.SQLiteDatabase#rawQuery",
                "android.database.sqlite.SQLiteDatabase#execSQL",
            ),
        ),
        ApkRule(
            id = ID_EXTERNAL_STORAGE,
            severity = ApkSeverity.LOW,
            titleKey = "dex_rule_external_storage",
            score = 4,
            needles = listOf("/sdcard", "/storage/emulated/0"),
            apis = listOf(
                "android.os.Environment#getExternalStorageDirectory",
                "android.os.Environment#getExternalStoragePublicDirectory",
                "android.os.Environment#getExternalStorageState",
            ),
        ),
        ApkRule(
            id = ID_NETWORK,
            severity = ApkSeverity.INFO,
            titleKey = "dex_rule_network",
            score = 2,
            apis = listOf(
                "java.net.Socket",
                "java.net.ServerSocket",
                "java.net.HttpURLConnection",
                "java.net.URL#openConnection",
                "java.net.DatagramSocket",
                "okhttp3.OkHttpClient",
                "org.java_websocket.client.WebSocketClient",
            ),
        ),
        ApkRule(
            id = ID_ANTI_ANALYSIS,
            severity = ApkSeverity.LOW,
            titleKey = "dex_rule_anti_analysis",
            score = 4,
            needles = listOf(
                "frida",
                "xposed",
                "magisk",
                "supersu",
                "test-keys",
                "ro.debuggable",
                "ro.secure",
                "isdebuggerconnected",
                "ptrace",
                "/system/xbin/su",
                "/system/bin/su",
                "busybox",
                "android_id",
                "goldfish",
                "generic_x86",
            ),
        ),
    )

    /** Every needle the review looks for, in one list for a single walk of the string tables. */
    fun needles(): List<String> {
        val all = LinkedHashSet<String>()

        for (rule in RULES) all.addAll(rule.needles)

        return all.toList()
    }

    /** The title resource of a finding id (`exported_components` -> `dex_rule_exported_components`). */
    fun titleKeyOf(id: String): String = "dex_rule_" + id
}
