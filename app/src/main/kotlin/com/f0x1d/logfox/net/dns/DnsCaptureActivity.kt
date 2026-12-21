package com.f0x1d.logfox.net.dns

import android.app.Activity
import android.content.Intent
import android.net.VpnService
import android.os.Bundle
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.f0x1d.logfox.core.context.toast
import com.f0x1d.logfox.databinding.ActivityDnsCaptureBinding
import com.f0x1d.logfox.feature.strings.Strings
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject

/**
 * Screen of the DNS-only capture: start/stop the tunnel and watch what the apps on this device
 * are looking up.
 *
 * The screen owns no state of its own beyond the list filter: everything it shows comes from
 * [DnsEventStore] and from whether [DnsVpnService] is up, so leaving and re-entering the page (or
 * rotating it) shows the same capture instead of an empty list.
 */
@AndroidEntryPoint
class DnsCaptureActivity : AppCompatActivity() {

    @Inject
    lateinit var eventStore: DnsEventStore

    private lateinit var binding: ActivityDnsCaptureBinding

    private val adapter = DnsEventAdapter()

    private var selectedCategory: DnsCategory? = null

    private var lastEvents: List<DnsEvent> = emptyList()

    private val vpnConsentLauncher: ActivityResultLauncher<Intent> =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == Activity.RESULT_OK) {
                startCapture()
            } else {
                toast(Strings.dns_capture_denied)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        binding = ActivityDnsCaptureBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.toolbar.setNavigationOnClickListener { finish() }

        binding.eventsList.layoutManager = LinearLayoutManager(this)
        binding.eventsList.adapter = adapter

        binding.startButton.setOnClickListener { requestConsentAndStart() }
        binding.stopButton.setOnClickListener { DnsVpnService.stop(this) }
        binding.clearButton.setOnClickListener { eventStore.clear() }

        binding.filterGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            val checked = checkedIds.firstOrNull()

            selectedCategory = when (checked) {
                binding.chipAd.id -> DnsCategory.AD
                binding.chipTracker.id -> DnsCategory.TRACKER
                binding.chipVideo.id -> DnsCategory.VIDEO
                else -> null
            }

            render()
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    eventStore.events.collect { events ->
                        lastEvents = events

                        render()
                    }
                }

                launch {
                    DnsVpnService.running.collect { running -> renderRunning(running) }
                }
            }
        }
    }

    /**
     * `VpnService.prepare()` returns null when the consent is already on file, and the consent
     * dialog intent otherwise - the tunnel may only be started after it came back with RESULT_OK.
     */
    private fun requestConsentAndStart() {
        val consent = runCatching { VpnService.prepare(this) }.getOrNull()

        if (consent == null) {
            startCapture()
        } else {
            vpnConsentLauncher.launch(consent)
        }
    }

    private fun startCapture() {
        runCatching { DnsVpnService.start(this) }
            .onFailure {
                Timber.w(it, "could not start the DNS capture service")

                toast(getString(Strings.dns_capture_start_failed))
            }
    }

    private fun render() {
        val category = selectedCategory
        val shown = if (category == null) lastEvents else lastEvents.filter { it.category == category }

        adapter.submitList(shown.asReversed().toList())

        binding.emptyText.isVisible = shown.isEmpty()

        binding.statsText.text = getString(
            Strings.dns_capture_stats,
            lastEvents.size,
            lastEvents.count { it.category == DnsCategory.AD },
            lastEvents.count { it.category == DnsCategory.TRACKER },
            lastEvents.count { it.category == DnsCategory.VIDEO },
        )
    }

    private fun renderRunning(running: Boolean) {
        binding.startButton.isEnabled = !running
        binding.stopButton.isEnabled = running
        binding.stateText.setText(
            if (running) Strings.dns_capture_state_running else Strings.dns_capture_state_stopped,
        )
    }
}
