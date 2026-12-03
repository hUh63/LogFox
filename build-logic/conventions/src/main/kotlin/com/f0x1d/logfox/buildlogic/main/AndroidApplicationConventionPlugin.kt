package com.f0x1d.logfox.buildlogic.main

import com.android.build.api.dsl.ApplicationExtension
import com.f0x1d.logfox.buildlogic.extensions.configureKotlinAndroid
import com.f0x1d.logfox.buildlogic.extensions.pluginId
import com.f0x1d.logfox.buildlogic.extensions.version
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.kotlin.dsl.configure

class AndroidApplicationConventionPlugin : Plugin<Project> {
    override fun apply(target: Project) = with(target) {
        with(pluginManager) {
            apply(pluginId("android-application"))
        }

        // R8's full optimization is able to remove or merge classes that are only reached
        // through reflection (Hilt, Room, Gson). When that happens the process dies on the very
        // first frame with a LinkageError and the user only sees "the app closes when I tap the
        // icon". Minification stays available, but off by default so a release build behaves
        // like the debug build that has always installed and opened.
        val minifyEnabled = providers.gradleProperty("logfox.minify").orNull?.toBoolean() ?: false

        extensions.configure<ApplicationExtension> {
            configureKotlinAndroid(this)

            defaultConfig {
                targetSdk = version("targetSdk")

                val releaseSigningConfigName = "release"
                val keyStoreFile = file("keystore/main.jks")
                val keyStorePropertiesFile = file("keystore/keystore.properties")
                val keyStoreProperties = java.util.Properties().apply {
                    if (keyStorePropertiesFile.exists()) {
                        keyStorePropertiesFile.inputStream().use { load(it) }
                    }
                }

                if (keyStoreFile.exists()) {
                    signingConfigs {
                        create(releaseSigningConfigName) {
                            storeFile = keyStoreFile
                            storePassword = System.getenv("KEY_STORE_PASSWORD")
                                ?: keyStoreProperties.getProperty("storePassword")
                            keyAlias = System.getenv("ALIAS")
                                ?: keyStoreProperties.getProperty("keyAlias")
                            keyPassword = System.getenv("KEY_PASSWORD")
                                ?: keyStoreProperties.getProperty("keyPassword")
                        }
                    }
                }

                buildTypes {
                    release {
                        isMinifyEnabled = minifyEnabled
                        isShrinkResources = minifyEnabled

                        if (keyStoreFile.exists()) {
                            signingConfig = signingConfigs.getByName(releaseSigningConfigName)
                        }

                        proguardFiles(
                            getDefaultProguardFile("proguard-android-optimize.txt"),
                            "proguard-rules.pro",
                        )
                    }

                    debug {
                        applicationIdSuffix = ".debug"
                    }
                }
            }

            buildFeatures {
                buildConfig = true
            }

            dependenciesInfo {
                // https://gitlab.com/IzzyOnDroid/repo/-/issues/569#note_1997934495
                includeInApk = false
                includeInBundle = false
            }
        }
    }
}
