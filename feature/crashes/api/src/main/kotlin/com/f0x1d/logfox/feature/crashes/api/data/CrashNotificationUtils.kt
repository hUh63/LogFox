package com.f0x1d.logfox.feature.crashes.api.data

import com.f0x1d.logfox.feature.crashes.api.model.AppCrash
import com.f0x1d.logfox.feature.notifications.api.CRASHES_CHANNEL_GROUP_ID

// A channel per package meant a permanent channel in the system settings for every app that
// ever crashed. The crash type is enough: the app name is in the notification title anyway.
val AppCrash.notificationChannelId get() = "${CRASHES_CHANNEL_GROUP_ID}_${crashType.readableName}"
