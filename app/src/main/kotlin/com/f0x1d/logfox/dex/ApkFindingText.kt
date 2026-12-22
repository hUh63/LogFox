package com.f0x1d.logfox.dex

import com.f0x1d.logfox.feature.strings.Strings

/**
 * Maps [ApkFinding.titleKey] and [ApkSeverity] to the string resources of the app.
 *
 * A `when` table instead of `resources.getIdentifier(key, ...)`: `getIdentifier` looks the name
 * up at runtime, is slow enough to be worth avoiding in a list, and answers 0 for a typo without
 * anybody noticing. Here the compiler checks that every resource exists, and an unknown key is
 * the single `else` branch.
 */
object ApkFindingText {

    /** @return the title resource of a finding, or 0 when the key is not known. */
    fun titleRes(key: String): Int = when (key) {
        "dex_rule_exported_components" -> Strings.dex_rule_exported_components
        "dex_rule_dangerous_permissions" -> Strings.dex_rule_dangerous_permissions
        "dex_rule_cleartext_allowed" -> Strings.dex_rule_cleartext_allowed
        "dex_rule_cleartext_urls" -> Strings.dex_rule_cleartext_urls
        "dex_rule_webview_js" -> Strings.dex_rule_webview_js
        "dex_rule_dynamic_loading" -> Strings.dex_rule_dynamic_loading
        "dex_rule_reflection" -> Strings.dex_rule_reflection
        "dex_rule_weak_crypto" -> Strings.dex_rule_weak_crypto
        "dex_rule_sensitive_api" -> Strings.dex_rule_sensitive_api
        "dex_rule_sql_raw" -> Strings.dex_rule_sql_raw
        "dex_rule_external_storage" -> Strings.dex_rule_external_storage
        "dex_rule_network" -> Strings.dex_rule_network
        "dex_rule_anti_analysis" -> Strings.dex_rule_anti_analysis
        "dex_rule_native_libs" -> Strings.dex_rule_native_libs
        else -> 0
    }

    /** The one word label of a severity. */
    fun severityRes(severity: ApkSeverity): Int = when (severity) {
        ApkSeverity.INFO -> Strings.dex_severity_info
        ApkSeverity.LOW -> Strings.dex_severity_low
        ApkSeverity.MEDIUM -> Strings.dex_severity_medium
        ApkSeverity.HIGH -> Strings.dex_severity_high
    }
}
