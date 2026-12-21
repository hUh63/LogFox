plugins {
    alias(libs.plugins.logfox.android.feature)
}

android.namespace = "com.f0x1d.logfox.feature.dataviewer.impl"

dependencies {
    api(projects.feature.dataviewer.api)

    implementation(projects.core.di)
    implementation(projects.feature.terminals.api)

    implementation(libs.bundles.androidx)
}
