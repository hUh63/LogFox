package com.f0x1d.logfox.dex

/**
 * One "who references this" answer of the dex index.
 *
 * [api] is `"owner#name"` for a method or field reference (`java.lang.Class#forName`) and a bare
 * type name (`dalvik.system.DexClassLoader`) for a type reference - a class loaded through
 * `new-instance` / `const-class` never names a member, so it gets its own key shape.
 */
data class DexApiMatch(
    val api: String,
    val callers: List<String>,
)
