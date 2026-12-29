package com.f0x1d.logfox.feature.terminals.api.domain

import com.f0x1d.logfox.feature.terminals.api.base.Terminal

/**
 * Picks the terminal that can actually run a privileged command right now.
 *
 * The backend a user selected can be one that has no privilege on the device (the plain app
 * shell), and every feature that needs a privileged command (logcat ring-buffer size, dmesg,
 * ...) then showed "grant the permission / set up wireless ADB" even though root or Shizuku was
 * already available on the device. This resolver makes those call sites follow one ladder:
 *
 * 1. Root (su granted)
 * 2. Shizuku (running and granted)
 * 3. Wireless ADB (saved address, network up)
 * 4. Legacy ADB: the plain shell when `adb shell pm grant ... READ_LOGS` was already applied
 * 5. nothing privileged -> the caller keeps its permission hint
 */
interface ResolvePrivilegedTerminalUseCase {

    /** The highest-priority terminal that has privilege right now, or null when none has. */
    suspend fun privileged(): Terminal?

    /** Every privileged terminal that is supported right now, in priority order. */
    suspend fun ladder(): List<Terminal>

    /**
     * [preferred] when it is privileged, else the best privileged terminal, else [preferred].
     * Never throws: a probe that fails counts as "not supported".
     */
    suspend fun resolve(preferred: Terminal): Terminal
}
