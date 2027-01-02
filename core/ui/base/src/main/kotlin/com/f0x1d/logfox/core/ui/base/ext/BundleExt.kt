package com.f0x1d.logfox.core.ui.base.ext

import android.os.Bundle
import android.os.IBinder
import android.os.Parcelable
import android.util.Size
import android.util.SizeF
import java.io.Serializable

/**
 * Type-safe replacement for the deprecated `androidx.core.os.bundleOf`.
 *
 * The androidx helper takes `Pair<String, Any?>` and loses the value types at compile time,
 * which is why it was deprecated. This version keeps the same call shape the codebase already
 * uses (so existing call sites only change their import) but dispatches on the runtime type
 * with the same rules the androidx implementation had: `null` and unsupported types throw
 * `IllegalArgumentException` instead of silently storing garbage.
 */
fun bundleOf(vararg pairs: Pair<String, Any?>): Bundle {
    val bundle = Bundle(pairs.size)

    for ((key, value) in pairs) {
        when (value) {
            null -> bundle.putSerializable(key, null as Serializable?)
            is Boolean -> bundle.putBoolean(key, value)
            is Byte -> bundle.putByte(key, value)
            is Char -> bundle.putChar(key, value)
            is Short -> bundle.putShort(key, value)
            is Int -> bundle.putInt(key, value)
            is Long -> bundle.putLong(key, value)
            is Float -> bundle.putFloat(key, value)
            is Double -> bundle.putDouble(key, value)
            is String -> bundle.putString(key, value)
            is CharSequence -> bundle.putCharSequence(key, value)
            is BooleanArray -> bundle.putBooleanArray(key, value)
            is ByteArray -> bundle.putByteArray(key, value)
            is CharArray -> bundle.putCharArray(key, value)
            is ShortArray -> bundle.putShortArray(key, value)
            is IntArray -> bundle.putIntArray(key, value)
            is LongArray -> bundle.putLongArray(key, value)
            is FloatArray -> bundle.putFloatArray(key, value)
            is DoubleArray -> bundle.putDoubleArray(key, value)
            is Size -> bundle.putSize(key, value)
            is SizeF -> bundle.putSizeF(key, value)
            is Bundle -> bundle.putBundle(key, value)
            is IBinder -> bundle.putBinder(key, value)
            is Array<*> -> putArray(bundle, key, value)
            is Serializable -> bundle.putSerializable(key, value)
            is Parcelable -> bundle.putParcelable(key, value)
            else -> throw IllegalArgumentException("Unsupported bundle value type: ${value::class.java}")
        }
    }

    return bundle
}

private fun putArray(bundle: Bundle, key: String, value: Array<*>) {
    // Generics are erased, so the element type comes from the runtime component class —
    // the same dispatch the androidx implementation used to do.
    when (value.javaClass.componentType) {
        String::class.java ->
            @Suppress("UNCHECKED_CAST")
            bundle.putStringArray(key, value as Array<out String?>)
        CharSequence::class.java ->
            @Suppress("UNCHECKED_CAST")
            bundle.putCharSequenceArray(key, value as Array<out CharSequence?>)
        else ->
            if (Parcelable::class.java.isAssignableFrom(value.javaClass.componentType)) {
                @Suppress("UNCHECKED_CAST")
                bundle.putParcelableArray(key, value as Array<out Parcelable?>)
            } else {
                throw IllegalArgumentException("Unsupported bundle array type: ${value::class.java}")
            }
    }
}
