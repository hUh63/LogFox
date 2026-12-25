package com.f0x1d.logfox.dex

import kotlinx.coroutines.CancellationException
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.Adler32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

/**
 * A dex reader written from the format description, with no dependency on anything but the
 * Kotlin standard library.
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
 * Reading of the actual strings is MUTF-8 (see [DexReader.mutf8String]), not
 * `String(bytes, ISO_8859_1)`: the latter reads one byte per char, which turns every Chinese or
 * emoji string into mojibake that no keyword can ever match.
 */
object DexFileParser {

    /** Size of the fixed header, and the smallest buffer that can hold a complete dex. */
    const val HEADER_SIZE: Int = 0x70

    /** The adler32 checksum covers everything after the magic and the 20 byte signature. */
    private const val CHECKSUM_COVERED_FROM = 12

    private const val ENDIAN_CONSTANT = 0x12345678
    private const val REVERSE_ENDIAN_CONSTANT = 0x78563412
    private const val NO_INDEX = -1

    /** A `class_data_item` listing more entries than this is not a dex, it is garbage. */
    private const val MAX_CLASS_DATA_ENTRIES = 65_536

    /** Callers kept per reference: the index is an example list, not a call graph. */
    private const val MAX_CALLERS_PER_KEY = 32

    /** Zip entries inspected before the loop stops (a zip bomb has millions of them). */
    private const val MAX_ZIP_ENTRIES = 200_000

    /** Cap of the per-index resolution caches; they only make repeats cheap. */
    private const val INDEX_CACHE_ENTRIES = 20_000

    /** `dex\n` */
    private val DEX_MAGIC = byteArrayOf(0x64, 0x65, 0x78, 0x0A)

    private val DEX_ENTRY_NAME = Regex("^classes[0-9]*\\.dex$")

    /**
     * Instruction width in 16 bit code units, indexed by opcode.
     *
     * The walker has to step over every instruction of a method to find the ones that carry a
     * table index (invoke-*, sget/sput, iget/iput, const-class, new-instance, ...). A wrong
     * width does not crash anything: it desynchronises the walk, and from there every reference
     * of that method is read out of the middle of another instruction - a plausible looking but
     * completely invented API name. So the widths are spelled out rather than derived.
     *
     * Reserved opcodes keep the default of 1: stepping over one unit is the best available
     * guess, and the loop always advances by at least one unit.
     */
    private val INSN_WIDTHS: IntArray = IntArray(256) { 1 }.apply {
        // 2 code units
        this[0x02] = 2 // move/from16
        this[0x05] = 2 // move-wide/from16
        this[0x08] = 2 // move-object/from16
        this[0x13] = 2 // const/16
        this[0x15] = 2 // const/high16
        this[0x16] = 2 // const-wide/16
        this[0x19] = 2 // const-wide/high16
        this[0x1a] = 2 // const-string
        this[0x1c] = 2 // const-class
        this[0x1f] = 2 // check-cast
        this[0x20] = 2 // instance-of
        this[0x22] = 2 // new-instance
        this[0x23] = 2 // new-array
        this[0x29] = 2 // goto/16
        for (opcode in 0x32..0x3d) this[opcode] = 2 // if-test, if-testz
        for (opcode in 0x52..0x6d) this[opcode] = 2 // iget/iput, sget/sput
        for (opcode in 0xd0..0xe2) this[opcode] = 2 // binop/lit16, binop/lit8
        this[0xfe] = 2 // const-method-handle
        this[0xff] = 2 // const-method-type

        // 3 code units
        this[0x03] = 3 // move/16
        this[0x06] = 3 // move-wide/16
        this[0x09] = 3 // move-object/16
        this[0x14] = 3 // const
        this[0x17] = 3 // const-wide/32
        this[0x1b] = 3 // const-string/jumbo
        this[0x24] = 3 // filled-new-array
        this[0x25] = 3 // filled-new-array/range
        this[0x26] = 3 // fill-array-data
        this[0x2a] = 3 // goto/32
        this[0x2b] = 3 // packed-switch
        this[0x2c] = 3 // sparse-switch
        for (opcode in 0x6e..0x72) this[opcode] = 3 // invoke-virtual/super/direct/static/interface
        for (opcode in 0x74..0x78) this[opcode] = 3 // the /range forms
        this[0xfc] = 3 // invoke-custom
        this[0xfd] = 3 // invoke-custom/range

        // 4 code units
        this[0xfa] = 4 // invoke-polymorphic
        this[0xfb] = 4 // invoke-polymorphic/range

        // 5 code units
        this[0x18] = 5 // const-wide
    }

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
        val header = parseHeader(bytes)
        val ctx = Ctx(bytes, header, limits, dexName, isCancelled)

