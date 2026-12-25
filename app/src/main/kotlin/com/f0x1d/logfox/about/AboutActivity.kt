package com.f0x1d.logfox.about

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import com.f0x1d.logfox.databinding.ActivityAboutBinding
import com.f0x1d.logfox.feature.strings.Strings
import dagger.hilt.android.AndroidEntryPoint
import timber.log.Timber

/**
 * «About»: the version, the upstream project and its license, what this fork adds and the
 * license of every third-party component the APK actually ships.
 *
 * A plain text page (no WebView): it has to follow the app theme, the font size and the language
 * like every other screen, and a WebView would need JS/network permissions to do less than a
 * `TextView` does. The license list is taken from `gradle/libs.versions.toml`, so it only names
 * libraries the build really depends on.
 */
@AndroidEntryPoint
class AboutActivity : AppCompatActivity() {

    private lateinit var binding: ActivityAboutBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        binding = ActivityAboutBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.aboutToolbar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }

        // targetSdk 36 draws edge-to-edge: the last line would sit under the gesture bar
        ViewCompat.setOnApplyWindowInsetsListener(binding.aboutContent) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.updatePadding(bottom = bars.bottom)
            insets
        }

        binding.aboutVersionText.text = getString(
            Strings.about_version,
            versionName(),
            versionCode(),
        )
    }

    private fun versionName(): String = runCatching {
        packageManager.getPackageInfo(packageName, 0).versionName
    }.getOrNull() ?: "?"

    @Suppress("DEPRECATION")
    private fun versionCode(): Int = runCatching {
        packageManager.getPackageInfo(packageName, 0).versionCode
    }.getOrElse { throwable ->
        Timber.w(throwable, "About: could not read the version code")
        0
    }
}
