package com.f0x1d.logfox.feature.terminals.api.base

import com.f0x1d.logfox.feature.terminals.api.model.TerminalProcess
import com.f0x1d.logfox.feature.terminals.api.model.TerminalResult

interface Terminal {
    val type: TerminalType
    val title: Int

    suspend fun isSupported(): Boolean

    /**
     * Non-blocking capability check for optional background work (the survival log sink probe
     * at log-collection start-up).
     *
     * Unlike [isSupported] it must not open a `su` prompt, bind a Shizuku user service or wait
     * for any deadline: true only when the backend is already known to be usable right now.
     * A false answer only means "do not use it for this optional step", never "unsupported".
     */
    suspend fun isAvailableWithoutAsking(): Boolean = isSupported()

    /**
     * Interactive variant of [isSupported]: may show a system prompt (Shizuku asks the user
     * for the permission through its own dialog). Only call this from an explicit user action
     * such as picking that backend - never from the log-collection start-up, where waiting for
     * an answer leaves the list empty with no explanation.
     */
    suspend fun ensureAccess(): Boolean = isSupported()

    suspend fun executeNow(vararg command: String): TerminalResult

    fun execute(vararg command: String): TerminalProcess?

    suspend fun exit() = Unit
}
