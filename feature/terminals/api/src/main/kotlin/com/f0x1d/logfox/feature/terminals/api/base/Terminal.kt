package com.f0x1d.logfox.feature.terminals.api.base

import com.f0x1d.logfox.feature.terminals.api.model.TerminalProcess
import com.f0x1d.logfox.feature.terminals.api.model.TerminalResult

interface Terminal {
    val type: TerminalType
    val title: Int

    suspend fun isSupported(): Boolean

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
