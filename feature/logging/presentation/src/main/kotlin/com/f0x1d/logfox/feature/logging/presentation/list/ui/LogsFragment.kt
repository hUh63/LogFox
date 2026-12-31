package com.f0x1d.logfox.feature.logging.presentation.list.ui

import android.content.DialogInterface
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.os.bundleOf
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.fragment.app.viewModels
import androidx.lifecycle.lifecycleScope
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.f0x1d.logfox.core.context.isHorizontalOrientation
import com.f0x1d.logfox.core.context.shareUriIntent
import com.f0x1d.logfox.core.copy.copyText
import com.f0x1d.logfox.core.tea.BaseStoreFragment
import com.f0x1d.logfox.core.ui.icons.Icons
import com.f0x1d.logfox.core.ui.view.invalidateNavigationButton
import com.f0x1d.logfox.core.ui.view.setClickListenerOn
import com.f0x1d.logfox.core.ui.view.setupCloseButton
import com.f0x1d.logfox.feature.filters.api.model.UserFilter
import com.f0x1d.logfox.feature.logging.api.model.ExportLogsFormat
import com.f0x1d.logfox.feature.logging.api.model.ExportLogsOptions
import com.f0x1d.logfox.feature.logging.api.model.LogLevel
import com.f0x1d.logfox.feature.logging.api.presentation.LoggingServiceDelegate
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayFilter
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayUseCase
import com.f0x1d.logfox.feature.logging.presentation.R
import com.f0x1d.logfox.feature.logging.presentation.databinding.FragmentLogsBinding
import com.f0x1d.logfox.feature.logging.presentation.databinding.DialogExportOptionsBinding
import com.f0x1d.logfox.feature.logging.presentation.list.LogLevelPresets
import com.f0x1d.logfox.feature.logging.presentation.list.LogsCommand
import com.f0x1d.logfox.feature.logging.presentation.list.LogsSideEffect
import com.f0x1d.logfox.feature.logging.presentation.list.LogsState
import com.f0x1d.logfox.feature.logging.presentation.list.LogsViewModel
import com.f0x1d.logfox.feature.logging.presentation.list.LogsViewState
import com.f0x1d.logfox.feature.logging.presentation.list.adapter.LogsAdapter
import com.f0x1d.logfox.feature.logging.presentation.list.model.LogLineItem
import com.f0x1d.logfox.feature.logging.presentation.overlay.OverlayLogService
import com.f0x1d.logfox.feature.navigation.api.Directions
import com.f0x1d.logfox.core.ui.dialog.showEditTextDialog
import com.f0x1d.logfox.feature.notes.domain.AddLogNoteUseCase
import com.f0x1d.logfox.feature.notes.domain.LogNoteSource
import com.f0x1d.logfox.feature.strings.Plurals
import com.f0x1d.logfox.feature.strings.Strings
import com.google.android.material.chip.Chip
import com.google.android.material.snackbar.Snackbar
import dagger.hilt.android.AndroidEntryPoint
import dev.chrisbanes.insetter.applyInsetter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.f0x1d.logfox.feature.logging.presentation.list.LogSearchMode
import java.util.Locale
import javax.inject.Inject

