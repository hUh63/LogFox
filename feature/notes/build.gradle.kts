plugins {
    alias(libs.plugins.logfox.android.feature)
}

android {
    namespace = "com.f0x1d.logfox.feature.notes"
    buildFeatures.viewBinding = true
}

dependencies {
    implementation(projects.feature.database.api)
    implementation(projects.feature.logging.api)
    implementation(projects.feature.navigation.api)

    implementation(projects.core.ui.base)
    implementation(projects.core.ui.icons)
    implementation(projects.core.ui.view)
    implementation(projects.core.ui.dialog)
    implementation(projects.core.recycler)
    implementation(projects.core.tea.base)
    implementation(projects.core.tea.android)
    implementation(projects.core.di)
    implementation(projects.core.context)
    implementation(projects.core.copy)

    implementation(projects.strings)
    implementation(libs.bundles.androidx)
    implementation(libs.bundles.androidx.navigation)
    implementation(libs.material)
    implementation(libs.insetter)
    implementation(libs.timber)
}
