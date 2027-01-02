package com.f0x1d.logfox.adb

import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build

/**
 * `resolveService(info, listener)` was deprecated in API 34 in favour of the overload that
 * takes an explicit protocol type; the old one is still the only choice on older releases.
 *
 * One listener object serves both branches: `NsdManager.ResolveListener` turned from an
 * interface into an abstract class at the same API level, and `object :` follows whichever
 * shape the compile SDK declares, so the anonymous listeners at the call sites compile for
 * both branches unchanged.
 */
internal fun NsdManager.resolveServiceCompat(
    serviceInfo: NsdServiceInfo,
    listener: NsdManager.ResolveListener,
) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        // The direct-executor variant keeps the same callback thread as the old overload
        resolveService(serviceInfo, Runnable::run, listener)
    } else {
        @Suppress("DEPRECATION")
        resolveService(serviceInfo, listener)
    }
}
