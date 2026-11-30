package com.f0x1d.logfox.feature.preferences.impl.data.notifications

import android.content.Context
import com.f0x1d.logfox.feature.preferences.impl.base.BasePreferences
import com.fredporciuncula.flow.preferences.Preference
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
internal class NotificationsSettingsLocalDataSourceImpl @Inject constructor(
    @ApplicationContext context: Context,
) : BasePreferences(context),
    NotificationsSettingsLocalDataSource {

    override fun askedNotificationsPermission(): Preference<Boolean> = booleanPreference(
        key = KEY_ASKED_NOTIFICATIONS_PERMISSION,
        defaultValue = false,
    )

    override fun notificationSettingsHintShown(): Preference<Boolean> = booleanPreference(
        key = KEY_NOTIFICATION_SETTINGS_HINT_SHOWN,
        defaultValue = false,
    )

    private companion object {
        const val KEY_ASKED_NOTIFICATIONS_PERMISSION = "pref_asked_notifications_permission"
        const val KEY_NOTIFICATION_SETTINGS_HINT_SHOWN = "pref_notification_settings_hint_shown"
    }
}
