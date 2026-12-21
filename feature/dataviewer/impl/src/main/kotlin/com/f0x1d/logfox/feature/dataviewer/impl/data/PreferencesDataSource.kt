package com.f0x1d.logfox.feature.dataviewer.impl.data

import com.f0x1d.logfox.feature.dataviewer.api.model.PreferenceEntry
import com.f0x1d.logfox.feature.dataviewer.api.model.SharedPreferencesFile

internal interface PreferencesDataSource {

    fun localSharedPreferences(): List<SharedPreferencesFile>

    suspend fun entries(preferencesPath: String): List<PreferenceEntry>
}
