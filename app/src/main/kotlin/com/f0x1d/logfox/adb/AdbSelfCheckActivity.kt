package com.f0x1d.logfox.adb

import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import com.f0x1d.logfox.databinding.ActivityAdbSelfcheckBinding
import com.f0x1d.logfox.feature.strings.Strings
import com.f0x1d.logfox.feature.terminals.api.adb.AdbConnectionController
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * The screen behind «ADB self-check»: runs [AdbStartupCheck] on demand and shows *why* the
 * wireless link is not usable, instead of leaving the user with an empty log list.
 *
 * It is the manual counterpart of the check [AdbSetupActivity] runs when it is opened: this one
 * can be opened from anywhere (the logs menu) and it repeats the discovery as often as the user
 * wants. The result text names the four situations the check can tell apart - no network,
 * wireless debugging off, no paired device, scan timed out - plus the discovered devices when
 * there are any.
 */
@AndroidEntryPoint
class AdbSelfCheckActivity : AppCompatActivity() {

    @Inject
    lateinit var adbStartupCheck: AdbStartupCheck

    @Inject
    lateinit var adbConnectionController: AdbConnectionController

    private lateinit var binding: ActivityAdbSelfcheckBinding

    private var job: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        binding = ActivityAdbSelfcheckBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.adbSelfcheckScroll) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.updatePadding(bottom = bars.bottom)
            insets
        }

        binding.adbSelfcheckToolbar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }

        binding.adbSelfcheckRescan.setOnClickListener { check() }
        binding.adbSelfcheckSetup.setOnClickListener {
            runCatching { startActivity(Intent(this, AdbSetupActivity::class.java)) }
        }

        showSavedAddress()

        check()
    }

    private fun showSavedAddress() {
        val status = adbConnectionController.status.value

        binding.adbSelfcheckDetail.text = buildString {
            if (status.host.isBlank() || status.port <= 0) {
                append(getString(Strings.adb_startup_saved_address_empty))
            } else {
                append(getString(Strings.adb_startup_saved_address, status.host, status.port))
            }

            append('\n')

            append(
                getString(
                    Strings.adb_startup_diag_paired,
                    getString(
                        if (status.paired) {
                            Strings.adb_startup_diag_paired_yes
                        } else {
                            Strings.adb_startup_diag_paired_no
                        },
                    ),
                ),
            )
        }
    }

    private fun check() {
        if (job?.isActive == true) return

        binding.adbSelfcheckState.setText(Strings.adb_startup_checking)
        binding.adbSelfcheckDevices.text = ""

        setButtonsEnabled(false)

        job = lifecycleScope.launch {
            val result = adbStartupCheck.run()

            binding.adbSelfcheckState.text = describe(result)

            setButtonsEnabled(true)
        }
    }

    private fun describe(result: AdbStartupResult): String = when (result) {
        is AdbStartupResult.Ready ->
            getString(Strings.adb_startup_ready, result.host, result.port)

        is AdbStartupResult.PortUpdated ->
            getString(Strings.adb_startup_port_updated, result.host, result.newPort, result.oldPort)

        AdbStartupResult.NeedPairing -> getString(Strings.adb_startup_need_pairing)

        AdbStartupResult.DebugOff -> getString(Strings.adb_startup_debug_off)

        is AdbStartupResult.NotReachable -> describeFailure(result)
    }

    private fun describeFailure(result: AdbStartupResult.NotReachable): String {
        val head = when (result.reason) {
            AdbStartupReason.NOT_CONFIGURED -> getString(Strings.adb_startup_no_address)
            AdbStartupReason.NO_NETWORK -> getString(Strings.adb_startup_no_network)
            AdbStartupReason.WIRELESS_DEBUGGING_OFF -> getString(Strings.adb_startup_debug_off)
            AdbStartupReason.NO_PAIRED_DEVICE -> getString(Strings.adb_startup_need_pairing)
            AdbStartupReason.SCAN_TIMEOUT -> getString(Strings.adb_startup_scan_timeout)
            AdbStartupReason.SCAN_FAILED -> getString(Strings.adb_startup_scan_failed, result.detail.orEmpty())
            AdbStartupReason.CONNECT_FAILED ->
                getString(Strings.adb_startup_connect_failed, result.detail.orEmpty())
        }

        val detail = result.detail

        return if (detail.isNullOrBlank() ||
            result.reason == AdbStartupReason.SCAN_FAILED ||
            result.reason == AdbStartupReason.CONNECT_FAILED
        ) {
            head
        } else {
            head + "\n" + getString(Strings.adb_startup_detail, detail)
        }
    }

    private fun setButtonsEnabled(enabled: Boolean) {
        binding.adbSelfcheckRescan.isEnabled = enabled
        binding.adbSelfcheckSetup.isEnabled = enabled
    }
}
