package com.f0x1d.logfox.dex

/**
 * The 112 byte header of a dex file (versions 035 .. 040), as far as this parser cares.
 *
 * `link_*`, `data_*` and the map list are dropped on purpose: nothing in this package needs
 * them, and keeping only the tables that are actually read makes it obvious which offsets were
 * validated ([DexFileParser.parseHeader] checks every `*_off`/`*_size` pair against the file
 * size before any of them is followed).
 */
data class DexHeader(
    val magic: String,
    val version: String,
    val checksum: Int,
    val fileSize: Int,
    val headerSize: Int,
    val mapOff: Int,
    val stringIdsSize: Int,
    val stringIdsOff: Int,
    val typeIdsSize: Int,
    val typeIdsOff: Int,
    val protoIdsSize: Int,
    val protoIdsOff: Int,
    val fieldIdsSize: Int,
    val fieldIdsOff: Int,
    val methodIdsSize: Int,
    val methodIdsOff: Int,
    val classDefsSize: Int,
    val classDefsOff: Int,
)

/**
 * One `class_def_item`: everything the listing needs, and the offset the members are read from
 * when somebody actually opens the class.
 *
 * The members are deliberately *not* kept here. A 40 000 class APK would hold a few hundred
 * thousand method names in memory for a screen that shows them one class at a time; the class
 * row stores [classDataOff] instead and [DexApkIndex.classMembers] re-reads that one class from
 * the APK on demand.
 */
data class DexClassInfo(
    /** `Ljava/lang/String;` turned into `java.lang.String`. */
    val javaName: String,
    /** The `classes*.dex` entry the class was defined in. */
    val dexName: String,
    val accessFlags: Int,
    val superclass: String?,
    val sourceFile: String?,
    val methodCount: Int,
    val fieldCount: Int,
    /** Offset of the `class_data_item` inside [dexName]; 0 when the class has no members. */
    val classDataOff: Int,
)

/** One method of a class, read on demand ([DexApkIndex.classMembers]). */
data class DexMethodInfo(
    val name: String,
    val owner: String,
    /** `(int, java.lang.String) -> void`. */
    val signature: String,
    val accessFlags: Int,
    val codeOff: Int,
)

/** One field of a class, read on demand ([DexApkIndex.classMembers]). */
data class DexFieldInfo(
    val name: String,
    val owner: String,
    val type: String,
    val accessFlags: Int,
)

/** The members of one class, as shown in the detail dialog. */
data class DexClassMembers(
    val methods: List<DexMethodInfo>,
    val fields: List<DexFieldInfo>,
    val truncated: Boolean,
)

/** What one dex entry contributed to the index. */
data class DexScan(
    val dexName: String,
    val header: DexHeader,
    val classes: List<DexClassInfo>,
    /** `"owner#name"` (or a bare type name) -> the classes that reference it. */
    val apiRefs: Map<String, List<String>>,
    val methodCount: Int,
    val fieldCount: Int,
    val stringCount: Int,
    val truncated: Boolean,
    val notes: List<String>,
)

/** The merged result of every `classes*.dex` entry of one APK. */
data class DexApkScan(
    val dexNames: List<String>,
    val dexBytes: Int,
    val classes: List<DexClassInfo>,
    val apiRefs: Map<String, List<String>>,
    val methodCount: Int,
    val fieldCount: Int,
    val stringCount: Int,
    val nativeLibs: List<String>,
    val notes: List<String>,
    val truncated: Boolean,
)

/**
 * The index of one APK as [DexApkIndex] caches it: what the class / string / API tabs and the
 * MCP tools answer from without re-parsing the file.
 *
 * [cacheKey] is path + size + mtime, so replacing the installed APK (an update) invalidates the
 * entry instead of answering from a stale index - the same trick the package manager uses for
 * its own caches.
 */
data class DexApkSnapshot(
    val cacheKey: String,
    val apkPath: String,
    val apkSize: Long,
    val apkModifiedMs: Long,
    val dexNames: List<String>,
    val dexBytes: Int,
    val classes: List<DexClassInfo>,
    val apiRefs: Map<String, List<String>>,
    val methodCount: Int,
    val fieldCount: Int,
    val stringCount: Int,
    val nativeLibs: List<String>,
    val notes: List<String>,
    val truncated: Boolean,
    val elapsedMs: Long,
) {

    val dexCount: Int get() = dexNames.size
}

/** Where a running scan is, for the progress line of the screen. */
data class DexScanProgress(
    val index: Int,
    val total: Int,
    val dexName: String,
    val bytesDone: Int,
)
