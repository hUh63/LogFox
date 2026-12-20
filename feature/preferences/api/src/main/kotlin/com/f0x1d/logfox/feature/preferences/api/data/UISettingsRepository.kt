package com.f0x1d.logfox.feature.preferences.api.data

import com.f0x1d.logfox.core.preferences.api.PreferenceStateFlow
import com.f0x1d.logfox.feature.preferences.api.OrientationMode

interface UISettingsRepository {
    fun nightTheme(): PreferenceStateFlow<Int>
    fun monetEnabled(): PreferenceStateFlow<Boolean>
    fun orientationMode(): PreferenceStateFlow<OrientationMode>
}
