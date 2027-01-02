package com.f0x1d.logfox.dex

import com.f0x1d.logfox.nativebridge.LogFoxNative
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.CancellationException
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.Adler32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

/**
 * A dex reader. The format work - header validation, MUTF-8 strings, tables, class_defs, the
 * code_item instruction walk and the string-table scans - runs in Rust (`dex` module of
 * `liblogfox_native.so`). This object only iterates the zip entries of an APK, feeds one dex at
 * a time to the native parser and maps the JSON result to the model.
 *
 * Why not an existing library (dexlib2, jadx, ASM, CFR): LogFox ships as a single small APK and
 * those are either megabytes of bytecode or a decompiler - neither is needed to answer "which
 * classes are in this APK, what do they call, which strings do they hold". The whole format
 * surface used here is: header -> string_ids -> type_ids -> proto_ids -> field_ids -> method_ids
 * -> class_defs -> class_data_item -> code_item instruction walk.
 *
 * Everything is bounded by [DexLimits]: a dex header is written by whoever built the APK, so
 * `class_defs_size = 0xFFFFFFFF` is a legal value to read and an impossible one to allocate.
 * When a cap is hit the result is flagged `truncated`, never silently shortened.
 *
 * Reading of the actual strings is MUTF-8, not `String(bytes, ISO_8859_1)`: the latter reads one
 * byte per char, which turns every Chinese or emoji string into mojibake that no keyword can
 * ever match.
 */
object DexFileParser {

    /** Size of the fixed header, and the smallest buffer that can hold a complete dex. */
    const val HEADER_SIZE: Int = 0x70

    /** The adler32 checksum covers everything after the magic and the 20 byte signature. */
    private const val CHECKSUM_COVERED_FROM = 12

    private const val ENDIAN_CONSTANT = 0x12345678
    private const val REVERSE_ENDIAN_CONSTANT = 0x78563412
    private const val NO_INDEX = -1

    /** Zip entries inspected before the loop stops (a zip bomb has millions of them). */
    private const val MAX_ZIP_ENTRIES = 200_000

    /** `dex\n` */
    private val DEX_MAGIC = byteArrayOf(0x64, 0x65, 0x78, 0x0A)

    private val DEX_ENTRY_NAME = Regex("^classes[0-9]*\\.dex$")

    // ---------------------------------------------------------------------------------------
    // native result models
    // ---------------------------------------------------------------------------------------

    /** One keyword that matched in the string table of a single dex. */
    class StringHit(val needle: String, val count: Int, val example: String)

    /** The string-table scan of one dex. */
    class StringTableScan(val decoded: Int, val hits: List<StringHit>)

    /** One string of one dex that matched a search. */
    class StringMatch(val value: String, val index: Int)

    /**
     * The string search of one dex. [fallback] is true when the Rust regex engine could not
     * evaluate the pattern (an unsupported construct or the work budget): the caller then runs
     * its Kotlin matcher over [forEachString].
     */
    class SearchTableScan(val decoded: Int, val matches: List<StringMatch>, val fallback: Boolean)

    // ---------------------------------------------------------------------------------------
    // header
    // ---------------------------------------------------------------------------------------

