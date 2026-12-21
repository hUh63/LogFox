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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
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

    /** What the chip group selects; combined with the store below, off the UI thread. */
    private val category = MutableStateFlow<DnsCategory?>(null)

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

            category.value = when (checked) {
                binding.chipAd.id -> DnsCategory.AD
                binding.chipTracker.id -> DnsCategory.TRACKER
                binding.chipVideo.id -> DnsCategory.VIDEO
                else -> null
            }
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    // The filter, the reversal and the three counts over up to 5000 events used
                    // to run on the main thread on every 250 ms tick (and once more per chip
                    // change). The store now publishes newest first, so there is nothing to
                    // reverse, and the rest happens on a Default dispatcher
                    combine(eventStore.events, category) { events, selected ->
                        Rows(
                            events = if (selected == null) {
                                events
                            } else {
                                events.filter { event -> event.category == selected }
                            },
                            stats = eventStore.stats(),
                        )
                    }.flowOn(Dispatchers.Default).collect { rows -> render(rows) }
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

    private fun render(rows: Rows) {
        adapter.submitList(rows.events)

        binding.emptyText.isVisible = rows.events.isEmpty()

        binding.statsText.text = getString(
            Strings.dns_capture_stats,
            rows.stats.total,
            rows.stats.ad,
            rows.stats.tracker,
            rows.stats.video,
        )
    }

    /** What the list shows: the (optionally filtered) events and the counters of the store. */
    private class Rows(val events: List<DnsEvent>, val stats: DnsEventStore.Stats)

    private fun renderRunning(running: Boolean) {
        binding.startButton.isEnabled = !running
        binding.stopButton.isEnabled = running
        binding.stateText.setText(
            if (running) Strings.dns_capture_state_running else Strings.dns_capture_state_stopped,
        )
    }
}
