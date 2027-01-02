import com.android.build.api.variant.impl.VariantOutputImpl

plugins {
    alias(libs.plugins.logfox.android.application)
    alias(libs.plugins.logfox.android.hilt)
}

android {
    val logFoxPackageName = "com.f0x1d.logfox"

    namespace = logFoxPackageName
    defaultConfig {
        applicationId = logFoxPackageName

        // Static defaults on purpose: F-Droid requires version info to be resolvable
        // without any environment (F0x1d/LogFox#226). CI overrides them with env vars
        versionCode = providers
            .environmentVariable("VERSION_CODE")
            .orNull
            ?.toIntOrNull()
            ?: 267
        versionName = providers
            .environmentVariable("VERSION_NAME")
            .getOrElse("2.1.10-hUh63-1.187")
    }

    buildFeatures {
        viewBinding = true
    }

    testOptions {
        // Loopback HTTP/SSE transport tests run on the plain JVM (no Robolectric android-all
        // download): android.os.SystemClock returns 0, which only makes elapsed-time guards
        // treat every instant as t=0 while the real socket and coroutine timeouts still work.
        unitTests.isReturnDefaultValues = true
        unitTests.all {
            // The JVM unit tests load the host build of liblogfox_native (see the native build
            // step in CI): the capture analyzer and the other native hot paths have no Kotlin
            // fallback, so a test run without the host library would silently skip them.
            it.systemProperty(
                "java.library.path",
                rootProject.file("native/logfox-native/target/release").absolutePath,
            )
        }
    }

    packaging {
        jniLibs {
            // conscrypt ships one JNI library per ABI (~10.6 MB in total). Wireless ADB only
            // needs it on devices older than Android 10 (kadb looks up org.conscrypt on API
            // < 29), and those are arm; the x86 copies would only add ~5.9 MB to the APK.
            excludes += listOf(
                "lib/x86/libconscrypt_jni.so",
                "lib/x86_64/libconscrypt_jni.so",
            )
            // Deflate the two remaining bundled libraries in the APK instead of storing them
            // raw: libconscrypt_jni.so is ~4.6 MB of the download and compresses to about half.
            // They are extracted at install time (legacy packaging) and load from disk as usual.
            useLegacyPackaging = true
        }
        resources {
            // BouncyCastle (pulled in by kadb for wireless ADB pairing) ships ~1.2 MB of lookup
            // tables for the Picnic post-quantum signature scheme. Nothing in the app uses Picnic
            // (ADB pairing only uses SHA/AES-GCM/HKDF and X.509 certificate building), and the
            // files are only opened by that engine at runtime.
            excludes += listOf("org/bouncycastle/pqc/crypto/picnic/*")
        }
    }
}

androidComponents.onVariants { variant ->
    variant.outputs.forEach { output ->
        if (output is VariantOutputImpl) {
            output.outputFileName.set("LogFox-${output.versionName.get()}-${variant.name}.apk")
        }
    }
}

dependencies {
    implementation(projects.feature.notifications.api)
    implementation(projects.strings)
    implementation(projects.core.tea.android)
    implementation(projects.core.ui.base)
    implementation(projects.core.ui.dialog)
    implementation(projects.core.ui.preference)
    implementation(projects.core.ui.icons)
    implementation(projects.core.ui.compose.fragment)
    implementation(projects.core.ui.glide)
    implementation(projects.core.ui.view)
    implementation(projects.core.context)
    implementation(projects.core.logging)
    implementation(projects.core.nativelib)
    implementation(projects.core.di)
    implementation(projects.core.utils)
    implementation(projects.feature.navigation.api)

    implementation(projects.feature.database.impl)

    implementation(projects.feature.terminals.impl)

    implementation(projects.feature.preferences.impl)
    implementation(projects.feature.preferences.presentation)

    implementation(projects.feature.appsPicker.impl)
    implementation(projects.feature.appsPicker.presentation)

    implementation(projects.feature.export.impl)

    implementation(projects.feature.crashes.impl)
    implementation(projects.feature.crashes.presentation)

    implementation(projects.feature.dataviewer.impl)
    implementation(projects.feature.dataviewer.presentation)

    implementation(projects.feature.filters.impl)
    implementation(projects.feature.filters.presentation)

    implementation(projects.feature.logging.impl)
    implementation(projects.feature.logging.presentation)
    implementation(projects.feature.notes)

    implementation(projects.feature.recordings.impl)
    implementation(projects.feature.recordings.presentation)

    implementation(projects.feature.setup.impl)
    implementation(projects.feature.setup.presentation)

    implementation(libs.timber)
    implementation(libs.gson)
    implementation(libs.viewpump)
    implementation(libs.coil)

    implementation(libs.bundles.androidx)
    implementation(libs.material)

    implementation(libs.bundles.androidx.navigation)
    implementation(libs.androidx.hilt.navigation.fragment)

    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
}
