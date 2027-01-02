package com.f0x1d.logfox.dex

import kotlinx.coroutines.CancellationException
import java.io.File
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The parsed view of the APKs LogFox has looked at, cached by path + size + mtime.
 *
 * Why a cache: the browser re-renders on every keystroke and the MCP tools are polled in loops,
 * and parsing a 20 MB APK takes a second or two. Why only two entries: a snapshot holds every
 * class name, the API reference index and the header of each dex - a few MB - and the device
 * this runs on is a phone. Two entries cover the "open a package, peek at another, come back"
 * pattern without letting the cache grow with the number of installed apps.
 *
 * All the heavy calls are blocking and meant to be run on `Dispatchers.IO`/`Default` by the
 * caller; nothing here touches the main thread on its own.
 */
@Singleton
class DexApkIndex @Inject constructor() {

    private val lock = Any()

    private val snapshots = ArrayList<DexApkSnapshot>(CACHE_ENTRIES)

    /**
     * Returns the index of [apkFile], parsing it when it is not cached yet.
     *
     * [onProgress] is called from the parsing thread once per dex entry (and not at all when the
     * snapshot is already cached).
     *
     * Blocking: run it off the main thread.
     */
    fun snapshot(
        apkFile: File,
        limits: DexLimits = DexLimits.Default,
        onProgress: (DexScanProgress) -> Unit = {},
        isCancelled: () -> Boolean = { false },
    ): DexApkSnapshot {
        val key = cacheKey(apkFile)

        synchronized(lock) {
            for (cached in snapshots) {
                if (cached.cacheKey == key) return cached
            }
        }

        val started = System.currentTimeMillis()
        val scan = DexFileParser.forEachDex(apkFile, limits, onProgress, isCancelled = isCancelled)
        // A cancelled scan must never be cached as a complete snapshot.
        ensureIndexCancelled(isCancelled)
        val snapshot = DexApkSnapshot(
            cacheKey = key,
            apkPath = apkFile.absolutePath,
            apkSize = apkFile.length(),
            apkModifiedMs = apkFile.lastModified(),
            dexNames = scan.dexNames,
            dexBytes = scan.dexBytes,
            classes = scan.classes,
            apiRefs = scan.apiRefs,
            methodCount = scan.methodCount,
            fieldCount = scan.fieldCount,
            stringCount = scan.stringCount,
            nativeLibs = scan.nativeLibs,
            notes = scan.notes,
            truncated = scan.truncated,
            elapsedMs = System.currentTimeMillis() - started,
        )

        synchronized(lock) {
            snapshots.removeAll { cached -> cached.cacheKey == key }
            snapshots.add(0, snapshot)

            while (snapshots.size > CACHE_ENTRIES) snapshots.removeAt(snapshots.size - 1)
        }

        return snapshot
    }

    /** Drops the cached index of one APK. */
    fun forget(apkFile: File) {
        val key = cacheKey(apkFile)

        synchronized(lock) {
            snapshots.removeAll { cached -> cached.cacheKey == key }
        }
    }

    private fun cacheKey(apkFile: File): String =
        apkFile.absolutePath + "|" + apkFile.length() + "|" + apkFile.lastModified()

    /**
     * Reads the members of one class: the dex entry is read again and one `class_data_item` is
     * walked. Blocking, run it off the main thread.
     */
    fun classMembers(
        snapshot: DexApkSnapshot,
        dexName: String,
        classDataOff: Int,
        limits: DexLimits = DexLimits.Default,
        isCancelled: () -> Boolean = { false },
    ): DexClassMembers {
        ensureIndexCancelled(isCancelled)
        if (classDataOff <= 0) {
            return DexClassMembers(methods = emptyList(), fields = emptyList(), truncated = false)
        }

        val bytes = DexFileParser.readDexEntry(File(snapshot.apkPath), dexName, limits, isCancelled)
            ?: return DexClassMembers(methods = emptyList(), fields = emptyList(), truncated = false)

        return try {
            DexFileParser.parseClassMembers(bytes, classDataOff, limits)
        } catch (error: DexFormatException) {
            DexClassMembers(methods = emptyList(), fields = emptyList(), truncated = true)
        } catch (cancellation: CancellationException) {
            throw cancellation
        }
    }