    /**
     * Reads and validates the 112 byte header.
     *
     * Rejected here, before any table offset is followed: a magic that is not `dex\n`, a
     * version outside 035..040 (041 is the container format, whose header is not this one), a
     * big-endian dex (nothing produces one, and every read below assumes little-endian), a
     * `header_size` smaller than the header itself, and any `*_size`/`*_off` pair that does not
     * fit inside the bytes that were read.
     */
    fun parseHeader(bytes: ByteArray): DexHeader {
        if (bytes.size < HEADER_SIZE) {
            throw DexFormatException("only ${bytes.size} bytes, a dex header needs $HEADER_SIZE")
        }

        for (index in DEX_MAGIC.indices) {
            if (bytes[index] != DEX_MAGIC[index]) throw DexFormatException("not a dex file (bad magic)")
        }

        if (bytes[7].toInt() != 0) throw DexFormatException("bad magic terminator")

        val version = String(bytes, 4, 3, Charsets.US_ASCII)
        val versionNumber = version.toIntOrNull() ?: throw DexFormatException("bad version '$version'")

        if (versionNumber < 35 || versionNumber > 40) {
            throw DexFormatException("unsupported dex version '$version'")
        }

        val endianTag = readInt(bytes, 0x28)

        if (endianTag == REVERSE_ENDIAN_CONSTANT) throw DexFormatException("big endian dex is not supported")
        if (endianTag != ENDIAN_CONSTANT) {
            throw DexFormatException("bad endian tag 0x${Integer.toHexString(endianTag)}")
        }

        val headerSize = readInt(bytes, 0x24)

        if (headerSize < HEADER_SIZE) throw DexFormatException("header_size $headerSize < $HEADER_SIZE")

        val fileSize = readInt(bytes, 0x20)

        if (fileSize < HEADER_SIZE) throw DexFormatException("file_size $fileSize < $HEADER_SIZE")

        val header = DexHeader(
            magic = String(bytes, 0, 8, Charsets.US_ASCII),
            version = version,
            checksum = readInt(bytes, 0x08),
            fileSize = fileSize,
            headerSize = headerSize,
            mapOff = readInt(bytes, 0x34),
            stringIdsSize = readInt(bytes, 0x38),
            stringIdsOff = readInt(bytes, 0x3C),
            typeIdsSize = readInt(bytes, 0x40),
            typeIdsOff = readInt(bytes, 0x44),
            protoIdsSize = readInt(bytes, 0x48),
            protoIdsOff = readInt(bytes, 0x4C),
            fieldIdsSize = readInt(bytes, 0x50),
            fieldIdsOff = readInt(bytes, 0x54),
            methodIdsSize = readInt(bytes, 0x58),
            methodIdsOff = readInt(bytes, 0x5C),
            classDefsSize = readInt(bytes, 0x60),
            classDefsOff = readInt(bytes, 0x64),
        )

        checkTable("string_ids", header.stringIdsSize, 4, header.stringIdsOff, bytes.size)
        checkTable("type_ids", header.typeIdsSize, 4, header.typeIdsOff, bytes.size)
        checkTable("proto_ids", header.protoIdsSize, 12, header.protoIdsOff, bytes.size)
        checkTable("field_ids", header.fieldIdsSize, 8, header.fieldIdsOff, bytes.size)
        checkTable("method_ids", header.methodIdsSize, 8, header.methodIdsOff, bytes.size)
        checkTable("class_defs", header.classDefsSize, 32, header.classDefsOff, bytes.size)

        return header
    }

    /**
     * Adds up the adler32 checksum the header stores and compares it with the file.
     *
     * Optional on purpose: a single byte patched into a dex (which is what most repackaged apps
     * look like) leaves the checksum stale while the tables are perfectly readable, so a
     * mismatch is a note on the result, never a reason to refuse the file.
     */
    fun hasValidChecksum(bytes: ByteArray): Boolean {
        if (bytes.size < HEADER_SIZE) return false

        val fileSize = readInt(bytes, 0x20)
        val end = if (fileSize in HEADER_SIZE..bytes.size) fileSize else bytes.size

        val adler = Adler32()
        adler.update(bytes, CHECKSUM_COVERED_FROM, end - CHECKSUM_COVERED_FROM)

        return adler.value.toInt() == readInt(bytes, 0x08)
    }

    // ---------------------------------------------------------------------------------------
    // one dex
    // ---------------------------------------------------------------------------------------

