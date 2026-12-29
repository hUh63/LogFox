package com.f0x1d.logfox.feature.terminals.impl.domain

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import com.f0x1d.logfox.feature.terminals.api.base.Terminal
import com.f0x1d.logfox.feature.terminals.api.base.TerminalType
import com.f0x1d.logfox.feature.terminals.api.domain.ResolvePrivilegedTerminalUseCase
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import javax.inject.Inject

internal class ResolvePrivilegedTerminalUseCaseImpl @Inject constructor(
    private val terminals: Map<TerminalType, @JvmSuppressWildcards Terminal>,
    @ApplicationContext private val context: Context,
) : ResolvePrivilegedTerminalUseCase {

    /** Legacy ADB: READ_LOGS granted through `adb shell pm grant`. */
    private fun hasReadLogs(): Boolean = try {
        context.checkSelfPermission(Manifest.permission.READ_LOGS) == PackageManager.PERMISSION_GRANTED
    } catch (security: SecurityException) {
        false
    }

    private suspend fun probe(type: TerminalType): Terminal? {
        val terminal = terminals[type] ?: return null

        return try {
            if (terminal.isSupported()) terminal else null
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (throwable: Throwable) {
            null
        }
    }

    override suspend fun ladder(): List<Terminal> {
        val result = ArrayList<Terminal>(4)

        for (type in PRIVILEGED_ORDER) {
            probe(type)?.let { result.add(it) }
        }

        if (hasReadLogs()) {
            terminals[TerminalType.Default]?.let { result.add(it) }
        }

        return result
    }

    override suspend fun privileged(): Terminal? = ladder().firstOrNull()

    override suspend fun resolve(preferred: Terminal): Terminal {
        if (preferred.type == TerminalType.Default) {
            // The plain shell counts as privileged only when READ_LOGS was granted to it
            if (hasReadLogs()) return preferred
        } else if (probe(preferred.type) != null) {
            return preferred
        }

        return privileged() ?: preferred
    }

    private companion object {
        val PRIVILEGED_ORDER = listOf(TerminalType.Root, TerminalType.Shizuku, TerminalType.Adb)
    }
}
