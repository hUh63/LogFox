package com.f0x1d.logfox.core.compat

import android.os.Build.VERSION.SDK_INT
import android.os.Build.VERSION_CODES.Q
import android.os.Build.VERSION_CODES.R
import android.os.Build.VERSION_CODES.S
import android.os.Build.VERSION_CODES.TIRAMISU
import androidx.annotation.ChecksSdkIntAtLeast

@get:ChecksSdkIntAtLeast(api = TIRAMISU)
val isAtLeastAndroid13 = SDK_INT >= TIRAMISU

@get:ChecksSdkIntAtLeast(api = Q)
val gesturesAvailable = SDK_INT >= Q

@get:ChecksSdkIntAtLeast(api = TIRAMISU)
val shouldRequestNotificationsPermission =
    SDK_INT >= TIRAMISU

@get:ChecksSdkIntAtLeast(api = R)
val canPickJSON = SDK_INT >= R

@get:ChecksSdkIntAtLeast(api = S)
val mutablePendingIntentAvailable = SDK_INT >= S

@get:ChecksSdkIntAtLeast(api = S)
val monetAvailable = mutablePendingIntentAvailable
