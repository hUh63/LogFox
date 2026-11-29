package com.f0x1d.logfox.feature.logging.presentation.list.ui

import android.os.Bundle
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.os.bundleOf
import androidx.fragment.app.viewModels
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.f0x1d.logfox.core.context.isHorizontalOrientation
import com.f0x1d.logfox.core.copy.copyText
import com.f0x1d.logfox.core.tea.BaseStoreFragment
import com.f0x1d.logfox.core.ui.icons.Icons
import com.f0x1d.logfox.core.ui.view.invalidateNavigationButton
import com.f0x1d.logfox.core.ui.view.setClickListenerOn
import com.f0x1d.logfox.core.ui.view.setupCloseButton
import com.f0x1d.logfox.feature.filters.api.model.UserFilter
import com.f0x1d.logfox.feature.logging.api.model.LogLevel
import com.f0x1d.logfox.feature.logging.presentation.R
import com.f0x1d.logfox.feature.logging.presentation.databinding.FragmentLogsBinding
import com.f0x1d.logfox.feature.logging.presentation.list.LogsCommand
import com.f0x1d.logfox.feature.logging.presentation.list.LogsSideEffect
import com.f0x1d.logfox.feature.logging.presentation.list.LogsState
import com.f0x1d.logfox.feature.logging.presentation.list.LogsViewModel
import com.f0x1d.logfox.feature.logging.presentation.list.LogsViewState
import com.f0x1d.logfox.feature.logging.presentation.list.adapter.LogsAdapter
import com.f0x1d.logfox.feature.logging.presentation.list.model.LogLineItem
import com.f0x1d.logfox.feature.navigation.api.Directions
import com.f0x1d.logfox.feature.strings.Plurals
import com.f0x1d.logfox.feature.strings.Strings
import com.google.android.material.snackbar.Snackbar
import dagger.hilt.android.AndroidEntryPoint
import dev.chrisbanes.insetter.applyInsetter
import kotlinx.coroutines.CancellationException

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

    /** Last [LogsViewState.listRevision] handed to the adapter. */
    private var lastListRevision = -1L
    private var lastLevelFilters: Set<LogLevel>? = null

    /**
     * Resolved on every access on purpose. The fragment view can be re-created (switching
     * the service backend does exactly that) while the fragment instance survives; a
     * `by lazy` list would keep pointing at the destroyed views, so the buttons the user
     * actually sees had no click listener and could not be selected anymore.
     */
    private fun levelButtons() = listOf(
        binding.levelV to LogLevel.VERBOSE,
        binding.levelD to LogLevel.DEBUG,
        binding.levelI to LogLevel.INFO,
        binding.levelW to LogLevel.WARNING,
        binding.levelE to LogLevel.ERROR,
        binding.levelF to LogLevel.FATAL,
        binding.levelS to LogLevel.SILENT,
    )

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
            onCreateFilterClick = { item ->
                send(LogsCommand.CreateFilterFromLog(item.logLineId))
            },
        )
    }

    private val clearSelectionOnBackPressedCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            send(LogsCommand.ClearSelection)
        }
    }

    private val exportLogsLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("text/*"),
    ) {
        it?.let { uri -> send(LogsCommand.ExportSelectedTo(uri)) }
    }

    private val saveCurrentLogsLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("text/*"),
    ) {
        it?.let { uri -> send(LogsCommand.SaveCurrentLogsTo(uri)) }
    }

    override fun inflateBinding(inflater: LayoutInflater, container: ViewGroup?) = FragmentLogsBinding.inflate(inflater, container, false)

    override fun FragmentLogsBinding.onViewCreated(view: View, savedInstanceState: Bundle?) {
        // A re-created view gets a brand new RecyclerView: force the next render to submit
        // the list again, otherwise the screen came back empty after switching backends
        lastListRevision = -1L
        lastLevelFilters = null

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
                // LogsState.levelFilters. MaterialButton must never toggle itself
                // (app:toggleCheckedStateOnClick="false"), otherwise its highlight changes
                // while the list stays unfiltered - which is exactly what used to happen.
                val current = viewModel.state.value.levelFilters
                val next = if (level in current) current - level else current + level

                Log.w(
                    LOGS_LOG_TAG,
                    "level tap ${level.letter}: ${current.joinToString(" ")} -> " +
                        "${next.joinToString(" ")} (rows=${viewModel.state.value.logs.size})",
                )

                send(LogsCommand.ToggleLevelFilter(level))

                // A level tap is always "show me these rows now": if the list happened to be
                // paused (old builds paused it on every layout change), leaving it paused made
                // the fresh rows appear frozen - no new lines arrived, nothing was filtered.
                if (viewModel.state.value.paused) {
                    send(LogsCommand.Resume)
                }

                // Apply the filter to what is already on screen, without waiting for the
                // state stream: this is the one action whose result the user must see
                // immediately, and a stalled/throttled mapper used to leave every row in
                // place while the summary already said "only S".
                binding.root.post {
                    runCatching { submitRows(viewModel.state.value, next) }
                        .onFailure { Log.w(LOGS_LOG_TAG, "immediate level filter failed", it) }
                }

                if (next.isEmpty()) {
                    snackbar(Strings.level_filter_all)
                } else {
                    snackbar(Strings.level_filter_active, next.joinToString(" ") { it.letter })
                }
            }
        }

        toolbar.menu.apply {
            setClickListenerOn(R.id.pause_item) {
                send(LogsCommand.SwitchState)
            }
            setClickListenerOn(R.id.select_all_item) {
                val visibleIds = adapter.currentList.mapTo(mutableSetOf()) { it.logLineId }
                send(LogsCommand.SelectAll(visibleIds))
            }
            setClickListenerOn(R.id.search_item) {
                send(LogsCommand.OpenSearch)
            }
            setClickListenerOn(R.id.filters_item) {
                send(LogsCommand.OpenFiltersScreen)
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
                send(LogsCommand.ExportSelectedClicked)
            }
            setClickListenerOn(R.id.save_current_log_item) {
                send(LogsCommand.SaveCurrentLogsClicked)
            }
            setClickListenerOn(R.id.clear_item) {
                send(LogsCommand.ClearLogs)
            }
            setClickListenerOn(R.id.restart_logging_item) {
                send(LogsCommand.RestartLogging)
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
        logsRecycler.adapter = adapter
        logsRecycler.addOnScrollListener(
            object : RecyclerView.OnScrollListener() {
                override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                    // Only a real finger drag may pause the flow. Resizing the window
                    // (split screen / freeform), a data set change and our own
                    // scrollToPosition() all end in SCROLL_STATE_IDLE, and pausing on those
                    // froze the list right after every refresh - which is why the log
                    // "stopped" as soon as the app was put into a small window.
                    when (newState) {
                        RecyclerView.SCROLL_STATE_DRAGGING -> send(LogsCommand.Pause)

                        RecyclerView.SCROLL_STATE_IDLE -> {
                            if (viewModel.state.value.paused &&
                                viewModel.state.value.resumeLoggingWithBottomTouch &&
                                !recyclerView.canScrollVertically(1)
                            ) {
                                send(LogsCommand.Resume)
                            }
                        }
                    }
                }
            },
        )

        scrollFab.setOnClickListener {
            if (viewModel.state.value.resumeLoggingWithBottomTouch) {
                send(LogsCommand.Resume)
            } else {
                scrollLogToBottom()
            }
        }

        requireActivity().onBackPressedDispatcher.apply {
            addCallback(viewLifecycleOwner, clearSelectionOnBackPressedCallback)
        }
    }

    override fun render(state: LogsViewState) {
        // The rows go first, and each widget group is isolated: a toolbar that is not
        // inflated yet (menu.findItem() == null) must never stop the list from being
        // filtered. That NPE used to abort render() right after the level summary had been
        // updated, so the summary said "only S" while the adapter kept every row.
        step("rows") { submitRows(state) }
        step("query_and_filters") {
            binding.processQueryAndFilters(
                query = state.query,
                filters = state.filters,
                levels = state.levelFilters,
            )
        }
        step("selected_items") {
            binding.processSelectedItems(
                selecting = state.selecting,
                selectedCount = state.selectedCount,
            )
        }
        step("paused") { binding.processPaused(paused = state.paused) }
        step("level_buttons") {
            levelButtons().forEach { (button, level) ->
                val checked = level in state.levelFilters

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

    private fun submitRows(
        state: LogsViewState,
        levelsOverride: Set<LogLevel>? = null,
    ) {
        val levels = levelsOverride ?: state.levelFilters
        val levelsChanged = levels != lastLevelFilters
        lastLevelFilters = levels
        lastListRevision = state.listRevision

        // Filtered once more right before the adapter sees the rows: a level tap must
        // always reach the list, and the view state is the only other place that filters
        val items = if (levels.isEmpty()) {
            state.logs
        } else {
            state.logs.filter { item -> item.level in levels }
        }

        if (levelsChanged || items.size != state.logs.size) {
            Log.w(
                LOGS_LOG_TAG,
                "render: levelsChanged=$levelsChanged rows=${state.logs.size} -> ${items.size} " +
                    "levels=$levels revision=${state.listRevision}",
            )
        }

        binding.updateLogsList(
            items = items,
            paused = state.paused,
        )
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
                snackbar(Strings.cannot_open_file)
            }

            is LogsSideEffect.CopyText -> {
                requireContext().copyText(sideEffect.text)
                snackbar(Strings.text_copied)
            }

            is LogsSideEffect.LaunchExportPicker -> {
                exportLogsLauncher.launch(sideEffect.filename)
            }

            is LogsSideEffect.LaunchSaveCurrentPicker -> {
                saveCurrentLogsLauncher.launch(sideEffect.filename)
            }

            else -> Unit
        }
    }

    private fun FragmentLogsBinding.processQueryAndFilters(
        query: String?,
        filters: List<UserFilter>,
        levels: Set<LogLevel>,
    ) {
        // Levels get their own full-width line: inside the toolbar the subtitle only got the
        // space left of the title and actions, so "Showing levels: V" was clipped
        val levelSummary = if (levels.isEmpty()) {
            null
        } else {
            getString(Strings.level_filter_active, levels.joinToString(" ") { it.letter })
        }

        levelFilterSummary.text = levelSummary
        levelFilterSummary.visibility = if (levelSummary == null) View.GONE else View.VISIBLE

        val subtitle = buildString {
            if (query != null) {
                append(query)

                if (filters.isNotEmpty()) {
                    append(", ")
                }
            }

            if (filters.isNotEmpty()) {
                append(
                    resources.getQuantityString(Plurals.filters_count, filters.size, filters.size),
                )
            }
        }

        toolbar.subtitle = subtitle.ifEmpty { null }
        placeholderLayout.placeholderText.setText(
            when {
                subtitle.isNotEmpty() || levelSummary != null -> Strings.all_logs_were_filtered_out
                else -> Strings.waiting_for_logs
            },
        )
    }

    private fun FragmentLogsBinding.processSelectedItems(
        selecting: Boolean,
        selectedCount: Int,
    ) {
        clearSelectionOnBackPressedCallback.isEnabled = selecting

        setupToolbarForSelection(
            selecting = selecting,
            count = selectedCount,
        )
    }

    private fun FragmentLogsBinding.processPaused(paused: Boolean) {
        // The menu may not be inflated yet (a freshly created view renders before the
        // activity populates the options menu): findItem() returns null there.
        toolbar.menu.findItem(R.id.pause_item)?.apply {
            setIcon(if (paused) Icons.ic_play else Icons.ic_pause)
            setTitle(if (paused) Strings.resume else Strings.pause)
        }

        if (paused) {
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
        visibleOnlyInDefault(R.id.save_current_log_item)
        visibleOnlyInDefault(R.id.clear_item)
        visibleOnlyInDefault(R.id.restart_logging_item)
        visibleOnlyInDefault(R.id.exit_item)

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
    ) {
        try {
            placeholderLayout.root.apply {
                if (items.isEmpty()) {
                    animate()
                        .alpha(1f)
                        .setStartDelay(1000)
                        .setDuration(200)
                } else {
                    animate().cancel()
                    alpha = 0f
                }
            }
        } catch (throwable: Throwable) {
            Log.w(LOGS_LOG_TAG, "placeholder update failed", throwable)
        }

        // A hard cast to LinearLayoutManager used to throw for the whole duration of a
        // layout pass, and the list never got the new rows: the summary said "only E"
        // while the adapter still showed D/I/W.
        val layoutManager = logsRecycler.layoutManager as? LinearLayoutManager
        val savedState = runCatching { layoutManager?.onSaveInstanceState() }.getOrNull()

        Log.w(
            LOGS_LOG_TAG,
            "submit rows=${items.size} paused=$paused adapter=${adapter.itemCount}",
        )

        // submitList(null) here made AsyncListDiffer take both "empty" fast paths, so the
        // DiffUtil callback never ran: every refresh removed and re-inserted all rows
        adapter.submitList(items) {
            try {
                if (paused) {
                    if (savedState != null) layoutManager?.onRestoreInstanceState(savedState)
                } else {
                    scrollLogToBottom()
                }
            } catch (throwable: Throwable) {
                // The commit callback runs on the main thread after render() returned, so
                // an exception here escapes the render guard entirely
                Log.w(LOGS_LOG_TAG, "scroll after submit failed", throwable)
            }
        }
    }

    private fun FragmentLogsBinding.scrollLogToBottom() {
        if (adapter.itemCount == 0) return

        logsRecycler.stopScroll()
        logsRecycler.scrollToPosition(adapter.itemCount - 1)
    }

    private fun snackbar(messageRes: Int) {
        Snackbar.make(binding.root, messageRes, Snackbar.LENGTH_SHORT).show()
    }

    private fun snackbar(messageRes: Int, vararg args: Any) {
        Snackbar.make(binding.root, getString(messageRes, *args), Snackbar.LENGTH_LONG).show()
    }
}

// Diagnostics: visible in logcat (and in LogFox itself) for release builds too
private const val LOGS_LOG_TAG = "LogFoxLogs"
