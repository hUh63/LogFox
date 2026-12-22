package com.f0x1d.logfox.devinfo

import java.io.File

/**
 * "Is this device rooted?" without probing anything sensitive.
 *
 * The check is nothing more than a handful of `File.exists()` calls on the paths a superuser
 * binary or manager is normally installed to. No shell is spawned, no permission is requested,
 * `/proc` is not walked and no package is inspected, so the screen keeps the promise the device
 * snapshot makes: everything on it is readable by any app without asking the user for anything.
 *
 * A "not found" answer therefore means "the usual su locations are empty", not "the device is
 * definitely not rooted" - a hidden su (Magisk's denylist, an obfuscated binary) is invisible
 * to a file check.
 */
internal object DeviceRootStatus {

    private val SU_PATHS = listOf(
        "/system/bin/su",
        "/system/xbin/su",
        "/sbin/su",
        "/su/bin/su",
        "/system/sd/xbin/su",
        "/system/bin/failsafe/su",
        "/data/local/su",
        "/data/local/bin/su",
        "/data/local/xbin/su",
        "/system/app/Superuser.apk",
        "/system/app/SuperSU.apk",
    )

    /** The first su path that exists, or null when none of them does. */
    fun suPath(): String? = SU_PATHS.firstOrNull { path ->
        // An unreadable directory makes exists() throw on some ROMs: that path simply does not
        // count as a hit instead of taking the screen down
        runCatching { File(path).exists() }.getOrDefault(false)
    }
}