        if (header.fileSize > bytes.size) {
            ctx.notes.add("$dexName: file_size ${header.fileSize} is larger than the ${bytes.size} bytes read")
            ctx.truncated = true
        }

        if (verifyChecksum && !hasValidChecksum(bytes)) {
            ctx.notes.add("$dexName: adler32 checksum does not match")
        }

        val declaredClasses = header.classDefsSize
        val classCount = minOf(declaredClasses, limits.maxClasses)

        if (declaredClasses > classCount) {
            ctx.truncated = true
            ctx.notes.add("$dexName: $declaredClasses classes, reading the first $classCount")
        }

        val classes = ArrayList<DexClassInfo>(minOf(classCount, 4096))

        for (index in 0 until classCount) {
            if ((index and 0x3F) == 0) ensureNotCancelled(isCancelled)
            val info = readClassDef(ctx, index) ?: continue

            classes.add(info)
        }

        ensureNotCancelled(isCancelled)

        val apiRefs: Map<String, List<String>> = if (ctx.apiRefs.isEmpty()) {
            emptyMap()
        } else {
            val copy = HashMap<String, List<String>>(ctx.apiRefs.size)

            for ((key, callers) in ctx.apiRefs) copy[key] = callers.toList()

            copy
        }

        return DexScan(
            dexName = dexName,
            header = header,
            classes = classes,
            apiRefs = apiRefs,
            methodCount = ctx.methodCount,
            fieldCount = ctx.fieldCount,
            stringCount = header.stringIdsSize,
            truncated = ctx.truncated,
            notes = ctx.notes.toList(),
        )
    }

    /** One `class_def_item` plus the API references of the methods its `code_item`s hold. */
    private fun readClassDef(ctx: Ctx, index: Int): DexClassInfo? {
        val bytes = ctx.bytes
        val off = ctx.header.classDefsOff + index * 32

        return try {
            val classIndex = readInt(bytes, off)
            val accessFlags = readInt(bytes, off + 4)
            val superIndex = readInt(bytes, off + 8)
            val sourceIndex = readInt(bytes, off + 16)
            val classDataOff = readInt(bytes, off + 24)

            val javaName = typeName(ctx, classIndex) ?: return null
            val superclass = if (superIndex == NO_INDEX) null else typeName(ctx, superIndex)
            val sourceFile = if (sourceIndex == NO_INDEX) null else stringAt(ctx, sourceIndex)

            var dataOff = classDataOff
            var staticFields = 0
            var instanceFields = 0
            var directMethods = 0
            var virtualMethods = 0
            var countsRead = false

            if (dataOff > 0) {
                if (dataOff >= bytes.size) {
                    ctx.notes.add("${ctx.dexName}: $javaName has class_data_off $dataOff outside the file")
                    ctx.truncated = true
                    dataOff = 0
                } else {
                    try {
                        val cursor = ctx.cursor

                        cursor.seek(dataOff)

                        val parsedStatic = cursor.uleb128()
                        val parsedInstance = cursor.uleb128()
                        val parsedDirect = cursor.uleb128()
                        val parsedVirtual = cursor.uleb128()

                        val plausible = parsedStatic >= 0 && parsedInstance >= 0 && parsedDirect >= 0 && parsedVirtual >= 0 &&
                            parsedStatic <= MAX_CLASS_DATA_ENTRIES && parsedInstance <= MAX_CLASS_DATA_ENTRIES &&
                            parsedDirect <= MAX_CLASS_DATA_ENTRIES && parsedVirtual <= MAX_CLASS_DATA_ENTRIES

                        if (plausible) {
                            staticFields = parsedStatic
                            instanceFields = parsedInstance
                            directMethods = parsedDirect
                            virtualMethods = parsedVirtual
                            countsRead = true
                        } else {
                            ctx.notes.add("${ctx.dexName}: $javaName declares more members than a class can hold")
                            ctx.truncated = true
                            dataOff = 0
                        }
                    } catch (error: DexFormatException) {
                        // One unreadable class_data_item costs this class its members; the class
                        // itself is still listed, which is what makes a partial dump useful
                        ctx.notes.add("${ctx.dexName}: $javaName has a malformed class_data_item (${error.message})")
                        ctx.truncated = true
                        dataOff = 0
                    }
                }
            }

            val methodCount = directMethods + virtualMethods
            val fieldCount = staticFields + instanceFields

            ctx.methodCount += methodCount
            ctx.fieldCount += fieldCount

            val info = DexClassInfo(
                javaName = javaName,
                dexName = ctx.dexName,
                accessFlags = accessFlags,
                superclass = superclass,
                sourceFile = sourceFile,
                methodCount = methodCount,
                fieldCount = fieldCount,
                classDataOff = dataOff,
            )

            if (countsRead && dataOff > 0) {
                try {
                    scanClassData(ctx, javaName, staticFields, instanceFields, directMethods, virtualMethods)
                } catch (error: DexFormatException) {
                    ctx.notes.add("${ctx.dexName}: $javaName has a malformed class_data_item (${error.message})")
                    ctx.truncated = true
                }
            }

            info
        } catch (error: DexFormatException) {
            ctx.notes.add("${ctx.dexName}: class #$index is malformed (${error.message})")
            ctx.truncated = true
            null
        }
    }

    /**
     * Walks the member lists of one class to reach the method bodies.
     *
     * The declared fields are walked only because the method lists come after them and the
     * format is sequential - the fields themselves carry nothing this pass needs (they are read
     * on demand by [parseClassMembers]).
     */
    private fun scanClassData(
        ctx: Ctx,
        caller: String,
        staticFields: Int,
        instanceFields: Int,
        directMethods: Int,
        virtualMethods: Int,
    ) {
        // The declared member counts are already added up by the caller: once a dex claims more
        // methods or fields than a real one can hold, walking its class_data further would only
        // spend time on a file that is not going to be understood anyway
        if (ctx.methodCount > ctx.limits.maxMethods || ctx.fieldCount > ctx.limits.maxFields) {
            ctx.truncated = true
            return
        }

        val cursor = ctx.cursor

        for (slot in 0 until (staticFields + instanceFields)) {
            if ((slot and 0xFF) == 0) ensureNotCancelled(ctx.isCancelled)
            cursor.uleb128() // field_idx_diff
            cursor.uleb128() // access flags
        }

        if (!scanMethodBodies(ctx, cursor, caller, directMethods)) return

        scanMethodBodies(ctx, cursor, caller, virtualMethods)
    }

    /**
     * Reads one encoded_method list and scans the code of each method.
     *
     * @return false when the method budget ran out: the list stops mid-way and the caller has
     *   to give up on the rest of the `class_data_item` (the cursor is inside a list it did not
     *   finish, so reading the next list would read member metadata as an offset).
     */
    private fun scanMethodBodies(ctx: Ctx, cursor: DexReader, caller: String, count: Int): Boolean {
        for (slot in 0 until count) {
            if ((slot and 0x3F) == 0) ensureNotCancelled(ctx.isCancelled)
            cursor.uleb128() // method_idx_diff: index of the declared method, not used here

            cursor.uleb128() // access flags of the declaration

            val codeOff = cursor.uleb128()

            if (ctx.scannedMethods >= ctx.limits.maxMethods) {
                ctx.truncated = true
                return false
            }

            if (codeOff > 0) {
                ctx.scannedMethods += 1
                scanCode(ctx, codeOff, caller)
            }
        }

        return true
    }

    /**
     * Walks the instructions of one `code_item` and records every table index it references.
     *
     * Only the reference-carrying opcodes are looked at; the rest are stepped over by
     * [INSN_WIDTHS]. Two things can go wrong and are handled: a switch / array payload sits in
     * the middle of the instruction stream (its first unit is a data value that looks like an
     * opcode, so it is skipped whole), and a `code_item` claiming more units than the file holds
     * (checked before the loop, and the walk is capped by `maxInsnsPerMethod`).
     */
    private fun scanCode(ctx: Ctx, codeOff: Int, caller: String) {
        val bytes = ctx.bytes

        if (codeOff <= 0 || codeOff > bytes.size - 16) return

        val insnsSize = readInt(bytes, codeOff + 12)

        if (insnsSize <= 0) return

        val insnsOff = codeOff + 16
        val units = minOf(insnsSize, ctx.limits.maxInsnsPerMethod)

        if (units <= 0) return
        if (insnsOff.toLong() + units.toLong() * 2L > bytes.size.toLong()) return

        var index = 0
        var steps = 0
        val maxSteps = units + 16

        while (index < units && steps < maxSteps) {
            if ((steps and 0x1FF) == 0) ensureNotCancelled(ctx.isCancelled)
            steps += 1

            val at = insnsOff + index * 2
            val unit = readShort(bytes, at)
            val opcode = unit and 0xFF

            if (opcode == 0x00) {
                val payload = payloadUnits(bytes, insnsOff, index, units)

                index += if (payload > 0) payload else 1

                continue
            }

            if (index + 1 < units) {
                val reference = when {
                    opcode in 0x6e..0x72 || opcode in 0x74..0x78 -> methodKey(ctx, readShort(bytes, at + 2))
                    opcode in 0x52..0x6d -> fieldKey(ctx, readShort(bytes, at + 2))
                    opcode == 0x1c || opcode == 0x1f || opcode == 0x20 || opcode == 0x22 ||
                        opcode == 0x23 || opcode == 0x24 || opcode == 0x25 -> typeKey(ctx, readShort(bytes, at + 2))
                    else -> null
                }

                if (reference != null) record(ctx, caller, reference)
            }

            val width = INSN_WIDTHS[opcode]

            index += if (width > 0) width else 1
        }
    }

    /**
     * Length in units of the payload pseudo-instruction starting at [index], or 0 when the unit
     * there is not a payload at all (plain `nop`) or the payload does not fit in [units].
     */
    private fun payloadUnits(bytes: ByteArray, insnsOff: Int, index: Int, units: Int): Int {
        if (index + 3 >= units) return 0

        return when (readShort(bytes, insnsOff + index * 2)) {
            // packed-switch-payload: ident, size, first_key (2), targets (size * 2)
            0x0100 -> {
                val size = readShort(bytes, insnsOff + (index + 1) * 2)

                if (size <= 0) 0 else 4 + size * 2
            }

            // sparse-switch-payload: ident, size, keys (size * 2), targets (size * 2)
            0x0200 -> {
                val size = readShort(bytes, insnsOff + (index + 1) * 2)

                if (size <= 0) 0 else 2 + size * 4
            }

            // fill-array-data-payload: ident, element_width, size (4 bytes), then the data
            0x0300 -> {
                val elementWidth = readShort(bytes, insnsOff + (index + 1) * 2)
                val size = readInt(bytes, insnsOff + (index + 2) * 2)

                if (elementWidth <= 0 || size <= 0) {
                    0
                } else {
                    val dataUnits = (elementWidth.toLong() * size.toLong() + 1L) / 2L

                    if (dataUnits > units.toLong()) 0 else (4L + dataUnits).toInt()
                }
            }

            else -> 0
        }
    }

    /** Records that [caller] references [key], within the edge / key budget. */
    private fun record(ctx: Ctx, caller: String, key: String) {
        val existing = ctx.apiRefs[key]

        if (existing != null) {
            if (existing.size < MAX_CALLERS_PER_KEY && ctx.apiEdges < ctx.limits.maxApiEdges) {
                if (existing.add(caller)) ctx.apiEdges += 1
            }

            return
        }

        if (ctx.apiRefs.size >= ctx.limits.maxApiKeys || ctx.apiEdges >= ctx.limits.maxApiEdges) {
            ctx.truncated = true
            return
        }

        val callers = LinkedHashSet<String>(2)

        callers.add(caller)

        ctx.apiRefs[key] = callers
        ctx.apiEdges += 1
    }

    // ---------------------------------------------------------------------------------------
    // members of one class, on demand
    // ---------------------------------------------------------------------------------------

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
        val header = parseHeader(bytes)

        if (classDataOff <= 0 || classDataOff >= bytes.size) {
            throw DexFormatException("class_data_off $classDataOff is outside the file")
        }

        val ctx = Ctx(bytes, header, limits, "members")
        val cursor = ctx.cursor

        cursor.seek(classDataOff)

        val staticFields = cursor.uleb128()
        val instanceFields = cursor.uleb128()
        val directMethods = cursor.uleb128()
        val virtualMethods = cursor.uleb128()

        if (staticFields > MAX_CLASS_DATA_ENTRIES || instanceFields > MAX_CLASS_DATA_ENTRIES ||
            directMethods > MAX_CLASS_DATA_ENTRIES || virtualMethods > MAX_CLASS_DATA_ENTRIES
        ) {
            throw DexFormatException("class_data_item declares more members than a class can hold")
        }

        val fields = ArrayList<DexFieldInfo>(minOf(staticFields + instanceFields, 64))
        val methods = ArrayList<DexMethodInfo>(minOf(directMethods + virtualMethods, 64))

        var truncated = false
        var fieldIndex = 0

        for (slot in 0 until staticFields) {
            val diff = cursor.uleb128()
            val access = cursor.uleb128()

            fieldIndex += diff

            val info = if (fields.size >= limits.maxMembersPerClass) {
                truncated = true
                null
            } else {
                fieldInfo(ctx, fieldIndex, access)
            }

            if (info != null) fields.add(info)
        }

        fieldIndex = 0

        for (slot in 0 until instanceFields) {
            val diff = cursor.uleb128()
            val access = cursor.uleb128()

            fieldIndex += diff

            val info = if (fields.size >= limits.maxMembersPerClass) {
                truncated = true
                null
            } else {
                fieldInfo(ctx, fieldIndex, access)
            }

            if (info != null) fields.add(info)
        }

        var methodIndex = 0

        for (slot in 0 until directMethods) {
            val diff = cursor.uleb128()
            val access = cursor.uleb128()
            val codeOff = cursor.uleb128()

            methodIndex += diff

            val info = if (methods.size >= limits.maxMembersPerClass) {
                truncated = true
                null
            } else {
                methodInfo(ctx, methodIndex, access, codeOff)
            }

            if (info != null) methods.add(info)
        }

        methodIndex = 0

        for (slot in 0 until virtualMethods) {
            val diff = cursor.uleb128()
            val access = cursor.uleb128()
            val codeOff = cursor.uleb128()

            methodIndex += diff

            val info = if (methods.size >= limits.maxMembersPerClass) {
                truncated = true
                null
            } else {
                methodInfo(ctx, methodIndex, access, codeOff)
            }

            if (info != null) methods.add(info)
        }

        return DexClassMembers(methods = methods, fields = fields, truncated = truncated)
    }

    private fun fieldInfo(ctx: Ctx, fieldIndex: Int, accessFlags: Int): DexFieldInfo? {
        if (fieldIndex < 0 || fieldIndex >= ctx.header.fieldIdsSize) return null

        val off = ctx.header.fieldIdsOff + fieldIndex * 8
        val owner = typeName(ctx, readShort(ctx.bytes, off)) ?: return null
        val type = typeName(ctx, readShort(ctx.bytes, off + 2)) ?: return null
        val name = stringAt(ctx, readInt(ctx.bytes, off + 4)) ?: return null

        return DexFieldInfo(name = name, owner = owner, type = type, accessFlags = accessFlags)
    }

    private fun methodInfo(ctx: Ctx, methodIndex: Int, accessFlags: Int, codeOff: Int): DexMethodInfo? {
        if (methodIndex < 0 || methodIndex >= ctx.header.methodIdsSize) return null

        val off = ctx.header.methodIdsOff + methodIndex * 8
        val owner = typeName(ctx, readShort(ctx.bytes, off)) ?: return null
        val signature = protoSignature(ctx, readShort(ctx.bytes, off + 2)) ?: return null
        val name = stringAt(ctx, readInt(ctx.bytes, off + 4)) ?: return null

        return DexMethodInfo(
            name = name,
            owner = owner,
            signature = signature,
            accessFlags = accessFlags,
            codeOff = codeOff,
        )
    }

    /** `(int, java.lang.String) -> void` */
    private fun protoSignature(ctx: Ctx, protoIndex: Int): String? {
        if (protoIndex < 0 || protoIndex >= ctx.header.protoIdsSize) return null

        val off = ctx.header.protoIdsOff + protoIndex * 12
        val returnType = typeName(ctx, readInt(ctx.bytes, off + 4)) ?: return null
        val parametersOff = readInt(ctx.bytes, off + 8)

        val parameters = StringBuilder()

        if (parametersOff > 0 && parametersOff <= ctx.bytes.size - 4) {
            val size = readInt(ctx.bytes, parametersOff)

            if (size in 0..64 && parametersOff.toLong() + 4L + size.toLong() * 2L <= ctx.bytes.size.toLong()) {
                for (index in 0 until size) {
                    val typeIndex = readShort(ctx.bytes, parametersOff + 4 + index * 2)
                    val name = typeName(ctx, typeIndex)

                    if (parameters.isNotEmpty()) parameters.append(", ")

                    parameters.append(name ?: "?")
                }
            }
        }

        return "($parameters) -> $returnType"
    }

    // ---------------------------------------------------------------------------------------
    // tables
    // ---------------------------------------------------------------------------------------

    /**
     * Decodes the string with the given index of the `string_ids` table, or null when the entry
     * cannot be read (the caller keeps going: one bad string is not a reason to drop a dex).
     */
    private fun stringAt(ctx: Ctx, index: Int): String? {
        if (index < 0 || index >= ctx.header.stringIdsSize) return null
        if (index >= ctx.limits.maxStringsPerDex) return null

        val dataOff = try {
            readInt(ctx.bytes, ctx.header.stringIdsOff + index * 4)
        } catch (error: DexFormatException) {
            return null
        }

        if (dataOff <= 0 || dataOff >= ctx.bytes.size) return null

        return try {
            val reader = ctx.stringCursor

            reader.seek(dataOff)
            reader.uleb128() // utf16 size: a hint only, the terminator is what ends the string
            reader.mutf8String(ctx.limits.maxStringChars)
        } catch (error: DexFormatException) {
            null
        }
    }

    /** `Ljava/lang/String;` -> `java.lang.String`, `[I` -> `int[]`. */
    private fun typeName(ctx: Ctx, typeIndex: Int): String? {
        if (typeIndex < 0 || typeIndex >= ctx.header.typeIdsSize) return null

        ctx.typeCache[typeIndex]?.let { cached -> return cached }

        val descriptor = stringAt(ctx, readInt(ctx.bytes, ctx.header.typeIdsOff + typeIndex * 4)) ?: return null
        val name = javaName(descriptor)

        if (ctx.typeCache.size < INDEX_CACHE_ENTRIES) ctx.typeCache[typeIndex] = name

        return name
    }

    private fun typeKey(ctx: Ctx, typeIndex: Int): String? = typeName(ctx, typeIndex)

    /** `"owner#name"` of a method reference. */
    private fun methodKey(ctx: Ctx, methodIndex: Int): String? {
        if (methodIndex < 0 || methodIndex >= ctx.header.methodIdsSize) return null

        ctx.methodKeyCache[methodIndex]?.let { cached -> return cached }

        val off = ctx.header.methodIdsOff + methodIndex * 8
        val owner = typeName(ctx, readShort(ctx.bytes, off)) ?: return null
        val name = stringAt(ctx, readInt(ctx.bytes, off + 4)) ?: return null
        val key = "$owner#$name"

        if (ctx.methodKeyCache.size < INDEX_CACHE_ENTRIES) ctx.methodKeyCache[methodIndex] = key

        return key
    }

    /** `"owner#name"` of a field reference. */
    private fun fieldKey(ctx: Ctx, fieldIndex: Int): String? {
        if (fieldIndex < 0 || fieldIndex >= ctx.header.fieldIdsSize) return null

        ctx.fieldKeyCache[fieldIndex]?.let { cached -> return cached }

        val off = ctx.header.fieldIdsOff + fieldIndex * 8
        val owner = typeName(ctx, readShort(ctx.bytes, off)) ?: return null
        val name = stringAt(ctx, readInt(ctx.bytes, off + 4)) ?: return null
        val key = "$owner#$name"

        if (ctx.fieldKeyCache.size < INDEX_CACHE_ENTRIES) ctx.fieldKeyCache[fieldIndex] = key

        return key
    }

    /** Turns a type descriptor into the name every other tool uses. */
    private fun javaName(descriptor: String): String {
        var dimensions = 0

        while (dimensions < descriptor.length && descriptor[dimensions] == '[') dimensions += 1

        val base = if (dimensions >= descriptor.length) {
            descriptor
        } else {
            when (descriptor[dimensions]) {
                'L' -> if (descriptor.endsWith(";") && descriptor.length > dimensions + 2) {
                    descriptor.substring(dimensions + 1, descriptor.length - 1).replace('/', '.')
                } else {
                    descriptor.substring(dimensions)
                }
                'V' -> "void"
                'Z' -> "boolean"
                'B' -> "byte"
                'S' -> "short"
                'C' -> "char"
                'I' -> "int"
                'J' -> "long"
                'F' -> "float"
                'D' -> "double"
                else -> descriptor.substring(dimensions)
            }
        }

        if (dimensions == 0) return base

        return base + "[]".repeat(minOf(dimensions, 8))
    }

    // ---------------------------------------------------------------------------------------
    // string table
    // ---------------------------------------------------------------------------------------

    /**
     * Walks the `string_ids` table of one dex, decoding one string at a time.
     *
     * The strings are never materialised as a list: a big dex holds a few hundred thousand of
     * them, and holding them would be tens of MB for a search that usually stops at the first
     * fifty hits.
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
        val ctx = Ctx(bytes, header, limits, "strings", isCancelled)
        val count = minOf(header.stringIdsSize, limits.maxStringsPerDex, maxStrings)
        var decoded = 0

        for (index in 0 until count) {
            if ((index and 0xFF) == 0) ensureNotCancelled(isCancelled)
            val value = stringAt(ctx, index) ?: continue

            decoded += 1

            if (!visit(index, value)) break
        }

        return decoded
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

    /**
     * Per-dex working state.
     *
     * Two cursors on purpose: [cursor] walks structures (`class_data_item`, whose position has
     * to survive while method metadata is resolved) and [stringCursor] seeks around the
     * `string_data_item`s - sharing one would have every string read reset the position of the
     * structural walk.
     */
    private class Ctx(
        val bytes: ByteArray,
        val header: DexHeader,
        val limits: DexLimits,
        val dexName: String,
        val isCancelled: () -> Boolean = { false },
    ) {
        val cursor = DexReader(bytes)
        val stringCursor = DexReader(bytes)

        val apiRefs = HashMap<String, MutableSet<String>>()
        val notes = BoundedNotes()
        val typeCache = HashMap<Int, String>(256)
        val methodKeyCache = HashMap<Int, String>(256)
        val fieldKeyCache = HashMap<Int, String>(256)

        var apiEdges = 0
        var methodCount = 0
        var fieldCount = 0
        var scannedMethods = 0
        var truncated = false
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
