package com.f0x1d.logfox.devinfo

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import com.f0x1d.logfox.core.context.shareIntent
import com.f0x1d.logfox.core.context.toast
import com.f0x1d.logfox.databinding.ActivityDeviceInfoBinding
import com.f0x1d.logfox.feature.crashes.api.diagnosis.DeviceSnapshot
import com.f0x1d.logfox.feature.strings.Strings
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * «Device info»: the permission-free device snapshot as text, with "copy all" and "share".
 *
 * The data comes from [DeviceSnapshot], the same collector the crash diagnosis report uses, so
 * the two can never disagree about what "Android version" or "runtime memory" means. Everything
 * it collects is readable by any app: `Build.*`, `ActivityManager.MemoryInfo`, `StatFs`, the
 * display metrics, the sticky battery broadcast and `/proc/version`. No root, no Shizuku, no
 * permission, nothing leaves the device (the copy/share buttons hand the text to whatever app
 * the *user* picks).
 *
 * Collecting reads `/proc/version` and runs `StatFs`, so it happens on the IO dispatcher; the
 * screen renders the "collecting…" placeholder until it comes back.
 */
@AndroidEntryPoint
class DeviceInfoActivity : AppCompatActivity() {

    private lateinit var binding: ActivityDeviceInfoBinding

    /**
     * The text that was rendered.
     *
     * Copy and share use this exact string instead of collecting again: free memory, uptime and
     * the battery level move, and a shared snippet that differs from what the screen shows
     * looks like a bug.
     */
    private var snapshotText: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        binding = ActivityDeviceInfoBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.devinfoToolbar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }

        // targetSdk 36 draws edge-to-edge: the buttons would sit under the gesture bar
        ViewCompat.setOnApplyWindowInsetsListener(binding.devinfoContent) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.updatePadding(bottom = bars.bottom)
            insets
        }

        binding.devinfoText.text = getString(Strings.devinfo_collecting)
        binding.devinfoCopy.isEnabled = false
        binding.devinfoShare.isEnabled = false

        binding.devinfoCopy.setOnClickListener { copyAll() }
        binding.devinfoShare.setOnClickListener { shareAll() }

        lifecycleScope.launch {
            val text = try {
                withContext(Dispatchers.IO) { collectText() }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (throwable: Throwable) {
                Timber.w(throwable, "Device info: collecting the snapshot failed")
                getString(Strings.error, throwable.localizedMessage ?: throwable.javaClass.simpleName)
            }

            snapshotText = text
            binding.devinfoText.text = text
            binding.devinfoCopy.isEnabled = true
            binding.devinfoShare.isEnabled = true
        }
    }

    /**
     * The whole screen content as text: the root line, the note about what the root check does,
     * then one `label: value` row per snapshot entry.
     *
     * Built on the IO thread (see [collectText] callers), so no `withContext(Main)` is needed for
     * `getString`: resources are readable from any thread.
     */
    @Suppress("DEPRECATION")
    private fun collectText(): String {
        val appVersion = runCatching {
            val packageInfo = packageManager.getPackageInfo(packageName, 0)

            "${packageInfo.versionName ?: "?"} (${packageInfo.versionCode})"
        }.getOrNull()

        val snapshot = DeviceSnapshot.collect(
            context = this,
            appVersion = appVersion,
        )

        val suPath = DeviceRootStatus.suPath()

        return buildString {
            append(getString(Strings.devinfo_root_label)).append(": ")
            if (suPath != null) {
                append(getString(Strings.devinfo_root_detected, suPath))
            } else {
                append(getString(Strings.devinfo_root_not_detected))
            }
            append('\n')
            append(getString(Strings.devinfo_root_note))
            append("\n\n")

            snapshot.entries().forEach { (key, value) ->
                append(key).append(": ").append(value).append('\n')
            }
        }
    }

    private fun copyAll() {
        if (snapshotText.isEmpty()) return

        val copied = runCatching {
            (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                .setPrimaryClip(ClipData.newPlainText("LogFox", snapshotText))
        }.isSuccess

        if (copied) toast(Strings.devinfo_copied)
    }

    private fun shareAll() {
        if (snapshotText.isEmpty()) return

        shareIntent(snapshotText)
    }
}
