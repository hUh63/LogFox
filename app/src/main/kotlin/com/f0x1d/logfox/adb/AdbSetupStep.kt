package com.f0x1d.logfox.adb

import androidx.annotation.DrawableRes

/**
 * One step of the wireless ADB setup timeline (modeled after Stellar's starter screen).
 *
 * The ids are stable keys for [AdbSetupActivity.updateStep]: unlike Stellar the code never
 * looks a step up by its (translated) title.
 */
enum class AdbStepId {
    WIRELESS,
    DETECT_PORT,
    NOTIFICATION,
    PAIR,
    CONNECT,
    VERIFY,
    DONE,
}

enum class AdbStepStatus {
    PENDING,
    RUNNING,
    COMPLETED,
    WARNING,
    ERROR,
}

/** A button rendered under a step while it is waiting for the user. */
data class AdbStepAction(
    val label: String,
    val onClick: () -> Unit,
)

data class AdbSetupStep(
    val id: AdbStepId,
    val title: String,
    val description: String = "",
    val status: AdbStepStatus = AdbStepStatus.PENDING,
    @DrawableRes val iconRes: Int = 0,
    val primaryAction: AdbStepAction? = null,
    val secondaryAction: AdbStepAction? = null,
)
