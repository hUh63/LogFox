package com.f0x1d.logfox.feature.dataviewer.api.domain

import com.f0x1d.logfox.feature.dataviewer.api.model.SharedPreferencesFile

interface GetLocalSharedPreferencesUseCase {
    operator fun invoke(): List<SharedPreferencesFile>
}
