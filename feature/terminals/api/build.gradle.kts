plugins {
    alias(libs.plugins.logfox.android.library)
    alias(libs.plugins.logfox.android.parcelize)
}

android.namespace = "com.f0x1d.logfox.feature.terminals.api"

dependencies {
    implementation(libs.javax.inject)

    // StateFlow is part of the public ADB API (AdbConnectionController.status)
    api(libs.kotlinx.coroutines.core)

    implementation(libs.bundles.androidx)
}
