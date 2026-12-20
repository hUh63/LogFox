package com.f0x1d.logfox.feature.preferences.api

import androidx.annotation.Keep
import androidx.annotation.StringRes
import com.f0x1d.logfox.feature.strings.Strings

/**
 * App-wide screen orientation preference.
 *
 * [SENSOR] hands the orientation over to the device sensor (the screen follows the phone
 * regardless of the system auto-rotate switch); the other two values lock the screen.
 *
 * Note: on Android 16 (API 36) and above the platform ignores requested orientations on large
 * screens (smallest width >= 600dp), see [com.f0x1d.logfox.orientation.RotationController].
 * The enum is persisted by name, so dropping [Keep] would let R8 rename its constants and break
 * previously stored values.
 */
@Keep
enum class OrientationMode(@StringRes val titleRes: Int) {
    PORTRAIT(Strings.orientation_portrait),
    LANDSCAPE(Strings.orientation_landscape),
    SENSOR(Strings.orientation_sensor),
}