    /**
     * Searches the string tables of [apkFile] by a case-insensitive substring ([contains]) or
     * a regular expression ([regex]). The native parser does the walk and the matching; when
     * the Rust regex engine cannot evaluate the pattern, [regexFallback] runs over
     * [DexFileParser.forEachString] instead.
     *
     * One string is decoded at a time and the walk stops at [limit] hits, so the cost does not
     * depend on how many strings the APK holds - only on how long its tables are. Blocking,
     * run it off the main thread.
     */
    fun searchStrings(
        apkFile: File,
        limit: Int,
        maxLength: Int,
        contains: String? = null,
        regex: String? = null,
        regexFallback: ((String) -> Boolean)? = null,
        limits: DexLimits = DexLimits.Default,
        isCancelled: () -> Boolean = { false },
    ): DexStringSearchResult {
        val cappedLimit = limit.coerceIn(1, MAX_RESULTS)
        val cappedLength = maxLength.coerceIn(8, limits.maxStringChars)
        val matches = ArrayList<DexStringMatch>()
        val notes = BoundedNotes()

        var decoded = 0
        var truncated = false
        val regexMode = regex != null
        val query = regex ?: contains.orEmpty()

        val readNotes = DexFileParser.forEachDexBytes(apkFile, limits, isCancelled = isCancelled) { name, bytes ->
            ensureIndexCancelled(isCancelled)
            if (matches.size >= cappedLimit || decoded >= limits.maxStringsDecoded) {
                truncated = true
                return@forEachDexBytes
            }

            val remaining = limits.maxStringsDecoded - decoded
            var left = cappedLimit - matches.size

            try {
                val scan = DexFileParser.searchStrings(
                    bytes = bytes,
                    query = query,
                    regex = regexMode,
                    maxResults = left,
                    maxLength = cappedLength,
                    maxStrings = remaining,
                    limits = limits,
                )

                if (!scan.fallback) {
                    decoded += scan.decoded

                    for (match in scan.matches) {
                        matches.add(DexStringMatch(value = match.value, dexName = name, index = match.index))
                    }

                    return@forEachDexBytes
                }

                // The Rust regex engine could not evaluate the pattern: run the Kotlin matcher
                // over the same strings
                val accept = regexFallback ?: { _: String -> false }

                decoded += DexFileParser.forEachString(
                    bytes = bytes,
                    limits = limits,
                    maxStrings = remaining,
                    isCancelled = isCancelled,
                    visit = { index, value ->
                        if (left <= 0) {
                            false
                        } else if (accept(value)) {
                            matches.add(DexStringMatch(value = value.take(cappedLength), dexName = name, index = index))

                            left -= 1

                            left > 0
                        } else {
                            true
                        }
                    },
                )
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Exception) {
                notes.add("$name: ${error.message ?: error.javaClass.simpleName}")
            }
        }

        notes.addAll(readNotes)

        return DexStringSearchResult(
            matches = matches,
            decoded = decoded,
            truncated = truncated || decoded >= limits.maxStringsDecoded,
            notes = notes.toList(),
        )
    }

