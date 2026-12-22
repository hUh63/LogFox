package com.f0x1d.logfox.dex

/**
 * Turns a dex `access_flags` word into the words the class browser shows.
 *
 * The same bit means different things for a class, a method and a field (0x40 is `volatile` on a
 * field and `bridge` on a method, 0x80 `transient` / `varargs`), so the words here are the ones
 * that fit both readings well enough for a listing, and a flag word nothing is known about is
 * printed as hex instead of being dropped.
 */
internal object DexAccessFlags {

    fun describe(flags: Int): String {
        if (flags == 0) return "package-private"

        val words = ArrayList<String>(4)

        when {
            (flags and ACC_PUBLIC) != 0 -> words.add("public")
            (flags and ACC_PRIVATE) != 0 -> words.add("private")
            (flags and ACC_PROTECTED) != 0 -> words.add("protected")
        }

        if ((flags and ACC_STATIC) != 0) words.add("static")
        if ((flags and ACC_FINAL) != 0) words.add("final")
        if ((flags and ACC_SYNCHRONIZED) != 0) words.add("synchronized")
        if ((flags and ACC_VOLATILE) != 0) words.add("volatile")
        if ((flags and ACC_TRANSIENT) != 0) words.add("transient")
        if ((flags and ACC_NATIVE) != 0) words.add("native")
        if ((flags and ACC_ABSTRACT) != 0) words.add("abstract")
        if ((flags and ACC_STRICT) != 0) words.add("strictfp")
        if ((flags and ACC_CONSTRUCTOR) != 0) words.add("constructor")
        if ((flags and ACC_DECLARED_SYNCHRONIZED) != 0) words.add("declared-synchronized")
        if ((flags and ACC_ENUM) != 0) words.add("enum")

        return if (words.isEmpty()) "flags 0x" + Integer.toHexString(flags) else words.joinToString(" ")
    }

    private const val ACC_PUBLIC = 0x0001
    private const val ACC_PRIVATE = 0x0002
    private const val ACC_PROTECTED = 0x0004
    private const val ACC_STATIC = 0x0008
    private const val ACC_FINAL = 0x0010
    private const val ACC_SYNCHRONIZED = 0x0020
    private const val ACC_VOLATILE = 0x0040
    private const val ACC_TRANSIENT = 0x0080
    private const val ACC_NATIVE = 0x0100
    private const val ACC_ABSTRACT = 0x0400
    private const val ACC_STRICT = 0x0800
    private const val ACC_CONSTRUCTOR = 0x10000
    private const val ACC_DECLARED_SYNCHRONIZED = 0x20000
    private const val ACC_ENUM = 0x4000
}
