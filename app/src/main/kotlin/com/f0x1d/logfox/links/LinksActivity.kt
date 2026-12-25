package com.f0x1d.logfox.links

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.f0x1d.logfox.core.context.toast
import com.f0x1d.logfox.databinding.ActivityLinksBinding
import com.f0x1d.logfox.feature.strings.Strings
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject

/**
 * «Links»: the URLs [LinkDetector] found in the log the app is already collecting, newest first.
 *
 * No accessibility service and no second logcat: [LinkEventStore] follows
 * [com.f0x1d.logfox.feature.logging.api.domain.GetLogsFlowUseCase], the very buffer the log
 * screen renders, and this screen only renders what the store collected. The screen owns no
 * state beyond the chip, so leaving and re-entering (or rotating) shows the same list.
 *
 * A tap opens the URL in whatever handles the scheme - the whole call is guarded, a device
 * without a browser must not crash the panel - and a long press copies it.
 */
@AndroidEntryPoint
class LinksActivity : AppCompatActivity() {

    @Inject
    lateinit var store: LinkEventStore

    private lateinit var binding: ActivityLinksBinding

    private val adapter = LinkEventAdapter(onClick = ::openLink, onLongClick = ::copyLink)

    private var mediaOnly = false

    private var lastEvents: List<LinkEvent> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // The chip group restores its checked chip from the view state on a rotation, but this
        // field did not: the chip showed "media" while the list was rendered unfiltered (or the
        // other way round). The screen only ever had this one bit of state, so it is saved like
        // the sibling chain screen does
        mediaOnly = savedInstanceState?.getBoolean(KEY_MEDIA_ONLY) ?: false

        binding = ActivityLinksBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // targetSdk 36 draws edge-to-edge: the last row would sit under the gesture bar
        ViewCompat.setOnApplyWindowInsetsListener(binding.linksList) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.updatePadding(bottom = bars.bottom)
            insets
        }

        binding.linksToolbar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }

        binding.linksList.layoutManager = LinearLayoutManager(this)
        binding.linksList.adapter = adapter

        binding.linksClear.setOnClickListener { store.clear() }

        binding.linksFilterGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            mediaOnly = checkedIds.firstOrNull() == binding.linksChipMedia.id

            render()
        }

        // No logcat of its own: this starts following the buffer the app already collects.
        // Idempotent, so a second visit changes nothing. Also started by the application when it
        // is wired up there - whichever comes first wins
        store.start()

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    store.events.collect { events ->
                        lastEvents = events

                        render()
                    }
                }
            }
        }
    }

    private fun render() {
        val media = lastEvents.count { event -> event.kind == LinkKind.MEDIA }

        val shown = if (mediaOnly) {
            lastEvents.filter { event -> event.kind == LinkKind.MEDIA }
        } else {
            lastEvents
        }

        // Newest first, like the DNS and HTTP captures: the store publishes it in that order
        adapter.submitList(shown)

        binding.linksEmpty.isVisible = shown.isEmpty()

        binding.linksStats.text = getString(Strings.links_stats, lastEvents.size, media, shown.size)
    }

    /**
     * Hands the URL to the system.
     *
     * `ACTION_VIEW` with an `http(s)` URL resolves to the browser - or to nothing at all on a
     * device without one, where `startActivity` throws [android.content.ActivityNotFoundException].
     * That is caught (and said out loud) instead of taking the app down.
     */
    private fun openLink(event: LinkEvent) {
        val opened = runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(event.url)))
        }.onFailure { throwable ->
            Timber.w(throwable, "Links: nothing could open a captured URL")
        }.isSuccess

        if (!opened) toast(Strings.links_open_failed)
    }

    private fun copyLink(event: LinkEvent) {
        val copied = runCatching {
            (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                .setPrimaryClip(ClipData.newPlainText("LogFox", event.url))
        }.isSuccess

        toast(if (copied) getString(Strings.links_copied) else getString(Strings.error, "clipboard"))
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)

        outState.putBoolean(KEY_MEDIA_ONLY, mediaOnly)
    }

    private companion object {
        /** [mediaOnly] across a re-created activity (see onCreate). */
        private const val KEY_MEDIA_ONLY = "logfox_links_media_only"
    }
}