    /**
     * Looks for a fixed set of lowercase needles in the string tables of [apkFile].
     *
     * This is the cheap half of the SuperAnalysis rules: a keyword such as `aes/ecb` or `frida`
     * is evidence that the code path exists, without anybody having to decompile anything. The
     * per-dex scan runs in Rust. Blocking, run it off the main thread.
     */
    fun scanStrings(
        apkFile: File,
        needles: List<String>,
        limits: DexLimits = DexLimits.Default,
        isCancelled: () -> Boolean = { false },
    ): DexStringScan {
        // DexNeedleSet semantics: skip empty needles and needles whose first char is not ASCII,
        // exact duplicates are kept once
        val usable = needles
            .filter { needle -> needle.isNotEmpty() && needle[0].code < 128 }
            .distinct()

        if (usable.isEmpty()) {
            return DexStringScan(hits = emptyList(), decoded = 0, truncated = false, notes = emptyList())
        }

        val needleArray = usable.toTypedArray()
        val counts = HashMap<String, Int>(64)
        val examples = HashMap<String, String>(64)
        val sources = HashMap<String, String>(64)
        val notes = BoundedNotes()

        var decoded = 0
        var truncated = false

        val readNotes = DexFileParser.forEachDexBytes(apkFile, limits, isCancelled = isCancelled) { name, bytes ->
            ensureIndexCancelled(isCancelled)
            if (decoded >= limits.maxStringsDecoded) {
                truncated = true
                return@forEachDexBytes
            }

            val remaining = limits.maxStringsDecoded - decoded

            try {
                val scan = DexFileParser.scanStrings(bytes, needleArray, remaining, limits)

                decoded += scan.decoded

                for (hit in scan.hits) {
                    counts[hit.needle] = (counts[hit.needle] ?: 0) + hit.count

                    if (!examples.containsKey(hit.needle)) {
                        examples[hit.needle] = hit.example
                        sources[hit.needle] = name
                    }
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Exception) {
                notes.add("$name: ${error.message ?: error.javaClass.simpleName}")
            }
        }

        notes.addAll(readNotes)

        val hits = ArrayList<DexStringHit>(counts.size)

        for ((needle, count) in counts) {
            hits.add(
                DexStringHit(
                    needle = needle,
                    count = count,
                    example = examples[needle].orEmpty(),
                    dexName = sources[needle].orEmpty(),
                ),
            )
        }

        hits.sortBy { hit -> hit.needle }

        return DexStringScan(
            hits = hits,
            decoded = decoded,
            truncated = truncated || decoded >= limits.maxStringsDecoded,
            notes = notes.toList(),
        )
    }

    /**
     * Every reference in [snapshot] that matches [query]: `owner`, `owner#name`, or a glob such
     * as `*Socket*`. Pure in-memory work on the cached index.
     */
    fun apiMatches(
        snapshot: DexApkSnapshot,
        query: String,
        limit: Int,
        isCancelled: () -> Boolean = { false },
    ): List<DexApiMatch> {
        val trimmed = query.trim()
        ensureIndexCancelled(isCancelled)

        if (trimmed.isEmpty()) return emptyList()

        val capped = limit.coerceIn(1, MAX_RESULTS)
        val result = ArrayList<DexApiMatch>()

        if (!DexWildcard.hasWildcard(trimmed)) {
            snapshot.apiRefs[trimmed]?.let { callers -> result.add(DexApiMatch(api = trimmed, callers = callers)) }

            if (!trimmed.contains('#')) {
                val prefix = "$trimmed#"

                for ((index, entry) in snapshot.apiRefs.entries.withIndex()) {
                    if ((index and 0x3FF) == 0) ensureIndexCancelled(isCancelled)
                    if (result.size >= capped) break
                    val (key, callers) = entry
                    if (key.startsWith(prefix)) result.add(DexApiMatch(api = key, callers = callers))
                }
            }

            return result.take(capped)
        }

        for ((index, entry) in snapshot.apiRefs.entries.withIndex()) {
            if ((index and 0x3FF) == 0) ensureIndexCancelled(isCancelled)
            if (result.size >= capped) break
            val (key, callers) = entry
            if (DexWildcard.matches(trimmed, key)) result.add(DexApiMatch(api = key, callers = callers))
        }

        return result
    }

    /**
     * The classes that reference one API: exact `owner#name`, or every member of a type when
     * only the owner is given (`dalvik.system.DexClassLoader`).
     */
    fun apiCallers(
        snapshot: DexApkSnapshot,
        api: String,
        isCancelled: () -> Boolean = { false },
    ): List<String> {
        snapshot.apiRefs[api]?.let { callers -> return callers }

        if (api.contains('#')) return emptyList()

        val prefix = "$api#"
        val result = ArrayList<String>()

        for ((index, entry) in snapshot.apiRefs.entries.withIndex()) {
            if ((index and 0x3FF) == 0) ensureIndexCancelled(isCancelled)
            val (key, callers) = entry
            if (key.startsWith(prefix)) result.addAll(callers)
        }

        return result
    }

    private companion object {
        /** Snapshots kept at once - see the class comment. */
        const val CACHE_ENTRIES = 2

        /** Upper bound of the rows a search may ask for. */
        const val MAX_RESULTS = 500

        /** Characters of an example string kept in a keyword hit. */
        const val EXAMPLE_LENGTH = 160
    }
}

/** Cancellation check shared by the index's blocking scans. */
private fun ensureIndexCancelled(isCancelled: () -> Boolean) {
    if (Thread.currentThread().isInterrupted || isCancelled()) {
        throw CancellationException("DEX index scan cancelled")
    }
}