    /**
     * Parses one dex entry: every class definition (names, flags, counts) plus the API
     * references of every method body.
     *
     * @throws DexFormatException when the header does not validate; a broken class inside an
     *   otherwise valid dex only costs that class and lands in `notes`.
     */
    fun parse(
        bytes: ByteArray,
        dexName: String,
        limits: DexLimits = DexLimits.Default,
        verifyChecksum: Boolean = false,
        isCancelled: () -> Boolean = { false },
    ): DexScan {
        ensureNotCancelled(isCancelled)

        val json = LogFoxNative.dexParse(bytes, dexName, limits.toArray(), verifyChecksum)
            ?: throw DexFormatException("the native dex parser is not available")

        val root = decodeRoot(json, "dex")

        val scan = root.getAsJsonObject("scan") ?: throw DexFormatException("unreadable dex parse result")

        val notes = ArrayList<String>()
        scan.getAsJsonArray("notes")?.forEach { element -> notes.add(element.asString) }

        val classes = ArrayList<DexClassInfo>()
        scan.getAsJsonArray("classes")?.forEach { element ->
            val item = element.asJsonObject

            classes.add(
                DexClassInfo(
                    javaName = item.stringOrNull("javaName").orEmpty(),
                    dexName = item.stringOrNull("dexName") ?: dexName,
                    accessFlags = item.intOrZero("accessFlags"),
                    superclass = item.stringOrNull("superclass"),
                    sourceFile = item.stringOrNull("sourceFile"),
                    methodCount = item.intOrZero("methodCount"),
                    fieldCount = item.intOrZero("fieldCount"),
                    classDataOff = item.intOrZero("classDataOff"),
                ),
            )
        }

        val apiRefs = HashMap<String, List<String>>()
        scan.getAsJsonObject("apiRefs")?.entrySet()?.forEach { (key, value) ->
            apiRefs[key] = value.asJsonArray.map { caller -> caller.asString }
        }

        val result = DexScan(
            dexName = scan.stringOrNull("dexName") ?: dexName,
            header = headerFromJson(scan.getAsJsonObject("header")),
            classes = classes,
            apiRefs = apiRefs,
            methodCount = scan.intOrZero("methodCount"),
            fieldCount = scan.intOrZero("fieldCount"),
            stringCount = scan.intOrZero("stringCount"),
            truncated = scan.boolOrFalse("truncated"),
            notes = notes,
        )

        ensureNotCancelled(isCancelled)

        return result
    }

    /**
     * Reads the members of one class from its `class_data_item`.
     *
     * This is the price of not keeping the members of 40 000 classes in memory: opening a class
     * re-reads its dex entry and walks one class_data_item, which is a few microseconds for a
     * class of a few dozen methods.
     *
     * @throws DexFormatException when the offset or the class_data_item is not readable
     */
    fun parseClassMembers(bytes: ByteArray, classDataOff: Int, limits: DexLimits = DexLimits.Default): DexClassMembers {
        val json = LogFoxNative.dexParseClassMembers(bytes, classDataOff, limits.toArray())
            ?: throw DexFormatException("the native dex parser is not available")

        val root = decodeRoot(json, "dex class members")
        val members = root.getAsJsonObject("members") ?: throw DexFormatException("unreadable dex class members result")

        val methods = ArrayList<DexMethodInfo>()
        val fields = ArrayList<DexFieldInfo>()

        members.getAsJsonArray("methods")?.forEach { element ->
            val item = element.asJsonObject

            methods.add(
                DexMethodInfo(
                    name = item.stringOrNull("name").orEmpty(),
                    owner = item.stringOrNull("owner").orEmpty(),
                    signature = item.stringOrNull("signature").orEmpty(),
                    accessFlags = item.intOrZero("accessFlags"),
                    codeOff = item.intOrZero("codeOff"),
                ),
            )
        }

        members.getAsJsonArray("fields")?.forEach { element ->
            val item = element.asJsonObject

            fields.add(
                DexFieldInfo(
                    name = item.stringOrNull("name").orEmpty(),
                    owner = item.stringOrNull("owner").orEmpty(),
                    type = item.stringOrNull("type").orEmpty(),
                    accessFlags = item.intOrZero("accessFlags"),
                ),
            )
        }

        return DexClassMembers(
            methods = methods,
            fields = fields,
            truncated = members.boolOrFalse("truncated"),
        )
    }

