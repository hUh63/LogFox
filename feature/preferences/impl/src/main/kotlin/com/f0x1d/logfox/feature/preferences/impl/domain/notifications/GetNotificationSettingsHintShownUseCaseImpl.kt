package com.f0x1d.logfox.feature.preferences.impl.domain.notifications

import com.f0x1d.logfox.feature.preferences.api.data.NotificationsSettingsRepository
import com.f0x1d.logfox.feature.preferences.api.domain.notifications.GetNotificationSettingsHintShownUseCase
import javax.inject.Inject

internal class GetNotificationSettingsHintShownUseCaseImpl @Inject constructor(
    private val notificationsSettingsRepository: NotificationsSettingsRepository,
) : GetNotificationSettingsHintShownUseCase {

    override fun invoke(): Boolean = notificationsSettingsRepository.notificationSettingsHintShown().value
}
