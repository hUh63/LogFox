plugins {
    alias(libs.plugins.logfox.android.feature)
}

android.namespace = "com.f0x1d.logfox.feature.crashes.impl"

android {
    testOptions {
        unitTests.all {
            // JVM parity tests load the host build of liblogfox_native, the same way :app does.
            it.systemProperty(
                "java.library.path",
                rootProject.file("native/logfox-native/target/release").absolutePath,
            )
        }
    }
}

dependencies {
    implementation(projects.feature.logging.api)
    implementation(projects.feature.notifications.api)
    implementation(projects.feature.export.api)
    implementation(projects.strings)
    implementation(projects.core.di)
    implementation(projects.core.context)
    implementation(projects.core.copy)
    implementation(projects.core.io)
    implementation(projects.feature.database.api)
    implementation(projects.feature.navigation.api)
    implementation(projects.feature.preferences.api)
    implementation(projects.feature.datetime.api)
    implementation(projects.core.ui.base)
    implementation(projects.core.ui.icons)
    implementation(projects.core.nativelib)

    api(projects.feature.crashes.api)

    implementation(libs.bundles.androidx)
    implementation(libs.timber)
    implementation(libs.bundles.androidx.navigation)

    testImplementation(libs.junit)
}