    /** Scans the string table of one dex for the fixed keyword needles (in Rust). */
    fun scanStrings(
        bytes: ByteArray,
        needles: Array<String>,
        maxStrings: Int = Int.MAX_VALUE,
        limits: DexLimits = DexLimits.Default,
    ): StringTableScan {
        val json = LogFoxNative.dexScanStrings(bytes, needles, maxStrings, limits.toArray())
            ?: throw DexFormatException("the native dex parser is not available")

        val root = decodeRoot(json, "dex string scan")

        val hits = ArrayList<StringHit>()
        root.getAsJsonArray("hits")?.forEach { element ->
            val item = element.asJsonObject

            hits.add(
                StringHit(
                    needle = item.stringOrNull("needle").orEmpty(),
                    count = item.intOrZero("count"),
                    example = item.stringOrNull("example").orEmpty(),
                ),
            )
        }

        return StringTableScan(decoded = root.intOrZero("decoded"), hits = hits)
    }

    /**
     * Searches the string table of one dex by case-insensitive substring or regular expression
     * (in Rust). [SearchTableScan.fallback] asks the caller to run the Kotlin matcher instead.
     */
    fun searchStrings(
        bytes: ByteArray,
        query: String,
        regex: Boolean,
        maxResults: Int,
        maxLength: Int,
        maxStrings: Int = Int.MAX_VALUE,
        ignoreCase: Boolean = true,
        limits: DexLimits = DexLimits.Default,
    ): SearchTableScan {
        val json = LogFoxNative.dexSearchStrings(
            bytes,
            query,
            regex,
            ignoreCase,
            maxResults,
            maxLength,
            maxStrings,
            limits.toArray(),
        ) ?: throw DexFormatException("the native dex parser is not available")

        val root = try {
            JsonParser.parseString(json).asJsonObject
        } catch (error: RuntimeException) {
            throw DexFormatException("unreadable dex string search result")
        }

        if (root.boolOrFalse("fallback")) return SearchTableScan(0, emptyList(), fallback = true)

        if (!root.boolOrFalse("ok")) {
            throw DexFormatException(root.stringOrNull("error") ?: "dex string search failed")
        }

        val matches = ArrayList<StringMatch>()
        root.getAsJsonArray("matches")?.forEach { element ->
            val item = element.asJsonObject

            matches.add(
                StringMatch(
                    value = item.stringOrNull("value").orEmpty(),
                    index = item.intOrZero("index"),
                ),
            )
        }

        return SearchTableScan(decoded = root.intOrZero("decoded"), matches = matches, fallback = false)
    }

    // ---------------------------------------------------------------------------------------
    // string table fallback (regex patterns the Rust engine cannot express)
    // ---------------------------------------------------------------------------------------

    /**
     * Walks the `string_ids` table of one dex, decoding one string at a time in Kotlin. Used
     * only as the fallback for a regular expression the Rust engine rejected; the native scan
     * handles the ordinary path.
     *
     * @param maxStrings how many strings of this dex may be decoded (a caller that already
     *   decoded some passes what is left of its budget)
     * @param visit return false to stop the walk
     * @return how many strings were decoded
     */
    fun forEachString(
        bytes: ByteArray,
        limits: DexLimits,
        maxStrings: Int = limits.maxStringsDecoded,
        isCancelled: () -> Boolean = { false },
        visit: (index: Int, value: String) -> Boolean,
    ): Int {
        ensureNotCancelled(isCancelled)

        val header = parseHeader(bytes)
        val count = minOf(header.stringIdsSize, limits.maxStringsPerDex, maxStrings)

        if (count <= 0) return 0

        var decoded = 0

        for (index in 0 until count) {
            if ((index and 0xFF) == 0) ensureNotCancelled(isCancelled)

            val value = stringAt(bytes, header, limits, index) ?: continue

            decoded += 1

            if (!visit(index, value)) break
        }

        return decoded
    }

