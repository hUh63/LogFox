package com.f0x1d.logfox.net.dns

import android.app.Activity
import android.content.Intent
import android.net.VpnService
import android.os.Bundle
import android.util.TypedValue
import android.widget.EditText
import android.widget.LinearLayout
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
import com.google.android.material.dialog.MaterialAlertDialogBuilder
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
 *
 * Rows are born with -1/null and get their owner patched in a moment later (the kernel lookup
 * runs on its own pool, see [DnsVpnService]): a row that shows "unknown app" for a few dozen
 * milliseconds and then the app is the normal, honest behaviour, not a failure.
 *
 * The watch list ([DnsWatchList]) is managed from the toolbar row: the dialog lists what is
 * watched, a tap removes one entry, "add" asks for a pattern. Matching itself happens in the
 * store (see [DnsEventStore.add]), so a row carries its "watched" flag from the moment it is
 * recorded and the "watched only" chip is just another filter over the same list.
 */
@AndroidEntryPoint
class DnsCaptureActivity : AppCompatActivity() {

    @Inject
    lateinit var eventStore: DnsEventStore

    @Inject
    lateinit var watchList: DnsWatchList

    private lateinit var binding: ActivityDnsCaptureBinding

    private val adapter = DnsEventAdapter()

    /** What the chip group selects; combined with the store below, off the UI thread. */
    private val filter = MutableStateFlow(DnsFilter.ALL)

    /**
     * The buttons and the empty-state text are driven by this.
     *
     * `STARTING` is the window between "start requested" and the tunnel being up: the service can
     * already cancel a capture that is still coming up, so stop must stay usable there - it is
     * enabled in both non-stopped states, and start is enabled in neither.
     */
    private var state = ToggleState.STOPPED

    private enum class ToggleState { STOPPED, STARTING, RUNNING }

    private enum class DnsFilter { ALL, AD, TRACKER, VIDEO, WATCHED }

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

