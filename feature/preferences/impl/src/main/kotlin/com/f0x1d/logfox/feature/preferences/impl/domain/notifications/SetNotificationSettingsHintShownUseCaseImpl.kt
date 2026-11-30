package com.f0x1d.logfox.feature.preferences.impl.domain.notifications

import com.f0x1d.logfox.feature.preferences.api.data.NotificationsSettingsRepository
import com.f0x1d.logfox.feature.preferences.api.domain.notifications.SetNotificationSettingsHintShownUseCase
import javax.inject.Inject

internal class SetNotificationSettingsHintShownUseCaseImpl @Inject constructor(
    private val notificationsSettingsRepository: NotificationsSettingsRepository,
) : SetNotificationSettingsHintShownUseCase {

    override fun invoke(value: Boolean) {
        notificationsSettingsRepository.notificationSettingsHintShown().set(value)
    }
}
