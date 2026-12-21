package com.f0x1d.logfox.feature.dataviewer.api.model

/**
 * One entry of a SharedPreferences xml file, [type] is the xml tag it was stored in
 * (`string`, `int`, `long`, `float`, `boolean`, `set` or `null`).
 */
data class PreferenceEntry(
    val key: String,
    val value: String,
    val type: String,
)