@AndroidEntryPoint
internal class LogsFragment :
    BaseStoreFragment<
        FragmentLogsBinding,
        LogsViewState,
        LogsState,
        LogsCommand,
        LogsSideEffect,
        LogsViewModel,
        >() {

    override val viewModel by viewModels<LogsViewModel>()

    @Inject
    internal lateinit var addLogNoteUseCase: AddLogNoteUseCase

    @Inject
    internal lateinit var loggingServiceDelegate: LoggingServiceDelegate

    @Inject
    internal lateinit var virtualDisplayUseCase: VirtualDisplayUseCase

    private var lastLevelFilters: Set<LogLevel>? = null

    /**
     * Whether the list should follow new rows.
     *
     * Tracked explicitly instead of asking `canScrollVertically(1)` on every refresh tick: the
     * answer of a view that has not been laid out yet ("this list cannot scroll") depends on
     * whether the first render happens before or after the first layout pass, so the follow
     * state was inferred from timing. The flag lives on the fragment and therefore survives the
     * recreation of the view, which is exactly when it matters.
     */
    private var followTail: Boolean = true

    /**
     * Buffer session counter (`LogsState.appendedTotal`) as sampled while the list was following
     * the tail.
     *
     * The "N new lines" chip is the difference between the current counter and this sample, so it
     * tells the user how much they are missing instead of silently holding it back - and it stays
     * exact while the buffer is at its limit and drops old lines (counting the rendered rows
     * capped the chip at the buffer size: a full 40k buffer showed "40000 new lines" forever).
     */
    private var followedAppendedTotal: Long = 0L

    /** Buffer session generation that [followedAppendedTotal] belongs to. */
    private var followedSessionGeneration: Long = 0L

    /**
     * Newest rendered line id of the previous frame.
     *
     * This, not `adapter.itemCount`, decides whether a new frame needs to scroll: once the
     * buffer is full every tick appends and evicts the same number of rows, so the item count
     * stays constant while the last row keeps changing. Comparing counts therefore concluded
     * "nothing changed" forever, and the list silently stopped following the tail after a few
     * seconds on a busy device (and notably after returning from the background).
     */
    private var lastRenderedLastId: Long = -1L

    /** Last count rendered into the "N new lines" chip (-1 = nothing rendered yet). */
    private var lastNewLogsCount: Long = -1L

    /**
     * Id of the newest *rendered* row at the moment the list last followed the tail.
     *
     * The unread chip counts rows the list would actually show above this id. Counting the raw
     * buffer counter instead (every appended line, visible or not) made the chip count up while
     * a filter hid all new lines - with "only credentials & hashes" almost every line is
     * filtered out, so the chip said "N new lines" forever and tapping it jumped to a tail that
     * looked exactly like before: the newest matching line never appeared to change.
     */
    private var followedLastVisibleId: Long = -1L

    /** Inputs of the last rendered level-filter summary; see processQueryAndFilters. */
    private var lastSummaryLevels: Set<LogLevel>? = null
    private var lastSummaryCount: Int = -1

    /** When the count-only part of the summary was last refreshed (throttled, see above). */
    private var lastSummaryUpdateAt: Long = 0L

    /** Inputs of the last rendered toolbar subtitle and placeholder text. */
    private var lastSubtitleQuery: String? = null

    /**
     * The whole filter list, not just its size: two different filter sets of the same length
     * (or a filter edited in place) produced the same subtitle.
     */
    private var lastSubtitleFilters: List<UserFilter>? = null

    /** The search mode the subtitle was built with (it is shown as a `-` / `re:` prefix). */
    private var lastSubtitleSearchMode: LogSearchMode? = null

    /** The quick filter ("only this tag / PID / package") label shown in the subtitle. */
    private var lastSubtitleQuickLabel: String? = null
    private var lastPlaceholderText: Int = 0

    /** Filter the window on the virtual display is showing; null until one is mirrored. */
    private var mirroredFilter: VirtualDisplayFilter? = null
    private var mirrorFilterJob: Job? = null

    /** Inputs of the last mirrored filter, compared as plain values on every render. */
    private var lastMirrorLevels: Set<LogLevel> = emptySet()
    private var lastMirrorQuery: String? = null
    private var lastMirrorCaseSensitive = true

    /** Bottom padding the list had before the selection bar existed (-1 = not measured yet) */
    private var recyclerBaseBottomPadding = -1

    /**
     * Resolved on every access on purpose. The fragment view can be re-created (switching
     * the service backend does exactly that) while the fragment instance survives; a
     * `by lazy` list would keep pointing at the destroyed views, so the buttons the user
     * actually sees had no click listener and could not be selected anymore.
     */
    /**
     * The level chips, resolved once per view.
     *
     * render() walks them on every refresh tick; building the list (and the seven pairs) each
     * time was pure allocation.
     */
    private var levelButtonsCache: List<Pair<Chip, LogLevel>>? = null

    /**
     * Last values applied to the toolbar/selection widgets.
     *
     * render() runs a few times per second, and setting the same menu title, icon or visibility
     * again still walks the toolbar's layout/invalidation path. They are only re-applied when the
     * rendered state actually differs. Nullable so the first render after a view is (re)created
     * always applies it - the menu and the FAB belong to that view.
     */
    /**
     * Last level-filtered row list, reused while its three inputs are unchanged.
     *
     * With a level chip active, every refresh tick used to rebuild the whole table on the main
     * thread and hand the adapter a *new* list instance - which defeated the adapter's identity
     * fast path and added a full copy plus an overlap scan on top. Indexed by the source list, the
     * level set and the selection, which is everything the result depends on.
     */
    private var lastRenderedPaused: Boolean? = null

    /** Last menu state / window flag applied; re-applying every tick relaid out the UI. */
    private var lastRenderedQuickFilters: Boolean? = null
    private var lastRenderedKeepScreenOn: Boolean? = null
    private var lastRenderedSelecting: Boolean? = null
    private var lastRenderedSelectedCount: Int = -1

    /**
     * Memoised quick filter label: the label is rebuilt from getString + concatenation on every
     * render tick (hundreds per second on a busy device) although the three inputs change only
     * when the user sets or clears a quick filter. [quickLabelReady] because the label itself can
     * legitimately be null.
     */
    private var quickLabelReady = false
    private var quickLabelTag: String? = null
    private var quickLabelPid: Int? = null
    private var quickLabelPackage: String? = null
    private var quickLabelCache: String? = null

    /**
     * What the export options dialog picked last.
     *
     * Lives on the fragment (not in the store): the dialog is a view concern and the choice has
     * to survive only until the picker returns the URI, which happens in this same instance.
     * The chosen options travel with the command, so the reducer never has to hold UI state.
     */
    private var exportOptions: ExportLogsOptions = ExportLogsOptions()

    /** The indeterminate "exporting…" bar; also the flag telling whether an export is running. */
    private var exportInProgressSnackbar: Snackbar? = null

    private fun levelButtons(): List<Pair<Chip, LogLevel>> = levelButtonsCache ?: listOf(
        binding.levelV to LogLevel.VERBOSE,
        binding.levelD to LogLevel.DEBUG,
        binding.levelI to LogLevel.INFO,
        binding.levelW to LogLevel.WARNING,
        binding.levelE to LogLevel.ERROR,
        binding.levelF to LogLevel.FATAL,
        binding.levelS to LogLevel.SILENT,
    ).also { levelButtonsCache = it }

    /**
     * "Errors+" preset: everything that is worth looking at when something went wrong.
     *
     * Most real debugging sessions start here, and picking three chips by hand (and then
     * remembering to drop them again) was the most repeated gesture in the screen.
     */
    private val errorLevels = LogLevelPresets.ERRORS

    private val adapter by lazy {
        LogsAdapter(
            onClick = { item ->
                send(LogsCommand.ItemClicked(item.logLineId))
            },
            onSelectClick = { item ->
                send(LogsCommand.SelectLine(item.logLineId, true))
            },
            onCopyClick = { item ->
                send(LogsCommand.CopyLog(item.logLineId))
            },
            onShareClick = { item ->
                send(LogsCommand.ShareLog(item.logLineId))
            },
            onCreateFilterClick = { item ->
                send(LogsCommand.CreateFilterFromLog(item.logLineId))
            },
            onAddNoteClick = { item ->
                addNote(item)
            },
            onOnlyTagClick = { item ->
                // "Show me only this tag": the reducer makes the three quick filters mutually
                // exclusive, so applying one clears the others
                if (item.tag.isNotEmpty()) send(LogsCommand.ApplyQuickFilter(tag = item.tag))
            },
            onOnlyPidClick = { item ->
                item.pid.toIntOrNull()?.let { pid -> send(LogsCommand.ApplyQuickFilter(pid = pid)) }
            },
            onOnlyPackageClick = { item ->
                item.packageName?.takeIf { it.isNotEmpty() }
                    ?.let { packageName -> send(LogsCommand.ApplyQuickFilter(packageName = packageName)) }
            },
        )
    }

    private val clearSelectionOnBackPressedCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            send(LogsCommand.ClearSelection)
        }
    }

    private val exportLogsLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("*/*"),
    ) { uri ->
        if (uri != null) {
            // The write starts as soon as the picker returns: from here on the screen shows
            // "exporting" and both export entries are disabled until the result arrives
            showExportInProgress()
            send(LogsCommand.ExportSelectedTo(uri = uri, options = exportOptions))
        }
    }

    private val saveCurrentLogsLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("*/*"),
    ) { uri ->
        if (uri != null) {
            showExportInProgress()
            send(LogsCommand.SaveCurrentLogsTo(uri = uri, options = exportOptions))
        }
    }

    override fun inflateBinding(inflater: LayoutInflater, container: ViewGroup?) = FragmentLogsBinding.inflate(inflater, container, false)

    override fun FragmentLogsBinding.onViewCreated(view: View, savedInstanceState: Bundle?) {
        // A re-created view must not replay the "levels applied" toast that belonged to the
        // previous view: forgetting the last rendered level set makes the first render a no-op
        // for the change checks (the summary/chips are still rendered unconditionally)
        lastLevelFilters = null

        // A new view also has empty summary/chip widgets: reset the "already rendered"
        // bookkeeping, otherwise the idempotence checks would skip the first render and the
        // level summary / unread chip would stay blank
        lastSummaryLevels = null
        lastSummaryCount = -1
        lastNewLogsCount = -1L
        followedAppendedTotal = 0L
        followedLastVisibleId = -1L
        followedSessionGeneration = viewModel.domainState.value.sessionGeneration
        lastSubtitleQuery = null
        lastSubtitleFilters = null
        lastSubtitleSearchMode = null
        lastSubtitleQuickLabel = null
        lastPlaceholderText = 0
        lastRenderedLastId = -1L
        lastSummaryUpdateAt = 0L
        summaryRefreshJob?.cancel()
        summaryRefreshJob = null

        // The display survives the view, so its window still shows the last mirrored filter
        mirroredFilter = null
        mirrorFilterJob?.cancel()

        lastMirrorLevels = emptySet()
        lastMirrorQuery = null
        lastMirrorCaseSensitive = true

        // Measured again against this view: the previous baseline belonged to a dead one
        recyclerBaseBottomPadding = -1

        // The chips, the menu and the FAB belong to the previous, destroyed view
        levelButtonsCache = null
        lastRenderedPaused = null
        lastRenderedSelecting = null
        lastRenderedSelectedCount = -1
        quickLabelReady = false
        quickLabelTag = null
        quickLabelPid = null
        quickLabelPackage = null
        quickLabelCache = null
        lastRenderedQuickFilters = null
        lastRenderedKeepScreenOn = null

        requireContext().isHorizontalOrientation.also { horizontalOrientation ->
            logsRecycler.applyInsetter {
                type(navigationBars = true) {
                    padding(vertical = horizontalOrientation)
                }
            }
            scrollFab.applyInsetter {
                type(navigationBars = true) {
                    margin(vertical = horizontalOrientation)
                }
            }
        }

        levelButtons().forEach { (button, level) ->
            button.setOnClickListener {
                // The store is the single source of truth: a level button is only a view of
                // LogsState.levelFilters. Never derive the next set from the mapped view
                // state here - it lags behind the store, so rapid taps toggled the wrong
                // direction and the list ended up filtered differently than the buttons.
                // The summary, the highlight and the toast are all rendered from the state
                // that actually came back (see submitRows()).
                send(LogsCommand.ToggleLevelFilter(level))

                // A level tap is always "show me these rows now": a paused list would keep
                // showing the old rows, which looked like the filter did nothing.
                resumeIfPaused()
            }

            // Long press = solo that level (and long press again to clear). Choosing three
            // chips by hand - and remembering to drop the others again - was the most
            // repeated gesture when digging into one level.
            button.setOnLongClickListener {
                val current = viewModel.domainState.value.levelFilters
                val solo = setOf(level)

                send(LogsCommand.SetLevelFilter(if (current == solo) emptySet() else solo))
                resumeIfPaused()

                true
            }
        }

        // Presets are shortcuts over the ordinary level chips. The reducer owns both the new
        // level set and the crash-focus flag, so the preset chips can never disagree with the
        // level chips: tapping an active preset clears the levels it stands for, tapping another
        // one switches over instead of stacking two highlighted presets
        levelPresetAll.setOnClickListener {
            send(LogsCommand.ToggleAllLevels)
            resumeIfPaused()
        }
        levelPresetErrors.setOnClickListener {
            send(LogsCommand.ToggleErrorLevels)
            resumeIfPaused()
        }

        // "Only crashes & errors" is the third preset of the same row: it selects the error
        // levels and switches the crash focus on, and tapping it again clears both
        levelPresetCrashOnly.setOnClickListener {
            send(LogsCommand.ToggleCrashOnly)
            resumeIfPaused()
        }

        selectionBarCopy.setOnClickListener {
            send(LogsCommand.CopySelectedLogs)
        }
        selectionBarExtendedCopy.setOnClickListener {
            send(LogsCommand.OpenExtendedCopy)
        }
        selectionBarToRecording.setOnClickListener {
            send(LogsCommand.SelectedToRecording)
        }
        selectionBarClear.setOnClickListener {
            send(LogsCommand.ClearSelection)
        }

        // The bar floats above the list; keep it clear of the gesture/navigation area
        ViewCompat.setOnApplyWindowInsetsListener(selectionBar) { view, insets ->
            val bottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            val baseMargin = view.resources.getDimensionPixelSize(R.dimen.logs_selection_bar_margin)

            view.updateLayoutParams<ViewGroup.MarginLayoutParams> { bottomMargin = baseMargin + bottom }

            insets
        }

        toolbar.menu.apply {
            setClickListenerOn(R.id.pause_item) {
                send(LogsCommand.SwitchState)
            }
            setClickListenerOn(R.id.select_all_item) {
                // Two ids instead of 10k boxed longs: the reducer keeps the selection as bounds
                val first = adapter.currentList.firstOrNull()?.logLineId
                val last = adapter.currentList.lastOrNull()?.logLineId

                if (first != null && last != null) send(LogsCommand.SelectAll(first, last))
            }
            setClickListenerOn(R.id.search_item) {
                send(LogsCommand.OpenSearch)
            }
            setClickListenerOn(R.id.filters_item) {
                send(LogsCommand.OpenFiltersScreen)
            }
            setClickListenerOn(R.id.clear_quick_filters_item) {
                send(LogsCommand.ClearQuickFilters)
            }
            setClickListenerOn(R.id.logs_stats_item) {
                showLogsStats()
            }
            setClickListenerOn(R.id.copy_selected_item) {
                send(LogsCommand.CopySelectedLogs)
            }
            setClickListenerOn(R.id.extended_copy_selected_item) {
                send(LogsCommand.OpenExtendedCopy)
            }
            setClickListenerOn(R.id.selected_to_recording_item) {
                send(LogsCommand.SelectedToRecording)
            }
            setClickListenerOn(R.id.export_selected_item) {
                // The dialog sits in front of the system picker: format (TXT / CSV / JSON) and
                // whether the device info block is attached, the range is stated instead of
                // being configurable (it is the selection here, exactly what the reducer
                // exports - a switch that can only ever produce the same file is noise)
                showExportOptionsDialog(selectionCount = lastRenderedSelectedCount.coerceAtLeast(0)) { options ->
                    exportOptions = options
                    send(LogsCommand.ExportSelectedClicked)
                }
            }
            // Grouped entries live in a sub menu: Menu.findItem() only looks at the top level,
            // so they are resolved through the parent's subMenu (same as notes/tools below)
            findItem(R.id.share_menu_item)?.subMenu?.apply {
                setClickListenerOn(R.id.share_as_text_item) {
                    send(LogsCommand.ShareLogsAsText)
                }
                setClickListenerOn(R.id.share_as_file_item) {
                    send(LogsCommand.ShareLogsAsFile)
                }
            }
            // Menu.findItem() only looks at the top level, so grouped entries have to be
            // resolved through their parent's sub menu - a plain findItem().setOnMenuItem
            // ClickListener() silently did nothing for them
            findItem(R.id.notes_menu_item)?.subMenu?.apply {
                setClickListenerOn(R.id.log_notes_item) {
                    findNavController().navigate(Directions.action_global_logNotesFragment)
                }
                setClickListenerOn(R.id.notes_item) {
                    findNavController().navigate(Directions.action_global_notesFragment)
                }
            }
            findItem(R.id.tools_menu_item)?.subMenu?.apply {
                setClickListenerOn(R.id.dmesg_item) {
                    findNavController().navigate(Directions.action_logsFragment_to_dmesgFragment)
                }
                setClickListenerOn(R.id.overlay_item) {
                    openFloatingLogs()
                }
                setClickListenerOn(R.id.virtual_display_item) {
                    toggleVirtualDisplay()
                }
                setClickListenerOn(R.id.dns_capture_item) {
                    openToolScreen("com.f0x1d.logfox.net.dns.DnsCaptureActivity")
                }
                setClickListenerOn(R.id.http_capture_item) {
                    openToolScreen("com.f0x1d.logfox.net.proxy.HttpCaptureActivity")
                }
                setClickListenerOn(R.id.ui_inspect_item) {
                    openToolScreen("com.f0x1d.logfox.uiinspect.UiInspectActivity")
                }
                setClickListenerOn(R.id.activity_chain_item) {
                    openToolScreen("com.f0x1d.logfox.activitychain.ActivityChainActivity")
                }
                setClickListenerOn(R.id.pcap_import_item) {
                    openToolScreen("com.f0x1d.logfox.pcap.PcapImportActivity")
                }
                setClickListenerOn(R.id.sensitive_item) {
                    openToolScreen("com.f0x1d.logfox.sensitive.SensitiveActivity")
                }
                setClickListenerOn(R.id.adb_selfcheck_item) {
                    openToolScreen("com.f0x1d.logfox.adb.AdbSelfCheckActivity")
                }
                setClickListenerOn(R.id.crash_selfcheck_item) {
                    openToolScreen("com.f0x1d.logfox.crashselfcheck.CrashSelfTestActivity")
                }
                setClickListenerOn(R.id.dex_browser_item) {
                    openToolScreen("com.f0x1d.logfox.dex.DexBrowserActivity")
                }
                setClickListenerOn(R.id.links_item) {
                    openToolScreen("com.f0x1d.logfox.links.LinksActivity")
                }
                setClickListenerOn(R.id.device_info_item) {
                    openToolScreen("com.f0x1d.logfox.devinfo.DeviceInfoActivity")
                }
                setClickListenerOn(R.id.about_item) {
                    openToolScreen("com.f0x1d.logfox.about.AboutActivity")
                }
                setClickListenerOn(R.id.save_current_log_item) {
                    // "Save current logs" exports what the list shows (search + filters
                    // applied), so the dialog states that range instead of the selection
                    showExportOptionsDialog(selectionCount = 0) { options ->
                        exportOptions = options
                        send(LogsCommand.SaveCurrentLogsClicked)
                    }
                }
                setClickListenerOn(R.id.clear_item) {
                    send(LogsCommand.ClearLogs)
                }
                setClickListenerOn(R.id.restart_logging_item) {
                    send(LogsCommand.RestartLogging)
                }
            }
            setClickListenerOn(R.id.exit_item) {
                send(LogsCommand.KillService)
            }
        }

        toolbar.setOnClickListener {
            send(LogsCommand.ToolbarClicked)
        }

        logsRecycler.layoutManager = LinearLayoutManager(requireContext())
        logsRecycler.itemAnimator = null
        logsRecycler.recycledViewPool.setMaxRecycledViews(0, 50)
        // The list always fills its parent and its rows never change the size of the list, so
        // the layout pass can skip the "measure the adapters' data" request on every notify
        logsRecycler.setHasFixedSize(true)
        logsRecycler.adapter = adapter

        // The fast-scroll thumb is a view of this list: a re-created view is a new thumb and has
        // to be given the (same) recycler again
        fastScrollBar.attach(logsRecycler)
        fastScrollBar.onDragStateChanged = { dragging -> onFastScrollDragChanged(dragging) }

        // Whether the list was following the tail is part of the screen state, not of the
        // view: a rotation must not pull a user who was reading history back to the newest
        // line (and must not drop a user who was following it into the middle of the list).
        followTail = savedInstanceState?.getBoolean(KEY_FOLLOW_TAIL, true) ?: true
        followedAppendedTotal = savedInstanceState?.getLong(KEY_FOLLOWED_APPENDED_TOTAL, 0L) ?: 0L
        followedSessionGeneration = savedInstanceState?.getLong(KEY_FOLLOWED_SESSION_GENERATION, 0L)
            ?: viewModel.domainState.value.sessionGeneration

        // The adapter survives a view recreation (it is a field of the fragment), so a
        // recreated RecyclerView starts at position 0 of a list that may hold thousands of
        // rows: the newest lines are off-screen at the bottom, `wasAtBottom` is false, and
        // auto-follow never resumes. To the user that is "the log list stopped" while the
        // summary keeps counting. Anchor a following view at the tail instead - a view that
        // was not following keeps the RecyclerView's own restored scroll position.
        if (adapter.itemCount > 0 && followTail) {
            logsRecycler.scrollToPosition(adapter.itemCount - 1)
            // Anchored at the tail means "everything rendered is read": the counter sample
            // belongs to this moment, not to the one before the view was re-created
            anchorFollowedCounter()
        }
        logsRecycler.addOnScrollListener(
            object : RecyclerView.OnScrollListener() {
                override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                    // Scrolling never pauses the stream. Rows keep arriving while the list
                    // keeps its reading position (the adapter reports exact range changes, so
                    // RecyclerView offsets the visible holders instead of jumping), and
                    // followTail alone decides whether the view sticks to the tail. Pausing on
                    // a drag made "I scrolled once" and "logging is broken" look identical.
                    //
                    // The one thing still handled here: an *explicitly* paused list resumes
                    // when the user reaches the bottom (if the preference allows it).
                    if (newState == RecyclerView.SCROLL_STATE_IDLE) {
                        // Read the store's synchronous state: the mapped one lags behind
                        val domain = viewModel.domainState.value

                        if (domain.paused &&
                            domain.resumeLoggingWithBottomTouch &&
                            !recyclerView.canScrollVertically(1)
                        ) {
                            send(LogsCommand.Resume)
                        }
                    }
                }

                override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                    // While the fast-scroll thumb is held the position belongs to the finger, not
                    // to the tail: flipping the flag here would make the next arriving row scroll
                    // the list back to the end under the finger. The thumb reports the end of the
                    // drag instead (see onFastScrollDragChanged)
                    if (fastScrollBar.isDragging) return

                    // Back at the tail means everything on screen has been read: drop the
                    // "N new lines" counter and re-anchor the follow position
                    followTail = !recyclerView.canScrollVertically(1)

                    if (followTail) {
                        if (binding.newLogsChip.isVisible) binding.newLogsChip.isVisible = false

                        lastNewLogsCount = 0L
                        // Read from the store: the mapped state lags behind and the anchor must
                        // not be a stale counter
                        anchorFollowedCounter()
                    }
                }
            },
        )

        binding.newLogsChip.setOnClickListener {
            binding.newLogsChip.isVisible = false
            lastNewLogsCount = 0L

            jumpToTail()
        }

        scrollFab.setOnClickListener { jumpToTail() }

        requireActivity().onBackPressedDispatcher.apply {
            addCallback(viewLifecycleOwner, clearSelectionOnBackPressedCallback)
        }

        // The level chips are the filter the user is reading through. A fragment/view
        // recreation must not silently drop them - that is exactly what "the level filter
        // stopped working after I came back" looks like.
        runCatching {
            savedInstanceState?.getStringArrayList(KEY_LEVEL_FILTERS)
                // The saved list is the exact selection, so an empty list is restored as an
                // empty selection (null = nothing was saved for this view)
                ?.let { names ->
                    val levels = names
                        .mapNotNull { name -> LogLevel.entries.firstOrNull { it.name == name } }
                        .toSet()

                    send(LogsCommand.SetLevelFilter(levels))
                }
        }.onFailure { Log.w(LOGS_LOG_TAG, "restoring level filters failed", it) }
    }

    override fun onDestroyView() {
        summaryRefreshJob?.cancel()
        summaryRefreshJob = null
        pendingSummaryLevels = null
        pendingSummaryVisibleCount = -1

        mirrorFilterJob?.cancel()
        mirrorFilterJob = null

        // The statistics dialog belongs to this view's lifecycle: leaving the screen must not
        // leave a window (and its background job) behind
        statsJob?.cancel()
        statsJob = null
        runCatching { statsDialog?.dismiss() }
        statsDialog = null
        statsTextView = null
        lastStatsLogs = null

        super.onDestroyView()
    }

    override fun onResume() {
        super.onResume()

        // Returning to the list heals the pipeline. Two failure modes look identical to the
        // user ("the list just stopped, and the level chips do nothing"):
        //  * the foreground service / its push loop was reaped while the activity stayed in
        //    the foreground -> ensureLogging() re-arms both (idempotent);
        //  * logcat is still running but wedged (its pipe delivers nothing, so the blocking
        //    reader waits forever) -> only a fresh collection recovers it, and the user is
        //    looking at the screen right now, so one restart costs nothing.
        runCatching {
            val domain = viewModel.domainState.value
            val lastLineTime = domain.logs.lastOrNull()?.dateAndTime ?: 0L
            // A wall clock that was moved backwards makes the difference negative: clamping it
            // keeps "silent for" an age, not a random number
            val silentFor = (System.currentTimeMillis() - lastLineTime).coerceAtLeast(0L)

            // "Paused" only means "do not follow the tail" now - it is not a request to stop
            // collecting, so a silently wedged pipeline is healed regardless of it.
            //
            // An age of more than a day is a clock jump (the line was collected "yesterday" while
            // the device was off, or the user changed the date), not a pipeline that just went
            // silent - restarting logcat there would throw away a buffer that is perfectly fine.
            if (lastLineTime > 0L &&
                silentFor > STALE_RESTART_MS &&
                silentFor <= CLOCK_JUMP_IGNORE_MS
            ) {
                Log.w(LOGS_LOG_TAG, "log pipeline silent for ${silentFor}ms, restarting collection")
                loggingServiceDelegate.restartLogging()
            } else {
                loggingServiceDelegate.ensureLogging()
            }
        }.onFailure { Log.w(LOGS_LOG_TAG, "healing the log pipeline failed", it) }

        // Returning from the background: rows kept arriving while the list was not collecting
        // renders, and the re-attached view can sit at an offset. A following list therefore
        // lands on the tail again instead of staying one screen above it.
        if (followTail) {
            view?.post {
                if (followTail && view != null) binding.scrollLogToBottom()
            }
        }

        refreshVirtualDisplayState()
    }

    private fun openVirtualDisplayPreview() {
        val context = context ?: return
        val intent = Intent().setClassName(
            context.packageName,
            "com.f0x1d.logfox.vdisplay.VirtualDisplayPreviewActivity",
        )
        runCatching { startActivity(intent) }
            .onFailure { Log.w(LOGS_LOG_TAG, "opening the virtual display preview failed", it) }
    }

    /** Opens one of the tool screens that live in the app module (by class name). */
    private fun openToolScreen(className: String) {
        val context = context ?: return
        val intent = Intent().setClassName(context.packageName, className)
        runCatching { startActivity(intent) }
            .onFailure { Log.w(LOGS_LOG_TAG, "opening $className failed", it) }
    }

    /**
     * Keeps the menu entry honest: while a display is running it reads "stop", with the id, so
     * the user does not have to remember whether they turned it on - and back to the plain label
     * when it is gone (it used to keep the old "running" title after the display was stopped,
     * because the null case returned early).
     */
    private fun refreshVirtualDisplayState() {
        viewLifecycleOwner.lifecycleScope.launch {
            val displayId =
                runCatchingCancellable { virtualDisplayUseCase.runningDisplayId() }.getOrNull()

            // The privileged call suspends, and the view can be gone when it returns (a
            // rotation or a dark-mode change re-creates the activity and cancels this scope):
            // reading the non-null `binding` there threw the NPE whose stack pointed at the
            // getClass() cast of the binding. A missing view simply means there is no menu
            // entry left to retitle.
            val binding = bindingOrNull ?: return@launch

            val title = if (displayId != null) {
                getString(Strings.virtual_display_running, displayId)
            } else {
                getString(Strings.virtual_display)
            }

            binding.toolbar.menu.findItem(R.id.virtual_display_item)?.title = title
        }
    }

    /**
     * Pushes the current filter to the running window, de-bounced.
     *
     * A filter change while the list is being dragged produces one render per frame; each one
     * would otherwise spawn an `am start`. It is skipped entirely while no display is running
     * (the cached id is enough to know, no privileged call per render).
     */
    private fun mirrorFilterToVirtualDisplay(filter: VirtualDisplayFilter) {
        if (filter == mirroredFilter) return

        mirroredFilter = filter
        mirrorFilterJob?.cancel()

        mirrorFilterJob = viewLifecycleOwner.lifecycleScope.launch {
            delay(MIRROR_FILTER_DEBOUNCE_MS)

            if (runCatchingCancellable { virtualDisplayUseCase.runningDisplayId() }.getOrNull() == null) {
                return@launch
            }

            runCatchingCancellable { virtualDisplayUseCase.updateFilter(filter) }
                .onFailure { Log.w(LOGS_LOG_TAG, "mirroring the filter to the display failed", it) }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)

        outState.putBoolean(KEY_FOLLOW_TAIL, followTail)

        // Without the anchor a recreated view reported "0 new lines" forever after the user had
        // scrolled up: the difference to a counter sample of 0 would look like a new session
        outState.putLong(KEY_FOLLOWED_APPENDED_TOTAL, followedAppendedTotal)
        outState.putLong(KEY_FOLLOWED_SESSION_GENERATION, followedSessionGeneration)

        runCatching {
            val levels = viewModel.domainState.value.levelFilters

            // Saved even when empty: with an exact level set an empty selection is a real
            // state (nothing selected) and must survive a view recreation like any other
            outState.putStringArrayList(KEY_LEVEL_FILTERS, ArrayList(levels.map { it.name }))
        }.onFailure { Log.w(LOGS_LOG_TAG, "saving level filters failed", it) }
    }

    /** A filter change is always "show me these rows now", never a silent no-op. */
    private fun resumeIfPaused() {
        if (viewModel.domainState.value.paused) {
            send(LogsCommand.Resume)
        }
    }

    /**
     * The fast-scroll thumb was grabbed ([dragging] = true) or released.
     *
     * The thumb scrolls the list with `scrollToPositionWithOffset`, i.e. the rows keep their
     * reading position and no follow logic runs; releasing it at the bottom is the same "I am at
     * the tail" state as scrolling there by hand, so the tail-follow (and the unread chip
     * bookkeeping that goes with it) resumes exactly as it does after a normal scroll.
     */
    private fun onFastScrollDragChanged(dragging: Boolean) {
        if (view == null) return

        if (dragging) {
            // An arriving row must not pull the list back to the end under the finger
            followTail = false
            return
        }

        followTail = !binding.logsRecycler.canScrollVertically(1)

        if (followTail) {
            binding.newLogsChip.isVisible = false
            lastNewLogsCount = 0L
            // Read from the store: the mapped state lags behind and the anchor must not be a
            // stale counter
            anchorFollowedCounter()
        }
    }

    /**
     * "Show me the newest lines".
     *
     * Tapping the "N new lines" chip or the scroll button used to only send Resume while
     * `resumeLoggingWithBottomTouch` was on (the default) - the stream resumed but the list
     * stayed exactly where it was, so the tap looked like it did nothing. Both now resume the
     * tail-follow and actually scroll there.
     */
    private fun jumpToTail() {
        resumeIfPaused()

        followTail = true
        // The scroll button is the same "take me to the newest lines" gesture as the chip, so
        // it must re-anchor the counter too instead of leaving a stale "N new lines" behind
        anchorFollowedCounter()
        binding.scrollLogToBottom()
    }

    /** Re-anchors the unread counter to the current buffer session. */
    private fun anchorFollowedCounter() {
        val domain = viewModel.domainState.value
        followedAppendedTotal = domain.appendedTotal
        followedSessionGeneration = domain.sessionGeneration

        // Anchor the unread chip on the newest row that is actually rendered right now
        followedLastVisibleId = if (adapter.itemCount > 0) {
            adapter.currentList[adapter.itemCount - 1].logLineId
        } else {
            -1L
        }
    }

    /**
     * How many rendered rows are newer than [anchorId]: ids ascend in list order, so this is a
     * binary search (rows are LogLineItems sorted by logLineId).
     */
    private fun countNewVisibleRows(rows: List<LogLineItem>, anchorId: Long): Long {
        if (anchorId < 0L || rows.isEmpty()) return 0L

        var low = 0
        var high = rows.size

        while (low < high) {
            val middle = (low + high) ushr 1

            if (rows[middle].logLineId <= anchorId) low = middle + 1 else high = middle
        }

        return (rows.size - low).toLong()
    }

    /**
     * Attaches a note to a log line.
     *
     * Everything is taken from the rendered item: the buffer may evict the line while the
     * dialog is open, and a note pointing at a vanished line would be useless later.
     */
    private fun addNote(item: LogLineItem) {
        val context = requireContext()

        val source = LogNoteSource(
            logId = item.logLineId,
            dateAndTime = item.dateAndTime,
            level = item.level,
            tag = item.tag,
            content = item.content,
        )

        context.showEditTextDialog(
            title = context.getString(Strings.add_note),
            initialText = null,
            setupViews = { views -> views.textLayout.setHint(Strings.log_note_hint) },
            onSave = { _, text ->
                val note = text?.trim()

                if (!note.isNullOrEmpty()) viewLifecycleOwner.lifecycleScope.launch {
                    addLogNoteUseCase(source, note)

                    // The view may be gone by now; snackbar() is a no-op without one
                    snackbar(Strings.note_added)
                }
            },
        )
    }

    /**
     * Starts or stops the hidden virtual display that hosts a live log window.
     *
     * The display is created as the shell user through Shizuku (see [VirtualDisplayUseCase]), so
     * the log window can stay there while the phone is used normally. Tapping the entry again
     * stops it, which is also the only way to release the display if the window was closed some
     * other way.
     */
    private fun toggleVirtualDisplay() {
        viewLifecycleOwner.lifecycleScope.launch {
            val displayId =
                runCatchingCancellable { virtualDisplayUseCase.runningDisplayId() }.getOrNull()

            // The fragment can still be added while its view is gone (the activity is being
            // re-created by a configuration change). isAdded used to pass there and the next
            // binding access threw; a dead view has nothing to show, so stop here.
            if (view == null) return@launch

            if (displayId != null) {
                // Running: open the full-screen preview page; stopping lives in its toolbar
                // overflow, so the menu entry never silently kills the display
                openVirtualDisplayPreview()

                return@launch
            }

            snackbar(Strings.virtual_display_starting)

            // The window on the virtual display mirrors what is on this screen: same level
            // chips, same query. Otherwise the remote view shows lines the user filtered out.
            val domain = viewModel.domainState.value
            val filter = VirtualDisplayFilter(
                levels = domain.levelFilters.mapTo(HashSet()) { it.name },
                query = domain.query,
                caseSensitive = domain.caseSensitive,
            )

            // Cancellation is rethrown, not turned into a "failed" result: a cancelled scope
            // used to fall through to the UI below with a dead view (see runCatchingCancellable)
            val result = runCatchingCancellable { virtualDisplayUseCase.start(filter) }.getOrNull()

            if (view == null) return@launch

            when (result) {
                is VirtualDisplayUseCase.Result.Ready -> {
                    snackbar(Strings.virtual_display_started, result.displayId)
                    refreshVirtualDisplayState()

                    // The display is invisible by design, so show what is on it right away:
                    // a start that only informs "running" looks like nothing happened
                    openVirtualDisplayPreview()
                }

                VirtualDisplayUseCase.Result.ShizukuUnavailable ->
                    snackbar(Strings.virtual_display_shizuku_unavailable)

                is VirtualDisplayUseCase.Result.Failed ->
                    snackbar(Strings.virtual_display_failed, result.message)

                null -> snackbar(Strings.virtual_display_failed, "unknown")
            }
        }
    }

    /**
     * Starts the floating live-log window, or explains what permission is missing.
     *
     * The overlay needs SYSTEM_ALERT_WINDOW, which the user grants in the system settings; the
     * service re-checks it on start, so a stale grant (revoked later) can not leave a window
     * that is invisible to taps but still registered.
     */
    private fun openFloatingLogs() {
        val context = requireContext()

        if (Settings.canDrawOverlays(context)) {
            runCatching {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, OverlayLogService::class.java),
                )
            }.onFailure { throwable ->
                if (throwable is CancellationException) throw throwable

                Log.e(LOGS_LOG_TAG, "Failed to start floating logs", throwable)
                Snackbar.make(binding.root, throwable.localizedMessage ?: "", Snackbar.LENGTH_LONG)
                    .show()
            }

            return
        }

        Snackbar.make(binding.root, Strings.overlay_permission_required, Snackbar.LENGTH_LONG)
            .show()

        runCatching {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:${context.packageName}"),
                ),
            )
        }.onFailure { throwable ->
            Log.w(LOGS_LOG_TAG, "Failed to open the overlay permission screen", throwable)
        }
    }

    /** Last mapped rows, used by the statistics dialog (computed off the main thread). */
    private var lastVisibleLogs: List<LogLineItem> = emptyList()

    /** Live statistics dialog: its text follows the visible rows while it is on screen. */
    private var statsDialog: AlertDialog? = null
    private var statsTextView: TextView? = null
    private var statsJob: Job? = null

    /** True while a statistics pass is scheduled or running; see refreshStatsDialog. */
    private var statsScheduled = false

    /** Row list the statistics were last computed for; see refreshStatsDialog. */
    private var lastStatsLogs: List<LogLineItem>? = null

    /** Pending deferred number-only summary refresh (see processQueryAndFilters). */
    private var summaryRefreshJob: Job? = null
    private var pendingSummaryLevels: Set<LogLevel>? = null
    private var pendingSummaryVisibleCount: Int = -1

    private fun showLogsStats() {
        val context = context ?: return

        if (lastVisibleLogs.isEmpty()) {
            // Used to return silently, so tapping "Statistics" on an empty/filtered list looked
            // like a dead menu entry - exactly when the user wants to know why nothing is shown
            snackbar(Strings.all_logs_were_filtered_out)
            return
        }

        if (statsDialog?.isShowing == true) return

        val textView = TextView(context).apply {
            val padding = (20 * resources.displayMetrics.density).toInt()
            setPadding(padding, padding / 2, padding, padding)
            setTextIsSelectable(true)
            textSize = 13f
            setTypeface(android.graphics.Typeface.MONOSPACE)
        }

        val scroll = ScrollView(context).apply { addView(textView) }

        statsTextView = textView
        statsDialog = MaterialAlertDialogBuilder(context)
            .setTitle(Strings.logs_stats_title)
            .setView(scroll)
            .setPositiveButton(android.R.string.ok, null)
            .setOnDismissListener { _ ->
                statsJob?.cancel()
                statsJob = null
                statsTextView = null
                statsDialog = null
                lastStatsLogs = null
            }
            .show()

        refreshStatsDialog()
    }

    /**
     * Recomputes the statistics of the rows currently on screen for the open dialog.
     *
     * The dialog used to be a one-shot message built when it was opened, so it kept showing the
     * counts from that instant while the list kept moving. It now follows [lastVisibleLogs]:
     * [render] calls this on every tick and the previous computation is cancelled, so the text
     * never accumulates more than one background pass.
     */
    private fun refreshStatsDialog() {
        val view = statsTextView ?: return
        val context = context ?: return
        val logs = lastVisibleLogs

        // render() runs several times a second; without this guard every tick restarted the
        // statistics of a list that had not changed at all
        if (logs === lastStatsLogs) return

        // A pass is already scheduled or running: it reads lastVisibleLogs when it actually
        // starts, so this tick is covered without cancelling and restarting the work
        if (statsScheduled) return

        statsScheduled = true
        statsJob = viewLifecycleOwner.lifecycleScope.launch {
            try {
                delay(STATS_REFRESH_INTERVAL_MS)

                val current = lastVisibleLogs

                if (current === lastStatsLogs) return@launch

                lastStatsLogs = current

                val text = withContext(Dispatchers.Default) {
                    formatLogsStats(context, current)
                }

                if (!isAdded) return@launch

                if (statsTextView === view) {
                    view.text = text
                }
            } finally {
                statsScheduled = false
            }
        }
    }

    /**
     * Counts the rows on screen.
     *
     * A suspend function that checks for cancellation every few thousand rows: the dialog is
     * recomputed on every tick and cancels the previous computation, which for a 40k-row list
     * kept running to the end (the loop never yielded) - so a busy buffer had as many statistics
     * passes running as it had ticks, all of them on the default dispatcher.
     */
    private suspend fun formatLogsStats(context: android.content.Context, logs: List<LogLineItem>): String {
        val total = logs.size
        if (total == 0) return context.getString(Strings.all_logs_were_filtered_out)

        val levels = IntArray(LogLevel.entries.size)
        val tags = HashMap<String, Int>()
        val packages = HashMap<String, Int>()

        var processed = 0

        for (item in logs) {
            if (processed++ % STATS_CANCELLATION_STRIDE == 0) coroutineContext.ensureActive()

            levels[item.level.ordinal]++
            tags.merge(item.tag, 1, Int::plus)
            item.packageName?.let { packages.merge(it, 1, Int::plus) }
        }

        return buildString {
            appendLine(context.getString(Strings.logs_stats_total, total))
            appendLine()
            appendLine(context.getString(Strings.logs_stats_by_level))
            LogLevel.entries.forEachIndexed { index, level ->
                val count = levels[index]
                if (count > 0) {
                    appendLine("  ${level.name}: $count (${count * 1000 / total / 10.0}%)")
                }
            }
            appendLine()
            appendLine(context.getString(Strings.logs_stats_top_tags))
            tags.entries.sortedByDescending { it.value }.take(10).forEach {
                appendLine("  ${it.value}  ${it.key}")
            }
            if (packages.isNotEmpty()) {
                appendLine()
                appendLine(context.getString(Strings.logs_stats_top_packages))
                packages.entries.sortedByDescending { it.value }.take(10).forEach {
                    appendLine("  ${it.value}  ${it.key}")
                }
            }
        }
    }

    override fun render(state: LogsViewState) {
        // The store's synchronous state is the source of truth for everything that is derived
        // from it here: the mapped view state can lag behind (it is produced off the main thread)
        // and a frozen mapper must never make the UI disagree with the state the list is
        // actually filtered with.
        val domain = viewModel.domainState.value

        // Only write menu items / window flags when the value actually changed: render runs on
        // every log tick, and each write invalidates the menu or triggers a window relayout.
        // The guard is only recorded when the item was actually found: the menu may not be
        // inflated yet during the very first render, and remembering "rendered" then would
        // leave the entry visible/unchecked until the state happened to flip again.
        //
        // "Only crashes & errors" is the chip in the level-filter row now, "only credentials &
        // hashes" and "keep screen on" are settings switches (Settings -> UI): the overflow
        // menu has no checkable entries anymore, so there are no check marks to keep honest.
        //
        // "Clear quick filters" only exists while one of them is active
        val hasQuickFilters = domain.quickTag != null ||
            domain.quickPid != null ||
            domain.quickPackage != null

        if (lastRenderedQuickFilters != hasQuickFilters) {
            binding.toolbar.menu.findItem(R.id.clear_quick_filters_item)?.let { item ->
                if (item.isVisible != hasQuickFilters) item.isVisible = hasQuickFilters
                lastRenderedQuickFilters = hasQuickFilters
            }
        }
        lastVisibleLogs = state.logs

        if (statsDialog?.isShowing == true) refreshStatsDialog()

        if (lastRenderedKeepScreenOn != state.keepScreenOn) {
            lastRenderedKeepScreenOn = state.keepScreenOn
            val window = requireActivity().window
            if (state.keepScreenOn) {
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            } else {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }

        // `domain` was read once at the top of render: it is used by three render steps and the
        // mapped state lags behind it during a fast drag.
        // Compute once, use everywhere: the summary, the toast and the adapter must all
        // describe the same rows. Computing them separately is how the summary could say
        // "only ID" while the adapter kept every line.
        //
        // The selected count is collected in the same pass: it used to walk the filtered list
        // a second time (10k rows on the main thread) on every refresh tick.
        val levelFilters = state.levelFilters
        // The level filter is applied by the mapper now: it runs inside the same incremental
        // pass that handles new lines, whereas this fragment used to walk (and copy) the whole
        // visible list on every refresh tick whenever a level chip was on.
        val items = state.logs
        val selectedVisible = state.selectedCount

        val previousLevels = lastLevelFilters
        val levelsChanged = previousLevels != null && levelFilters != previousLevels
        lastLevelFilters = levelFilters

        // The toast must never depend on the widgets below succeeding
        if (levelsChanged) {
            step("toast") {
                when {
                    // Every level selected is the unfiltered state
                    LogLevelPresets.isAll(levelFilters) -> snackbar(Strings.level_filter_all)
                    // Nothing selected: a real filter state now, not "all"
                    levelFilters.isEmpty() -> snackbar(Strings.level_filter_none)
                    else -> snackbar(
                        Strings.level_filter_active,
                        levelFilters.joinToString(" ") { it.letter },
                    )
                }
            }
        }

        // The window on the virtual display mirrors what is on screen. Changing a chip or the
        // query used to leave it on the filter it was started with, so the remote view and the
        // main list disagreed until the display was restarted by hand. The three plain values
        // are compared first: building the filter (a HashSet of level names) on every refresh
        // tick was an allocation per frame for a value that almost never changes.
        if (
            levelFilters != lastMirrorLevels ||
            state.query != lastMirrorQuery ||
            domain.caseSensitive != lastMirrorCaseSensitive
        ) {
            lastMirrorLevels = levelFilters
            lastMirrorQuery = state.query
            lastMirrorCaseSensitive = domain.caseSensitive

            mirrorFilterToVirtualDisplay(
                VirtualDisplayFilter(
                    // The display's filter treats an empty level set as "every level" (its
                    // protocol/MCP callers rely on that). The main screen now has three states:
                    // every level -> empty set; nothing selected -> a name no level has, so
                    // the window shows nothing either; otherwise the exact names.
                    levels = when {
                        LogLevelPresets.isAll(levelFilters) -> emptySet()
                        levelFilters.isEmpty() -> setOf(VIRTUAL_DISPLAY_NO_LEVEL)
                        else -> levelFilters.mapTo(HashSet(levelFilters.size)) { it.name }
                    },
                    query = state.query,
                    caseSensitive = domain.caseSensitive,
                ),
            )
        }

        step("rows") {
            // Read the store's synchronous state: the mapped one lags behind by a full mapping
            // pass, and during a fast drag that made the list jump back to the bottom while
            // the finger was still moving.
            binding.updateLogsList(
                items = items,
                paused = domain.paused,
                levelsChanged = levelsChanged,
                // The counter from the mapped state this render is for: it is part of the view
                // state, so a tick whose rows all got filtered out still reaches this render and
                // the "N new lines" chip keeps counting
                appendedTotal = state.appendedTotal,
                sessionGeneration = state.sessionGeneration,
            )
        }
        step("query_and_filters") {
            // The active "only this tag / PID / package" quick filter, as a short label: the
            // list is filtered by it, so the summary has to name it (a list that is missing
            // lines with no visible reason reads as a broken filter)
            val quickLabel = if (quickLabelReady && quickLabelTag == domain.quickTag &&
                quickLabelPid == domain.quickPid && quickLabelPackage == domain.quickPackage
            ) {
                quickLabelCache
            } else {
                val label = domain.quickTag?.let { tag ->
                    getString(Strings.quick_filter_tag) + " " + tag
                } ?: domain.quickPid?.let { pid ->
                    getString(Strings.quick_filter_pid) + " " + pid
                } ?: domain.quickPackage?.let { packageName ->
                    getString(Strings.quick_filter_package) + " " + packageName
                }

                quickLabelTag = domain.quickTag
                quickLabelPid = domain.quickPid
                quickLabelPackage = domain.quickPackage
                quickLabelCache = label
                quickLabelReady = true

                label
            }

            binding.processQueryAndFilters(
                query = state.query,
                searchMode = domain.searchMode,
                filters = state.filters,
                levels = levelFilters,
                visibleCount = items.size,
                quickLabel = quickLabel,
            )
        }
        step("selected_items") {
            // The view state counts selected lines that survived the query, filters and levels -
            // the same rows the adapter shows - so no second pass over the list is needed here.
            val selecting = state.selecting
            val selectedCount = selectedVisible

            if (selecting != lastRenderedSelecting || selectedCount != lastRenderedSelectedCount) {
                lastRenderedSelecting = selecting
                lastRenderedSelectedCount = selectedCount

                binding.processSelectedItems(
                    selecting = selecting,
                    selectedCount = selectedCount,
                )
            }
        }
        step("paused") {
            val paused = domain.paused

            if (paused != lastRenderedPaused) {
                lastRenderedPaused = paused
                binding.processPaused(paused = paused)
            }
        }
        step("level_presets") {
            // Read from the store (not the mapped state, which lags): the three preset chips
            // and the ordinary level chips must be rendered from the same level set, because
            // a preset is a shortcut over those chips and nothing else. They are mutually
            // exclusive by construction: "all" = every level and no crash focus, "errors+" =
            // exactly E/F/S with no crash focus, "only crashes" = exactly E/F/S *with* crash
            // focus. At most one of them is checked at any moment.
            val levels = domain.levelFilters
            val crashOnly = domain.crashOnly

            // render() is not a FragmentLogsBinding extension (only onViewCreated is), so the
            // chip views have to be reached through binding here
            val allChecked = !crashOnly && LogLevelPresets.isAll(levels)

            if (binding.levelPresetAll.isChecked != allChecked) {
                binding.levelPresetAll.isChecked = allChecked
            }

            val errorsChecked = !crashOnly && LogLevelPresets.isErrors(levels)

            if (binding.levelPresetErrors.isChecked != errorsChecked) {
                binding.levelPresetErrors.isChecked = errorsChecked
            }

            val crashOnlyChecked = crashOnly && LogLevelPresets.isErrors(levels)

            if (binding.levelPresetCrashOnly.isChecked != crashOnlyChecked) {
                binding.levelPresetCrashOnly.isChecked = crashOnlyChecked
            }
        }
        step("level_buttons") {
            val levels = domain.levelFilters

            levelButtons().forEach { (button, level) ->
                val checked = level in levels

                if (button.isChecked != checked) button.isChecked = checked
            }
        }
    }

    private inline fun step(label: String, block: () -> Unit) {
        try {
            block()
        } catch (throwable: Throwable) {
            if (throwable is CancellationException) throw throwable

            Log.e(LOGS_LOG_TAG, "render step failed: $label", throwable)
        }
    }

    override fun handleSideEffect(sideEffect: LogsSideEffect) {
        when (sideEffect) {
            is LogsSideEffect.NavigateToRecordings -> {
                findNavController().navigate(Directions.action_global_recordingsFragment)
            }

            is LogsSideEffect.NavigateToSearch -> {
                findNavController().navigate(Directions.action_logsFragment_to_searchBottomSheet)
            }

            is LogsSideEffect.OpenFilters -> {
                findNavController().navigate(Directions.action_logsFragment_to_filtersFragment)
            }

            is LogsSideEffect.NavigateToExtendedCopy -> {
                findNavController().navigate(Directions.action_logsFragment_to_logsExtendedCopyFragment)
            }

            is LogsSideEffect.OpenEditFilter -> {
                findNavController().navigate(
                    resId = Directions.action_filtersFragment_to_editFilterFragment,
                    args = bundleOf("filter_id" to sideEffect.filterId),
                )
            }

            is LogsSideEffect.OpenEditFilterFromLogLine -> {
                findNavController().navigate(
                    resId = Directions.action_filtersFragment_to_editFilterFragment,
                    args = bundleOf(
                        "log_uid" to sideEffect.uid,
                        "log_pid" to sideEffect.pid,
                        "log_tid" to sideEffect.tid,
                        "log_package_name" to sideEffect.packageName,
                        "log_tag" to sideEffect.tag,
                        "log_content" to sideEffect.content,
                        "log_level" to sideEffect.level.ordinal,
                    ),
                )
            }

            is LogsSideEffect.LogcatSilentWarning -> {
                snackbar(Strings.logcat_silent_warning, sideEffect.property)
            }

            is LogsSideEffect.ShowExportFailed -> {
                hideExportInProgress()
                snackbar(Strings.cannot_open_file)
            }

            is LogsSideEffect.ShowExportSucceeded -> {
                hideExportInProgress()
                // Lines, size and destination: the export used to finish silently, so there was
                // no way to tell whether 400 or 40 000 lines were written
                snackbar(
                    Strings.export_succeeded,
                    sideEffect.result.lineCount,
                    exportSize(sideEffect.result.byteCount),
                    exportDestination(sideEffect.uri),
                )
            }

            is LogsSideEffect.CopyText -> {
                requireContext().copyText(sideEffect.text)
                snackbar(Strings.text_copied)
            }

            is LogsSideEffect.LaunchExportPicker -> {
                exportLogsLauncher.launch(exportFilename(sideEffect.filename))
            }

            is LogsSideEffect.LaunchShareText -> {
                // Built here rather than through the shared Context.shareIntent() helper: the
                // text share carries the subject the receiving app shows as its title
                shareText(sideEffect.text)
            }

            is LogsSideEffect.LaunchShareFile -> {
                // core/context adds EXTRA_STREAM + FLAG_GRANT_READ_URI_PERMISSION and opens the
                // chooser; without the flag the receiver gets a SecurityException
                requireContext().shareUriIntent(sideEffect.uri, "text/plain")
            }

            is LogsSideEffect.ShowShareFailed -> {
                snackbar(Strings.share_failed)
            }

            is LogsSideEffect.LaunchSaveCurrentPicker -> {
                saveCurrentLogsLauncher.launch(exportFilename(sideEffect.filename))
            }

            else -> Unit
        }
    }

    private fun FragmentLogsBinding.processQueryAndFilters(
        query: String?,
        searchMode: LogSearchMode,
        filters: List<UserFilter>,
        levels: Set<LogLevel>,
        visibleCount: Int,
        quickLabel: String?,
    ) {
        // Levels get their own full-width line: inside the toolbar the subtitle only got the
        // space left of the title and actions, so "Showing levels: V" was clipped.
        // The row count makes the applied filter verifiable at a glance: if the summary says
        // "ID · 412" but the list still shows thousands of rows, the filter reached the
        // summary and not the adapter.
        // Refresh runs every few hundred milliseconds: only touch the TextView when the
        // rendered summary would actually change (setText with the same text still walks
        // the layout machinery)
        val summaryLevelsChanged = levels != lastSummaryLevels

        if (summaryLevelsChanged || visibleCount != lastSummaryCount) {
            // The count moves on every refresh tick (new rows arrive), but 3 Hz text relayouts
            // are pure churn: a different level set is applied immediately, a count-only change
            // at most every SUMMARY_MIN_INTERVAL_MS
            val now = SystemClock.uptimeMillis()
            val elapsed = now - lastSummaryUpdateAt

            if (summaryLevelsChanged || elapsed >= SUMMARY_MIN_INTERVAL_MS) {
                summaryRefreshJob?.cancel()
                summaryRefreshJob = null
                applyLevelSummary(levels, visibleCount, now)
            } else {
                // Throttled - but never dropped: if the pipeline goes quiet right after a
                // throttled tick there may be no next render, and the summary used to stay on
                // the old count forever. Apply the latest values when the window ends.
                pendingSummaryLevels = levels
                pendingSummaryVisibleCount = visibleCount

                if (summaryRefreshJob?.isActive != true) {
                    summaryRefreshJob = viewLifecycleOwner.lifecycleScope.launch {
                        delay(SUMMARY_MIN_INTERVAL_MS - elapsed)

                        val pendingLevels = pendingSummaryLevels ?: return@launch
                        val pendingCount = pendingSummaryVisibleCount

                        if (!isAdded || view == null) return@launch
                        if (pendingLevels == lastSummaryLevels && pendingCount == lastSummaryCount) {
                            return@launch
                        }

                        binding.applyLevelSummary(pendingLevels, pendingCount, SystemClock.uptimeMillis())
                    }
                }
            }
        }

        // Read from the cache so the per-tick path does not re-format the string just to
        // test whether a level summary is active
        // A level filter is active for every selection except "every level selected"
        val summaryLevels = lastSummaryLevels
        val hasLevelSummary = summaryLevels != null && !LogLevelPresets.isAll(summaryLevels)
        val hasSubtitle = query != null || filters.isNotEmpty() || quickLabel != null

        // Every input of the subtitle is compared: the mode and the quick filter are part of
        // the text, and the filter list is compared as a value (two different filter sets of
        // the same size used to leave the old subtitle on screen)
        if (query != lastSubtitleQuery ||
            filters != lastSubtitleFilters ||
            searchMode != lastSubtitleSearchMode ||
            quickLabel != lastSubtitleQuickLabel
        ) {
            lastSubtitleQuery = query
            lastSubtitleFilters = filters
            lastSubtitleSearchMode = searchMode
            lastSubtitleQuickLabel = quickLabel

            toolbar.subtitle = buildString {
                if (query != null) {
                    // The mode as a prefix, the way a search query is written: "-text" shows
                    // the lines that do NOT contain it, "re:text" is a regular expression.
                    // Without it the toolbar looked the same in all three modes.
                    when (searchMode) {
                        LogSearchMode.INVERT -> append("-")
                        LogSearchMode.REGEX -> append("re:")
                        LogSearchMode.NORMAL -> Unit
                    }

                    append(query)

                    if (filters.isNotEmpty() || quickLabel != null) {
                        append(", ")
                    }
                }

                if (filters.isNotEmpty()) {
                    append(
                        resources.getQuantityString(Plurals.filters_count, filters.size, filters.size),
                    )

                    if (quickLabel != null) {
                        append(", ")
                    }
                }

                if (quickLabel != null) {
                    append(quickLabel)
                }
            }.ifEmpty { null }
        }

        val placeholderText = when {
            hasSubtitle || hasLevelSummary -> Strings.all_logs_were_filtered_out
            else -> Strings.waiting_for_logs
        }

        if (placeholderText != lastPlaceholderText) {
            lastPlaceholderText = placeholderText
            placeholderLayout.placeholderText.setText(placeholderText)
        }
    }

    /** Applies the "showing levels: ... · N" summary and records what was applied. */
    private fun FragmentLogsBinding.applyLevelSummary(
        levels: Set<LogLevel>,
        visibleCount: Int,
        now: Long,
    ) {
        lastSummaryLevels = levels
        lastSummaryCount = visibleCount
        lastSummaryUpdateAt = now

        val levelSummary = when {
            // Every level selected is the unfiltered state: no summary line
            LogLevelPresets.isAll(levels) -> null
            // Nothing selected is a real filter state ("showing levels: none · 0")
            levels.isEmpty() -> getString(Strings.level_filter_none) +
                " · " + formatCount(visibleCount)
            else -> getString(Strings.level_filter_active, levels.joinToString(" ") { it.letter }) +
                " · " + formatCount(visibleCount)
        }

        if (levelFilterSummary.text?.toString() != levelSummary) {
            levelFilterSummary.text = levelSummary
        }

        val visibility = if (levelSummary == null) View.GONE else View.VISIBLE
        if (levelFilterSummary.visibility != visibility) {
            levelFilterSummary.visibility = visibility
        }
    }

    /** 12345 -> "12,345": the applied-row count stays readable once the buffer is large. */
    private fun formatCount(count: Int): String =
        if (count < 1000) count.toString() else String.format(Locale.getDefault(), "%,d", count)

    private fun FragmentLogsBinding.processSelectedItems(
        selecting: Boolean,
        selectedCount: Int,
    ) {
        clearSelectionOnBackPressedCallback.isEnabled = selecting

        setupToolbarForSelection(
            selecting = selecting,
            count = selectedCount,
        )

        if (selectionBar.isVisible != selecting) {
            selectionBar.isVisible = selecting

            // The bar covers the bottom of the list; without this the last row could never be
            // scrolled fully into view while a selection is active
            updateRecyclerBottomPadding(selecting)
        }

        if (selecting) {
            selectionBarCount.text = resources.getQuantityString(
                Plurals.selected_count,
                selectedCount,
                selectedCount,
            )
        }
    }

    /**
     * Grows the list's bottom padding by the selection bar height.
     *
     * The padding is recomputed from the value the list had before any bar was shown, so
     * repeated renders (which happen on every log batch) can not accumulate it.
     */
    private fun updateRecyclerBottomPadding(selecting: Boolean) {
        val recycler = binding.logsRecycler

        if (recyclerBaseBottomPadding < 0) recyclerBaseBottomPadding = recycler.paddingBottom

        val barHeight = resources.getDimensionPixelSize(R.dimen.logs_selection_bar_height)
        val extra = if (selecting) barHeight else 0

        if (recycler.paddingBottom != recyclerBaseBottomPadding + extra) {
            recycler.setPadding(
                recycler.paddingLeft,
                recycler.paddingTop,
                recycler.paddingRight,
                recyclerBaseBottomPadding + extra,
            )
        }
    }

    private fun FragmentLogsBinding.processPaused(paused: Boolean) {
        // The menu may not be inflated yet (a freshly created view renders before the
        // activity populates the options menu): findItem() returns null there.
        toolbar.menu.findItem(R.id.pause_item)?.apply {
            setIcon(if (paused) Icons.ic_play else Icons.ic_pause)
            setTitle(if (paused) Strings.resume else Strings.pause)
        }

        // The selection bar floats over the same corner: showing both put the FAB behind the
        // bar, half covered and half tappable
        if (paused && !selectionBar.isVisible) {
            scrollFab.show()
        } else {
            scrollFab.hide()
        }
    }

    private fun FragmentLogsBinding.setupToolbarForSelection(
        selecting: Boolean,
        count: Int,
    ) = toolbar.apply {
        val setVisibility = { itemId: Int, visible: Boolean ->
            menu.findItem(itemId)?.isVisible = visible
        }
        val visibleDuringSelection = { itemId: Int -> setVisibility(itemId, selecting) }
        val invisibleDuringSelection = { itemId: Int -> setVisibility(itemId, !selecting) }
        val visibleOnlyInDefault = { itemId: Int ->
            setVisibility(
                itemId,
                !selecting,
            )
        }

        visibleOnlyInDefault(R.id.pause_item)
        visibleDuringSelection(R.id.select_all_item)
        invisibleDuringSelection(R.id.search_item)
        invisibleDuringSelection(R.id.filters_item)
        visibleDuringSelection(R.id.selected_item)
        // Only the parents: their children live in a sub menu and are not visible to
        // Menu.findItem(), which returned null and left the groups on screen during selection
        visibleOnlyInDefault(R.id.notes_menu_item)
        visibleOnlyInDefault(R.id.tools_menu_item)
        visibleOnlyInDefault(R.id.exit_item)
        // The share group is deliberately in neither list: it acts on the selection while
        // selecting and on the visible rows otherwise, so it has to stay on screen in both

        title = when {
            selecting -> resources.getQuantityString(Plurals.selected_count, count, count)
            else -> getString(Strings.app_name)
        }

        if (selecting) {
            setupCloseButton()

            setNavigationOnClickListener {
                send(LogsCommand.ClearSelection)
            }
        } else {
            invalidateNavigationButton()
        }
    }

    private fun FragmentLogsBinding.updateLogsList(
        items: List<LogLineItem>,
        paused: Boolean,
        levelsChanged: Boolean,
        appendedTotal: Long,
        sessionGeneration: Long,
    ) {
        try {
            placeholderLayout.root.apply {
                if (items.isEmpty()) {
                    // Only start the reveal once: restarting it on every refresh tick kept
                    // pushing the 1 s delay forward while the animation was running
                    if (alpha == 0f) {
                        animate()
                            .alpha(1f)
                            .setStartDelay(1000)
                            .setDuration(200)
                    }
                } else if (alpha != 0f) {
                    // Idempotent: called on every refresh tick, touching the animator when
                    // the placeholder is already hidden is wasted work
                    animate().cancel()
                    alpha = 0f
                }
            }
        } catch (throwable: Throwable) {
            Log.w(LOGS_LOG_TAG, "placeholder update failed", throwable)
        }

        // Rows are replaced with exact range notifications now, so RecyclerView keeps the
        // reading position on its own (it offsets the visible holders when rows are evicted
        // above them). Saving and restoring the LayoutManager state on every refresh tick only
        // allocated a Parcelable three times a second.
        //
        // Follow only while the user is at the tail. Tracked as explicit state (see followTail):
        // inferring it from canScrollVertically() made the result depend on whether the first
        // render of a recreated view ran before or after its first layout pass.
        val wasAtBottom = followTail

        // The list adapter applies row changes incrementally (append/evict), so a new tail id
        // tells us whether anything new was rendered at all. Counting rows does not: a full
        // buffer evicts exactly as many rows as it appends.
        val lastId = items.lastOrNull()?.logLineId ?: -1L
        val appended = lastId != lastRenderedLastId

        adapter.submitList(items) {
            try {
                // A paused list only means "do not follow the tail": its rows stay live, so
                // nothing may touch the reading position either
                if (!paused) {
                    if (wasAtBottom) {
                        // Only when rows actually appeared: scrolling a list that is already at
                        // the bottom costs a layout pass per refresh tick
                        if (appended || levelsChanged) scrollLogToBottom()
                    } else if (levelsChanged) {
                        // A different level set means a different list. Keeping the old scroll
                        // anchor made a 40-row "only E" result open at its *end* (the offset is
                        // clamped to the new size), which reads as "the level filter did nothing"
                        logsRecycler.scrollToPosition(0)
                    }
                }
            } catch (throwable: Throwable) {
                // The commit callback runs on the main thread after render() returned, so
                // an exception here escapes the render guard entirely
                Log.w(LOGS_LOG_TAG, "scroll after submit failed", throwable)
            }

            try {
                // The chip is how the user learns about lines while reading history; while
                // the tail is visible there is nothing to miss
                if (wasAtBottom) {
                    // Followed sample: everything appended so far has been seen
                    followedAppendedTotal = appendedTotal
                    followedSessionGeneration = sessionGeneration
                    if (lastId >= 0L) followedLastVisibleId = lastId
                    updateNewLogsChip(0L)
                } else {
                    // Only rows the list would actually show count: hidden lines (filters,
                    // secrets-only, level chips) must not light the chip up for nothing
                    updateNewLogsChip(countNewVisibleRows(items, followedLastVisibleId))
                }
            } catch (throwable: Throwable) {
                Log.w(LOGS_LOG_TAG, "unread counter update failed", throwable)
            }

            lastRenderedLastId = lastId
        }
    }

    /**
     * How many lines arrived since the list stopped following the tail.
     *
     * The buffer counts every line it appended in this session and never counts an eviction, so
     * the difference to the sample taken while following is exact - and O(1). Counting the
     * rendered rows instead (a binary search by the followed id) capped the answer at the buffer
     * size, which is why a full buffer showed "40000 new lines" forever.
     */
    private fun newLinesSinceFollowed(appendedTotal: Long, sessionGeneration: Long): Long {
        // A cleared buffer starts a new session: the sample belongs to the previous one, even
        // if a fast refill already pushed appendedTotal back above it
        if (sessionGeneration != followedSessionGeneration) {
            followedSessionGeneration = sessionGeneration
            followedAppendedTotal = appendedTotal
            return 0L
        }

        // A cleared buffer restarts its counter: the anchor belongs to the previous session
        if (appendedTotal < followedAppendedTotal) {
            followedAppendedTotal = appendedTotal
            return 0L
        }

        return appendedTotal - followedAppendedTotal
    }

    private fun FragmentLogsBinding.updateNewLogsChip(count: Long) {
        // Called on every refresh tick: touching a view with the same value costs a layout
        // pass and an invalidation for nothing
        if (count == lastNewLogsCount) return

        lastNewLogsCount = count

        if (count <= 0) {
            newLogsChip.isVisible = false
            return
        }

        newLogsChip.text = newLogsChip.context.getString(Strings.new_logs_chip, count)
        newLogsChip.isVisible = true
    }

    private fun FragmentLogsBinding.scrollLogToBottom() {
        if (adapter.itemCount == 0) return

        logsRecycler.stopScroll()
        logsRecycler.scrollToPosition(adapter.itemCount - 1)

        // `scrollToPosition` only queues the position; it is applied by the next layout pass,
        // and rows that arrive in between move the tail past it - the list then stopped one
        // screen short, which is exactly what "tapping the new-lines chip does nothing" looked
        // like. Re-anchor once after that pass, and only if it is really still not at the end.
        logsRecycler.post {
            if (!followTail || view == null) return@post

            if (logsRecycler.canScrollVertically(1) && adapter.itemCount > 0) {
                logsRecycler.scrollToPosition(adapter.itemCount - 1)
            }
        }
    }

    /**
     * Opens the system share sheet with [text] as plain text.
     *
     * The intent is built here instead of going through `Context.shareIntent()`: this one also
     * carries EXTRA_SUBJECT, which mail and note apps show as the title of the shared item.
     */
    private fun shareText(text: String) {
        // The effect is delivered only while the view is there, but a chooser started from a
        // detached fragment would throw inside the failure handler below as well
        if (view == null) return

        runCatching {
            val share = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, text)
                putExtra(Intent.EXTRA_SUBJECT, getString(Strings.share_subject))
            }

            startActivity(Intent.createChooser(share, getString(Strings.share)))
        }.onFailure { throwable ->
            // A payload the chooser cannot carry (or no app able to receive it) must not take
            // the screen down: the share entry would look like it crashed the app
            if (throwable is CancellationException) throw throwable
            Log.w(LOGS_LOG_TAG, "sharing text failed", throwable)
            snackbar(Strings.share_failed)
        }
    }

    /**
     * Export options (format + device info) shown before the system document picker.
     *
     * The range is *stated*, not offered: an export already carries the active query, the
     * filters and the selection ("the same range copy selected / export selected use"), so a
     * "apply the current filter" switch could only ever produce the same file.
     *
     * @param selectionCount how many selected rows the export is going to contain; 0 means
     *   "what the list shows"
     */
    private fun showExportOptionsDialog(
        selectionCount: Int,
        onConfirm: (ExportLogsOptions) -> Unit,
    ) {
        val context = context ?: return

        val optionsBinding = DialogExportOptionsBinding.inflate(LayoutInflater.from(context))

        optionsBinding.exportFormatGroup.check(
            when (exportOptions.format) {
                ExportLogsFormat.TXT -> R.id.export_format_txt
                ExportLogsFormat.CSV -> R.id.export_format_csv
                ExportLogsFormat.JSON -> R.id.export_format_json
            },
        )
        optionsBinding.exportDeviceInfo.isChecked = exportOptions.includeDeviceInfo
        optionsBinding.exportRangeNote.text = if (selectionCount > 0) {
            getString(Strings.export_options_range_selected, selectionCount)
        } else {
            getString(Strings.export_options_range_visible, lastVisibleLogs.size)
        }

        MaterialAlertDialogBuilder(context)
            .setTitle(Strings.export_options_title)
            .setView(optionsBinding.root)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(Strings.export_action) { _, _ ->
                val format = when (optionsBinding.exportFormatGroup.checkedRadioButtonId) {
                    R.id.export_format_csv -> ExportLogsFormat.CSV
                    R.id.export_format_json -> ExportLogsFormat.JSON
                    else -> ExportLogsFormat.TXT
                }

                val options = ExportLogsOptions(
                    format = format,
                    includeDeviceInfo = optionsBinding.exportDeviceInfo.isChecked,
                )

                onConfirm(options)
            }
            .show()
    }

    /**
     * Suggests the file name for the picked format.
     *
     * The name comes from the "log file extension" setting (`.log`, `.txt`, `.log.gz`): a CSV
     * or JSON export must not be saved under a name claiming to be a `.log`. TXT keeps the
     * suggestion as-is (including the gzip suffix, the gzip setting covers that format).
     */
    private fun exportFilename(suggested: String): String {
        val format = exportOptions.format

        if (format == ExportLogsFormat.TXT) return suggested

        val base = suggested
            .removeSuffix(".log.gz")
            .removeSuffix(".txt")
            .removeSuffix(".log")

        return "$base.${format.extension}"
    }

    /** The destination shown in the result report: the readable tail of the picked URI. */
    private fun exportDestination(uri: Uri): String = uri.lastPathSegment ?: uri.toString()

    /**
     * "Exporting…" for the whole write plus the two export entries disabled.
     *
     * The write happens after the picker returns and can take seconds on a 200 000 line
     * buffer; without this the screen looked dead and a second tap opened a second picker.
     */
    private fun showExportInProgress() {
        val root = view?.let { binding.root } ?: return

        setExportMenuEnabled(false)

        exportInProgressSnackbar?.dismiss()
        exportInProgressSnackbar = Snackbar
            .make(root, Strings.export_in_progress, Snackbar.LENGTH_INDEFINITE)
            .also { it.show() }
    }

    private fun hideExportInProgress() {
        exportInProgressSnackbar?.dismiss()
        exportInProgressSnackbar = null

        if (view != null) setExportMenuEnabled(true)
    }

    private fun setExportMenuEnabled(enabled: Boolean) {
        val menu = binding.toolbar.menu

        menu.findItem(R.id.export_selected_item)?.isEnabled = enabled
        menu.findItem(R.id.save_current_log_item)?.isEnabled = enabled
    }

    private fun snackbar(messageRes: Int) {
        // `view` is null between onDestroyView and the next onCreateView: the binding is gone
        // then, and several callers run after a suspension, so this is the one place that has
        // to answer "nothing to show" instead of throwing
        val root = view ?: return
        Snackbar.make(root, messageRes, Snackbar.LENGTH_SHORT).show()
    }

    private fun snackbar(messageRes: Int, vararg args: Any) {
        val root = view ?: return
        Snackbar.make(root, getString(messageRes, *args), Snackbar.LENGTH_LONG).show()
    }
}

