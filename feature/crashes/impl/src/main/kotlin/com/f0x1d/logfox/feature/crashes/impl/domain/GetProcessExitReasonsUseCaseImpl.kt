package com.f0x1d.logfox.feature.crashes.impl.domain

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import com.f0x1d.logfox.feature.crashes.api.domain.GetProcessExitReasonsUseCase
import com.f0x1d.logfox.feature.crashes.api.model.ProcessExitInfo
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject

internal class GetProcessExitReasonsUseCaseImpl @Inject constructor(
    @ApplicationContext private val context: Context,
) : GetProcessExitReasonsUseCase {

    override suspend fun invoke(packageName: String): List<ProcessExitInfo> {
        // The whole exit history API appeared in Android 11 (API 30). Older devices have no
        // such record, which is not an error: the section is just not shown
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return emptyList()

        // A package the caller is not allowed to query gives an empty array, and a dying
        // system service can throw: both mean "no information" for the details screen
        val reasons = runCatching {
            context.getSystemService(ActivityManager::class.java)
                ?.getHistoricalProcessExitReasons(packageName, 0, MAX_REQUESTED)
        }.getOrNull() ?: return emptyList()

        return reasons
            .map { info ->
                ProcessExitInfo(
                    timestamp = info.timestamp,
                    reasonCode = info.reason,
                    reasonLabel = reasonLabel(info.reason),
                    description = info.description,
                    status = info.status,
                    importance = info.importance,
                    processName = info.processName.orEmpty(),
                )
            }
            .sortedByDescending { it.timestamp }
            .take(MAX_SHOWN)
    }

    @SuppressLint("InlinedApi")
    private fun reasonLabel(reason: Int): String = when (reason) {
        ApplicationExitInfo.REASON_EXIT_SELF -> "应用自行退出"
        ApplicationExitInfo.REASON_SIGNALED -> "被信号终止（signaled）"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "被系统杀死（低内存）"
        ApplicationExitInfo.REASON_CRASH -> "应用崩溃（Java crash）"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "原生代码崩溃（native crash）"
        ApplicationExitInfo.REASON_ANR -> "应用无响应（ANR）"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "初始化失败"
        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "权限变更"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "资源占用过高被系统杀死"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "用户强制停止"
        ApplicationExitInfo.REASON_USER_STOPPED -> "用户停止"
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "依赖进程死亡"
        ApplicationExitInfo.REASON_OTHER -> "其他原因"
        ApplicationExitInfo.REASON_FREEZER -> "被冻结（freezer）"
        ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE -> "包状态变化"
        ApplicationExitInfo.REASON_PACKAGE_UPDATED -> "应用已更新"
        else -> "Unknown (reason=$reason)"
    }

    private companion object {
        /** How many records are asked from the system (it keeps a short ring itself). */
        const val MAX_REQUESTED = 8

        /** How many records are shown: older ones are almost never what the user is after. */
        const val MAX_SHOWN = 5
    }
}