    private fun stringAt(bytes: ByteArray, header: DexHeader, limits: DexLimits, index: Int): String? {
        if (index < 0 || index >= header.stringIdsSize) return null
        if (index >= limits.maxStringsPerDex) return null

        val dataOff = try {
            readInt(bytes, header.stringIdsOff + index * 4)
        } catch (error: DexFormatException) {
            return null
        }

        if (dataOff <= 0 || dataOff >= bytes.size) return null

        return try {
            val reader = DexReader(bytes)

            reader.seek(dataOff)
            reader.uleb128()
            reader.mutf8String(limits.maxStringChars)
        } catch (error: DexFormatException) {
            null
        }
    }

    // ---------------------------------------------------------------------------------------
    // whole APK
    // ---------------------------------------------------------------------------------------

    /**
     * Reads one `classes*.dex` entry from an APK, inside the byte budget.
     *
     * This is what makes the lazy parts of the index possible: opening one class
     * ([parseClassMembers]) or walking the string table again costs one bounded read of one
     * entry instead of a full re-parse of every dex.
     *
     * @return the bytes, or null when the entry is missing, larger than the budget or unreadable
     */
    fun readDexEntry(
        apkFile: File,
        dexName: String,
        limits: DexLimits = DexLimits.Default,
        isCancelled: () -> Boolean = { false },
    ): ByteArray? {
        if (!apkFile.isFile) return null

        val limit = minOf(limits.maxBytesPerDex, limits.maxTotalBytes)

        return try {
            ZipFile(apkFile).use { zip ->
                val entry = zip.getEntry(dexName) ?: return null

                if (entry.size > 0 && entry.size > limit) return null

                val bytes = readEntry(zip, entry, limit, isCancelled)

                if (bytes.size < HEADER_SIZE) null else bytes
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Exception) {
            null
        }
    }

    /**
     * Hands the bytes of every `classes*.dex` entry to [visit], inside the byte budget.
     *
     * Entries are read in natural order (`classes.dex`, `classes2.dex`, ... `classes10.dex` -
     * a plain string sort would put `classes10.dex` before `classes2.dex`), one at a time and
     * released before the next is read, so the peak heap is one dex and not the whole APK. A
     * dex that cannot be read, is bigger than the remaining budget or is not a dex at all is
     * noted and skipped: a malformed entry must not end the scan.
     *
     * @return the notes collected while reading (unreadable entries, budget exhausted, ...)
     */
    fun forEachDexBytes(
        apkFile: File,
        limits: DexLimits = DexLimits.Default,
        onProgress: (DexScanProgress) -> Unit = {},
        isCancelled: () -> Boolean = { false },
        visit: (name: String, bytes: ByteArray) -> Unit,
    ): List<String> {
        val notes = BoundedNotes()
        ensureNotCancelled(isCancelled)

        if (!apkFile.isFile) {
            notes.add("APK not found: ${apkFile.absolutePath}")
            return notes.toList()
        }

        try {
            ZipFile(apkFile).use { zip ->
                val entries = dexEntries(zip, isCancelled)

                if (entries.size > limits.maxDexFiles) {
                    notes.add("${entries.size} dex entries, reading the first ${limits.maxDexFiles}")
                }

                var totalBytes = 0

                for ((position, entry) in entries.withIndex()) {
                    ensureNotCancelled(isCancelled)
                    if (position >= limits.maxDexFiles) break

                    val name = entry.name
                    val budget = limits.maxTotalBytes - totalBytes

                    if (budget <= 0) {
                        notes.add("dex budget of ${limits.maxTotalBytes} bytes reached before $name")
                        break
                    }

                    val limit = minOf(budget, limits.maxBytesPerDex)
                    val declared = entry.size

                    if (declared > 0 && declared > limit) {
                        notes.add("$name is $declared bytes, more than the $limit byte budget: skipped")
                        continue
                    }

                    val bytes = try {
                        readEntry(zip, entry, limit, isCancelled)
                    } catch (cancellation: CancellationException) {
                        throw cancellation
                    } catch (error: Exception) {
                        notes.add("$name: ${error.javaClass.simpleName}: ${error.message}")
                        continue
                    }

                    if (bytes.size < HEADER_SIZE) {
                        notes.add("$name holds only ${bytes.size} bytes: skipped")
                        continue
                    }

                    totalBytes += bytes.size

                    onProgress(
                        DexScanProgress(
                            index = position,
                            total = entries.size,
                            dexName = name,
                            bytesDone = totalBytes,
                        ),
                    )

                    visit(name, bytes)
                }
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Exception) {
            notes.add("cannot read ${apkFile.name}: ${error.javaClass.simpleName}: ${error.message}")
        }

        return notes.toList()
    }

    /** Parses every dex entry of [apkFile] and merges the results into one index. */
    fun forEachDex(
        apkFile: File,
        limits: DexLimits = DexLimits.Default,
        onProgress: (DexScanProgress) -> Unit = {},
        onDex: (DexScan) -> Unit = {},
        isCancelled: () -> Boolean = { false },
    ): DexApkScan {
        val notes = BoundedNotes()
        val classes = ArrayList<DexClassInfo>()
        val apiRefs = HashMap<String, List<String>>()
        val dexNames = ArrayList<String>()

        var dexBytes = 0
        var methodCount = 0
        var fieldCount = 0
        var stringCount = 0
        var truncated = false

        val readNotes = forEachDexBytes(apkFile, limits, onProgress, isCancelled) { name, bytes ->
            ensureNotCancelled(isCancelled)
            dexBytes += bytes.size

            val scan = try {
                parse(bytes, name, limits, isCancelled = isCancelled)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Exception) {
                notes.add("$name: ${error.message ?: error.javaClass.simpleName}")
                null
            }

            if (scan == null) return@forEachDexBytes

            dexNames.add(name)
            methodCount += scan.methodCount
            fieldCount += scan.fieldCount
            stringCount += scan.stringCount

            if (scan.truncated) truncated = true

            notes.addAll(scan.notes)

            val room = limits.maxClasses - classes.size

            if (room <= 0) {
                truncated = true
            } else if (scan.classes.size > room) {
                classes.addAll(scan.classes.subList(0, room))
                truncated = true
            } else {
                classes.addAll(scan.classes)
            }

            for ((key, callers) in scan.apiRefs) {
                val existing = apiRefs[key]

                if (existing == null) {
                    if (apiRefs.size >= limits.maxApiKeys) {
                        truncated = true
                    } else {
                        apiRefs[key] = callers
                    }
                } else {
                    val merged = LinkedHashSet<String>(existing.size + callers.size)

                    merged.addAll(existing)
                    merged.addAll(callers)

                    apiRefs[key] = merged.toList()
                }
            }

            onDex(scan)
        }

        notes.addAll(readNotes)

        return DexApkScan(
            dexNames = dexNames,
            dexBytes = dexBytes,
            classes = classes,
            apiRefs = apiRefs,
            methodCount = methodCount,
            fieldCount = fieldCount,
            stringCount = stringCount,
            nativeLibs = nativeLibs(apkFile, isCancelled),
            notes = notes.toList(),
            truncated = truncated,
        )
    }

    /** Basenames of the native `*.so` entries under `lib/` in an APK. */
    fun nativeLibs(
        apkFile: File,
        isCancelled: () -> Boolean = { false },
    ): List<String> {
        val libraries = LinkedHashSet<String>()

        if (!apkFile.isFile) return emptyList()

        try {
            ZipFile(apkFile).use { zip ->
                val entries = zip.entries()
                var guard = 0

                while (entries.hasMoreElements() && guard < MAX_ZIP_ENTRIES) {
                    if ((guard and 0x3F) == 0) ensureNotCancelled(isCancelled)
                    guard += 1

                    val entry = entries.nextElement()

                    if (entry.isDirectory) continue

                    val name = entry.name

                    if (name.startsWith("lib/") && name.endsWith(".so")) {
                        libraries.add(name.substringAfterLast('/'))
                    }
                }
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Exception) {
            // an APK whose zip cannot be listed simply has no known native libraries
        }

        return libraries.toList()
    }

    /** The `classes*.dex` entries of a zip, in natural order. */
    private fun dexEntries(
        zip: ZipFile,
        isCancelled: () -> Boolean = { false },
    ): List<ZipEntry> {
        val entries = ArrayList<ZipEntry>()
        val iterator = zip.entries()
        var guard = 0

        while (iterator.hasMoreElements() && guard < MAX_ZIP_ENTRIES) {
            if ((guard and 0x3F) == 0) ensureNotCancelled(isCancelled)
            guard += 1

            val entry = iterator.nextElement()

            if (entry.isDirectory) continue
            if (!DEX_ENTRY_NAME.matches(entry.name)) continue

            entries.add(entry)
        }

        entries.sortBy { entry -> dexOrdinal(entry.name) }

        return entries
    }

    /** `classes.dex` -> 1, `classes2.dex` -> 2. */
    private fun dexOrdinal(name: String): Int =
        name.removePrefix("classes").removeSuffix(".dex").toIntOrNull() ?: 1

    /**
     * Reads at most [limit] bytes of one entry.
     *
     * Bounded by construction: the loop stops at [limit] whatever the entry claims, so a zip
     * bomb (a `classes.dex` that decompresses to 4 GB) costs 16 MB and a note instead of the
     * process.
     */
    private fun readEntry(
        zip: ZipFile,
        entry: ZipEntry,
        limit: Int,
        isCancelled: () -> Boolean = { false },
    ): ByteArray {
        val out = ByteArrayOutputStream(minOf(limit, 1 shl 16).coerceAtLeast(4096))

        zip.getInputStream(entry).use { input ->
            val buffer = ByteArray(64 * 1024)
            var total = 0

            while (total < limit) {
                ensureNotCancelled(isCancelled)
                val want = minOf(buffer.size, limit - total)
                val read = input.read(buffer, 0, want)

                if (read <= 0) break

                out.write(buffer, 0, read)

                total += read
            }
        }

        return out.toByteArray()
    }

    // ---------------------------------------------------------------------------------------
    // native JSON mapping
    // ---------------------------------------------------------------------------------------

    private fun headerFromJson(header: JsonObject?): DexHeader {
        if (header == null) throw DexFormatException("unreadable dex header in result")

        return DexHeader(
            magic = header.stringOrNull("magic").orEmpty(),
            version = header.stringOrNull("version").orEmpty(),
            checksum = header.intOrZero("checksum"),
            fileSize = header.intOrZero("fileSize"),
            headerSize = header.intOrZero("headerSize"),
            mapOff = header.intOrZero("mapOff"),
            stringIdsSize = header.intOrZero("stringIdsSize"),
            stringIdsOff = header.intOrZero("stringIdsOff"),
            typeIdsSize = header.intOrZero("typeIdsSize"),
            typeIdsOff = header.intOrZero("typeIdsOff"),
            protoIdsSize = header.intOrZero("protoIdsSize"),
            protoIdsOff = header.intOrZero("protoIdsOff"),
            fieldIdsSize = header.intOrZero("fieldIdsSize"),
            fieldIdsOff = header.intOrZero("fieldIdsOff"),
            methodIdsSize = header.intOrZero("methodIdsSize"),
            methodIdsOff = header.intOrZero("methodIdsOff"),
            classDefsSize = header.intOrZero("classDefsSize"),
            classDefsOff = header.intOrZero("classDefsOff"),
        )
    }

    private fun decodeRoot(json: String, what: String): JsonObject {
        val root = try {
            JsonParser.parseString(json).asJsonObject
        } catch (error: RuntimeException) {
            throw DexFormatException("unreadable $what result")
        }

        if (!root.boolOrFalse("ok")) {
            throw DexFormatException(root.stringOrNull("error") ?: "$what failed")
        }

        return root
    }

    private fun JsonObject.stringOrNull(name: String): String? {
        val value = get(name) ?: return null

        return if (value.isJsonNull) null else value.asString
    }

    private fun JsonObject.intOrZero(name: String): Int {
        val value = get(name) ?: return 0

        return if (value.isJsonNull) 0 else value.asInt
    }

    private fun JsonObject.boolOrFalse(name: String): Boolean {
        val value = get(name) ?: return false

        return !value.isJsonNull && value.asBoolean
    }

    // ---------------------------------------------------------------------------------------
    // raw reads
    // ---------------------------------------------------------------------------------------

    private fun readShort(bytes: ByteArray, off: Int): Int {
        if (off < 0 || off > bytes.size - 2) {
            throw DexFormatException("2 byte read at $off is outside the ${bytes.size} bytes")
        }

        return (bytes[off].toInt() and 0xFF) or ((bytes[off + 1].toInt() and 0xFF) shl 8)
    }

    private fun readInt(bytes: ByteArray, off: Int): Int {
        if (off < 0 || off > bytes.size - 4) {
            throw DexFormatException("4 byte read at $off is outside the ${bytes.size} bytes")
        }

        return (bytes[off].toInt() and 0xFF) or
            ((bytes[off + 1].toInt() and 0xFF) shl 8) or
            ((bytes[off + 2].toInt() and 0xFF) shl 16) or
            ((bytes[off + 3].toInt() and 0xFF) shl 24)
    }

    /** A table of [size] items of [itemSize] bytes must fit inside the buffer that was read. */
    private fun checkTable(name: String, size: Int, itemSize: Int, off: Int, bytesSize: Int) {
        if (size < 0) throw DexFormatException("$name size $size is negative")
        if (size == 0) return

        val end = off.toLong() + size.toLong() * itemSize.toLong()

        if (off < 0 || end > bytesSize.toLong()) {
            throw DexFormatException("$name ($size x $itemSize at $off) does not fit in $bytesSize bytes")
        }
    }
}

/** Aborts a blocking parser loop promptly when the caller cancelled it or interrupted the thread. */
private fun ensureNotCancelled(isCancelled: () -> Boolean) {
    if (Thread.currentThread().isInterrupted || isCancelled()) {
        throw CancellationException("DEX parsing cancelled")
    }
}

/**
 * Bounded parser diagnostic list. A damaged dex can produce one note per class or zip entry;
 * keeping them all (across up to 16 dex files in the cached [DexApkSnapshot]) used to retain
 * hundreds of thousands of strings in memory. Beyond [MAX_PARSER_NOTES] only a dropped counter
 * is kept, and every message is capped at [MAX_NOTE_CHARS].
 */
internal class BoundedNotes(private val maxNotes: Int = MAX_PARSER_NOTES) {

    private val items = ArrayList<String>(minOf(maxNotes, 16))
    private var dropped = 0L

    val size: Int get() = items.size

    fun add(message: String) {
        if (items.size >= maxNotes) {
            dropped += 1
            return
        }

        items.add(message.take(MAX_NOTE_CHARS))
    }

    fun addAll(messages: Iterable<String>) {
        for (message in messages) add(message)
    }

    fun toList(): List<String> =
        if (dropped == 0L) items.toList() else items + "$dropped more parser notes omitted"

    private companion object {
        const val MAX_PARSER_NOTES = 64
        const val MAX_NOTE_CHARS = 200
    }
}