/**
 * [runCatching] that does not swallow coroutine cancellation.
 *
 * `runCatching { suspendCall() }` catches [CancellationException] as well: when the view's
 * lifecycle scope is cancelled (rotation, navigation, a re-created activity) the coroutine kept
 * running after the suspension point, reached the UI with a destroyed binding and crashed with
 * a NullPointerException. Rethrowing keeps cancellation a cancellation, so the sibling
 * coroutines that were cancelled midway stop where they are.
 */
private suspend fun <T> runCatchingCancellable(block: suspend () -> T): Result<T> = try {
    Result.success(block())
} catch (cancellation: CancellationException) {
    throw cancellation
} catch (throwable: Throwable) {
    Result.failure(throwable)
}

// Diagnostics: visible in logcat (and in LogFox itself) for release builds too
private const val LOGS_LOG_TAG = "LogFoxLogs"


/** Level chips survive a fragment/view recreation (see onSaveInstanceState). */
private const val KEY_LEVEL_FILTERS = "logfox_level_filters"

/**
 * Level name no [LogLevel] has: mirrors "nothing selected" to the virtual display, whose filter
 * uses an empty level set for "every level".
 */
private const val VIRTUAL_DISPLAY_NO_LEVEL = ""
private const val KEY_FOLLOW_TAIL = "logfox_follow_tail"
private const val KEY_FOLLOWED_APPENDED_TOTAL = "logfox_followed_appended_total"
private const val KEY_FOLLOWED_SESSION_GENERATION = "logfox_followed_session_generation"