        binding.toolbar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }

        binding.eventsList.layoutManager = LinearLayoutManager(this)
        binding.eventsList.adapter = adapter

        binding.startButton.setOnClickListener { requestConsentAndStart() }
        binding.stopButton.setOnClickListener { DnsVpnService.stop(this) }
        binding.clearButton.setOnClickListener { eventStore.clear() }
        binding.watchButton.setOnClickListener { showWatchDialog() }

        binding.filterGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            val checked = checkedIds.firstOrNull()

            filter.value = when (checked) {
                binding.chipAd.id -> DnsFilter.AD
                binding.chipTracker.id -> DnsFilter.TRACKER
                binding.chipVideo.id -> DnsFilter.VIDEO
                binding.chipWatched.id -> DnsFilter.WATCHED
                else -> DnsFilter.ALL
            }
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    // The filter, the reversal and the three counts over up to 5000 events used
                    // to run on the main thread on every 250 ms tick (and once more per chip
                    // change). The store now publishes newest first, so there is nothing to
                    // reverse, and the rest happens on a Default dispatcher
                    combine(eventStore.events, filter) { events, selected ->
                        Rows(
                            events = when (selected) {
                                DnsFilter.ALL -> events
                                DnsFilter.WATCHED -> events.filter { event -> event.watched }
                                DnsFilter.AD -> events.filter { event -> event.category == DnsCategory.AD }
                                DnsFilter.TRACKER ->
                                    events.filter { event -> event.category == DnsCategory.TRACKER }
                                DnsFilter.VIDEO -> events.filter { event -> event.category == DnsCategory.VIDEO }
                            },
                            stats = eventStore.stats(),
                            top = eventStore.domainStats(limit = TOP_DOMAINS),
                        )
                    }.flowOn(Dispatchers.Default).collect { rows -> render(rows) }
                }

                launch {
                    combine(DnsVpnService.running, DnsVpnService.starting) { running, starting ->
                        when {
                            running -> ToggleState.RUNNING
                            starting -> ToggleState.STARTING
                            else -> ToggleState.STOPPED
                        }
                    }.collect { next -> renderState(next) }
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

        val top = if (rows.top.isEmpty()) {
            getString(Strings.dns_capture_top_empty)
        } else {
            rows.top.joinToString(", ") { stat -> "${stat.domain} (${stat.count})" }
        }

        // Two lines in one TextView: the per-category counters (as before) and what the watch
        // list and the aggregation know. Both are computed in the store, not from the list here
        binding.statsText.text = buildString {
            append(
                getString(
                    Strings.dns_capture_stats,
                    rows.stats.total,
                    rows.stats.ad,
                    rows.stats.tracker,
                    rows.stats.video,
                ),
            )

            append('\n')

            append(
                getString(
                    Strings.dns_capture_stats_watch,
                    rows.stats.watched,
                    rows.stats.domains,
                    top,
                ),
            )
        }

        renderEmpty()
    }

    /**
     * What the list shows: the (optionally filtered) events, the counters of the store and the
     * busiest names of the ring.
     */
    private class Rows(
        val events: List<DnsEvent>,
        val stats: DnsEventStore.Stats,
        val top: List<DnsEventStore.DomainStat>,
    )

    /**
     * An empty list has three very different reasons, and saying which one it is is the
     * difference between "nothing is captured because nothing is running", "the tunnel is up and
     * this device is quiet" and "this device is not quiet, just not in this category".
     */
    private fun renderEmpty() {
        val empty = adapter.itemCount == 0

        binding.emptyText.isVisible = empty

        if (!empty) return

        binding.emptyText.setText(
            when {
                state == ToggleState.STOPPED -> Strings.dns_capture_empty_idle
                filter.value == DnsFilter.WATCHED -> Strings.dns_capture_empty_watched
                filter.value != DnsFilter.ALL -> Strings.dns_capture_empty_filter
                else -> Strings.dns_capture_empty
            },
        )
    }

    private fun renderState(next: ToggleState) {
        state = next

        // A capture that is still coming up is a running capture as far as the buttons go: the
        // service can cancel it, so the stop button has to stay usable
        val active = next != ToggleState.STOPPED

        binding.startButton.isEnabled = !active
        binding.stopButton.isEnabled = active

        binding.stateText.setText(
            when (next) {
                ToggleState.RUNNING -> Strings.dns_capture_state_running
                ToggleState.STARTING -> Strings.dns_capture_state_starting
                ToggleState.STOPPED -> Strings.dns_capture_state_stopped
            },
        )

        // The wording of the empty state depends on the tunnel, so it has to follow the state
        renderEmpty()
    }

    // ------------------------------------------------------------------ watch list

    /**
     * The manage dialog: what is watched, tap to remove, "add" to type a new pattern.
     *
     * It re-opens itself after every change instead of keeping a snapshot: the list lives in
     * [DnsWatchList] (and on disk), the dialog is only a view of it.
     */
    private fun showWatchDialog() {
        // Read once: the list cannot change under this dialog from anywhere else
        val entries = watchList.entries.value

        val builder = MaterialAlertDialogBuilder(this)
            .setTitle(Strings.dns_watch_title)
            .setPositiveButton(Strings.dns_watch_add) { _, _ -> showWatchAddDialog() }
            .setNeutralButton(Strings.dns_watch_clear) { _, _ -> watchList.clear() }
            .setNegativeButton(android.R.string.cancel, null)

        if (entries.isEmpty()) {
            builder.setMessage(Strings.dns_watch_empty)
        } else {
            builder.setItems(entries.map { entry -> entry.label }.toTypedArray()) { _, which ->
                val entry = entries.getOrNull(which) ?: return@setItems

                if (watchList.remove(entry)) toast(getString(Strings.dns_watch_removed, entry.label))

                showWatchDialog()
            }
        }

        builder.show()
    }

    /** Asks for one pattern. The input is a plain EditText built in code: no extra layout. */
    private fun showWatchAddDialog() {
        val input = EditText(this).apply {
            hint = getString(Strings.dns_watch_add_hint)
            setSingleLine(true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        }

        val density = resources.displayMetrics.density
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((20 * density).toInt(), (8 * density).toInt(), (20 * density).toInt(), 0)
            addView(
                input,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
        }

        MaterialAlertDialogBuilder(this)
            .setTitle(Strings.dns_watch_title)
            .setView(container)
            .setPositiveButton(Strings.dns_watch_add) { _, _ ->
                val text = input.text?.toString().orEmpty()

                if (watchList.add(text)) {
                    toast(getString(Strings.dns_watch_added, text.trim()))
                } else {
                    // Two different reasons for a no: the text is not a pattern, or the list is
                    // full. Saying which one it was is the whole point of the message
                    val full = watchList.entries.value.size >= DnsWatchList.MAX_ENTRIES

                    toast(
                        if (full) {
                            getString(Strings.dns_watch_limit, DnsWatchList.MAX_ENTRIES)
                        } else {
                            getString(Strings.dns_watch_invalid)
                        },
                    )
                }

                showWatchDialog()
            }
            .setNegativeButton(android.R.string.cancel) { _, _ -> showWatchDialog() }
            .show()
    }

    private companion object {
        /** How many names the "top" summary on the stats line shows. */
        const val TOP_DOMAINS = 3
    }
}
