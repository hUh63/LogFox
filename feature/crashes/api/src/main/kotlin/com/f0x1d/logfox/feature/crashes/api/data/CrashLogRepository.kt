package com.f0x1d.logfox.feature.crashes.api.data

import com.f0x1d.logfox.feature.crashes.api.model.AppCrash

interface CrashLogRepository {
    fun readCrashLog(appCrash: AppCrash): List<String>

    /**
     * 原始崩溃日志文本（采集时落盘的 originalContent 行，与用户的日志显示设置无关）。
     *
     * 诊断与报告分析必须用它而不是格式化后的 [readCrashLog]：只显示「标签 + 内容」时，
     * 格式化文本里每行以 `AndroidRuntime: ...` 开头，曾被误当作异常类名。
     * 日志文件不存在或不可读时返回 null。
     */
    fun readRawCrashLog(appCrash: AppCrash): String?
}