/**
 * How long the buffer may stay silent before returning to the screen restarts collection.
 *
 * logcat can wedge with its process alive: the pipe then never produces another line and a
 * blocking reader waits forever. A quiet device also produces no lines for a while, so the
 * threshold is generous - and the check only runs when the user comes back to the list.
 */
private const val STALE_RESTART_MS = 45_000L

/**
 * Ages beyond this are a clock jump, not a silent pipeline: the newest line cannot honestly be
 * a day old while the user is looking at the screen. Skips the restart in that case.
 */
private const val CLOCK_JUMP_IGNORE_MS = 24 * 60 * 60 * 1000L

/** Count-only summary updates are throttled to this interval; a level change applies at once. */
private const val SUMMARY_MIN_INTERVAL_MS = 500L

/**
 * How many rows the statistics pass counts before it checks whether it was cancelled: the
 * dialog recomputes on every tick and cancels the previous pass, which only stops if the loop
 * looks at its coroutine state.
 */
private const val STATS_CANCELLATION_STRIDE = 4096

/**
 * Minimum spacing between two statistics passes while the dialog is open.
 *
 * The list instance changes on every tick, so the identity guard never held and the dialog
 * cancelled and restarted a full O(n) histogram pass on every frame - with a 40k-row list that
 * was a continuous background scan plus one unused result per tick. The refresh is now
 * scheduled instead: the pass reads the rows that are current when it runs, so intermediate
 * ticks collapse into one computation.
 */
private const val STATS_REFRESH_INTERVAL_MS = 500L

/** De-bounce for mirroring the filter: one `am start` per settled change, not per frame. */
private const val MIRROR_FILTER_DEBOUNCE_MS = 400L

/**
 * Human readable size for the export report.
 *
 * A local helper instead of `DeviceSnapshot.fmtBytes`: the fragment only needs three buckets
 * and must not pull the crash-diagnosis model into the log screen's UI code.
 */
private fun exportSize(bytes: Long): String = when {
    bytes < 1024L -> "$bytes B"
    bytes < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
    else -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
}
