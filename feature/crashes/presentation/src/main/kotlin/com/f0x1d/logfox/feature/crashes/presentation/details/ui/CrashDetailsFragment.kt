package com.f0x1d.logfox.feature.crashes.presentation.details.ui

import com.f0x1d.logfox.feature.crashes.api.data.MappingImportResult

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.text.Spannable
import android.text.style.BackgroundColorSpan
import android.view.LayoutInflater
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.widget.SearchView
import androidx.core.text.toSpannable
import androidx.core.view.isVisible
import androidx.fragment.app.viewModels
import androidx.navigation.fragment.findNavController
import com.f0x1d.logfox.core.compat.notificationsChannelsAvailable
import com.f0x1d.logfox.core.context.shareFileIntent
import com.f0x1d.logfox.core.context.shareIntent
import com.f0x1d.logfox.core.context.viewTextFile
import com.f0x1d.logfox.core.copy.copyText
import com.f0x1d.logfox.core.tea.BaseStoreFragment
import com.f0x1d.logfox.core.ui.base.ext.snackbar
import com.f0x1d.logfox.core.ui.dialog.currentFragment
import com.f0x1d.logfox.core.ui.dialog.showAreYouSureDeleteDialog
import com.f0x1d.logfox.core.ui.dialog.showEditTextDialog
import com.f0x1d.logfox.core.ui.dialog.showAreYouSureDialog
import com.f0x1d.logfox.core.ui.glide.loadIcon
import com.f0x1d.logfox.core.ui.icons.Icons
import com.f0x1d.logfox.core.ui.theme.Colors
import com.f0x1d.logfox.core.ui.view.setClickListenerOn
import com.f0x1d.logfox.core.ui.view.setupBackButtonForNavController
import com.f0x1d.logfox.feature.crashes.api.model.AppCrash
import com.f0x1d.logfox.feature.crashes.api.model.ProcessExitInfo
import com.f0x1d.logfox.feature.notes.domain.SaveNoteUseCase
import com.f0x1d.logfox.feature.crashes.presentation.R
import com.f0x1d.logfox.feature.crashes.presentation.databinding.DialogReplaceBinding
import com.f0x1d.logfox.feature.crashes.presentation.databinding.FragmentCrashDetailsBinding
import com.f0x1d.logfox.feature.crashes.presentation.details.CrashDetailsCommand
import com.f0x1d.logfox.feature.crashes.presentation.details.CrashDetailsSideEffect
import com.f0x1d.logfox.feature.crashes.presentation.details.CrashDetailsState
import com.f0x1d.logfox.feature.crashes.presentation.details.CrashDetailsViewModel
import com.f0x1d.logfox.feature.crashes.presentation.details.CrashDetailsViewState
import com.f0x1d.logfox.feature.strings.Strings
import com.f0x1d.logfox.feature.navigation.api.Directions
import com.f0x1d.logfox.core.ui.dialog.showCallbackDialog
import android.util.Log
import com.google.android.material.snackbar.Snackbar
import androidx.lifecycle.lifecycleScope
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject
import dev.chrisbanes.insetter.applyInsetter

/** How long the search box waits after the last keystroke before scanning a multi-MB log. */
private const val SEARCH_DEBOUNCE_MS = 250L

@AndroidEntryPoint
internal class CrashDetailsFragment :
    BaseStoreFragment<
        FragmentCrashDetailsBinding,
        CrashDetailsViewState,
        CrashDetailsState,
        CrashDetailsCommand,
        CrashDetailsSideEffect,
        CrashDetailsViewModel,
        >() {

    override val viewModel by viewModels<CrashDetailsViewModel>()

    @Inject
    internal lateinit var saveNoteUseCase: SaveNoteUseCase

    private var highlightsApplied = false

    /** Log + match ranges the current highlight spans were built for (see render). */
    private var lastHighlightKey: Triple<String, List<IntRange>, Boolean>? = null

    /** App whose icon was already requested; setupFor runs on every render. */
    private var iconPackageLoaded: String? = null

    /** Log currently shown in the text views (compared by reference: no multi-MB `toString()`). */
    private var shownLog: String? = null

    /** Whether the text was last assigned to the wrapping TextView (switches need the other one). */
    private var shownLogWrap: Boolean? = null

    /** Chinese diagnosis currently shown in the diagnosis card (null = hidden). */
    private var shownDiagnosis: String? = null

    /** Exit reasons already rendered into the exit reasons card (compared structurally). */
    private var shownExitReasons: List<ProcessExitInfo> = emptyList()

    private val exitReasonTimeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

    /** Pending debounced search keystroke. */
    private var searchDebounceJob: Job? = null

    /** Text size already applied to the log views (setTextSize re-lays out multi-MB text). */
    private var appliedTextSize = -1f

    /** Last blacklist flag whose menu icon/title was applied. */
    private var appliedBlacklisted: Boolean? = null

    private data class MenuFlags(
        val notifications: Boolean,
        val wrapLines: Boolean,
        val dumpAvailable: Boolean,
        val mappingAvailable: Boolean,
        val diagnosisAvailable: Boolean,
    )

    private var lastMenuFlags: MenuFlags? = null

    private val zipCrashLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip"),
    ) {
        it?.let { uri -> send(CrashDetailsCommand.ExportCrashToZip(uri)) }
    }

    private val mappingLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        uri?.let { send(CrashDetailsCommand.ImportMapping(it)) }
    }

    // no plain because android will append .txt itself
    private val exportCrashLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("text/*"),
    ) {
        it?.let { uri -> send(CrashDetailsCommand.ExportCrashToFile(uri)) }
    }

    private var pendingReportFormat = "md"

    private val reportLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("text/*"),
    ) {
        it?.let { uri -> send(CrashDetailsCommand.ExportCrashReport(uri, pendingReportFormat)) }
    }

    private val closeSearchOnBackPressedCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            binding.searchItem.collapseActionView()
        }
    }

    override fun inflateBinding(inflater: LayoutInflater, container: ViewGroup?) = FragmentCrashDetailsBinding.inflate(inflater, container, false)

    /**
     * All render caches describe the *current* view hierarchy. `render` only re-applies text,
     * spans, icon requests, text size and flags when their cached value differs, so keeping them
     * across onDestroyView made the recreated view after a rotation show a completely blank
     * log/diagnosis/exit-reasons card (the caches still said "already rendered").
     */
    private fun resetViewCaches() {
        highlightsApplied = false
        lastHighlightKey = null
        iconPackageLoaded = null
        shownLog = null
        shownLogWrap = null
        shownDiagnosis = null
        shownExitReasons = emptyList()
        appliedTextSize = -1f
        appliedBlacklisted = null
        lastMenuFlags = null
        crashMissingHandled = false
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        // Reset before super.onViewCreated(): it starts the state collectors.
        resetViewCaches()
        super.onViewCreated(view, savedInstanceState)
    }

    override fun onDestroyView() {
        searchDebounceJob?.cancel()
        searchDebounceJob = null
        resetViewCaches()
        super.onDestroyView()
    }

    override fun FragmentCrashDetailsBinding.onViewCreated(
        view: View,
        savedInstanceState: Bundle?,
    ) {
        scrollView.applyInsetter {
            type(navigationBars = true) {
                padding(vertical = true)
            }
        }

        toolbar.setupBackButtonForNavController()
        toolbar.menu.apply {
            setClickListenerOn(R.id.wrap_lines_item) {
                send(CrashDetailsCommand.WrapLinesClicked)
            }
            setClickListenerOn(R.id.import_mapping_item) {
                send(CrashDetailsCommand.ImportMappingClicked)
            }
            setClickListenerOn(R.id.clear_mapping_item) {
                send(CrashDetailsCommand.ClearMappingClicked)
            }
            setClickListenerOn(R.id.replace_item) {
                send(CrashDetailsCommand.ShowReplaceDialog)
            }
            setClickListenerOn(R.id.clear_replace_item) {
                send(CrashDetailsCommand.ClearReplace)
            }
            setClickListenerOn(R.id.text_smaller_item) {
                send(CrashDetailsCommand.DecreaseTextSize)
            }
            setClickListenerOn(R.id.text_larger_item) {
                send(CrashDetailsCommand.IncreaseTextSize)
            }
            setClickListenerOn(R.id.info_item) {
                send(CrashDetailsCommand.OpenAppInfoClicked)
            }
            setClickListenerOn(R.id.notifications_item) {
                send(CrashDetailsCommand.OpenNotificationSettingsClicked)
            }
            setClickListenerOn(R.id.blacklist_item) {
                send(CrashDetailsCommand.BlacklistClicked)
            }
            setClickListenerOn(R.id.delete_item) {
                send(CrashDetailsCommand.DeleteClicked)
            }
            setClickListenerOn(R.id.save_as_note_item) {
                saveAsNote()
            }
            setClickListenerOn(R.id.copy_diagnosis_item) {
                send(CrashDetailsCommand.CopyDiagnosis)
            }
            setClickListenerOn(R.id.ai_explain_item) {
                // Optional remote LLM explanation: a standalone screen that needs no crash state,
                // only the diagnosis text the rules already produced and the top of the log
                val state = viewModel.domainState.value
                startActivity(
                    com.f0x1d.logfox.feature.crashes.presentation.ai.crashAiExplainIntent(
                        requireContext(),
                        state.diagnosisText,
                        state.crashLog ?: state.originalCrashLog,
                    ),
                )
            }
            setClickListenerOn(R.id.export_report_md_item) {
                pendingReportFormat = "md"
                send(CrashDetailsCommand.ExportCrashReportClicked("md"))
            }
            setClickListenerOn(R.id.export_report_json_item) {
                pendingReportFormat = "json"
                send(CrashDetailsCommand.ExportCrashReportClicked("json"))
            }
            setClickListenerOn(R.id.export_report_txt_item) {
                pendingReportFormat = "txt"
                send(CrashDetailsCommand.ExportCrashReportClicked("txt"))
            }
            setClickListenerOn(R.id.dump_item) {
                send(CrashDetailsCommand.ViewLogDumpClicked)
            }
        }
        searchItem.setOnActionExpandListener(
            object : MenuItem.OnActionExpandListener {
                override fun onMenuItemActionCollapse(item: MenuItem): Boolean {
                    closeSearchOnBackPressedCallback.isEnabled = false
                    return true
                }

                override fun onMenuItemActionExpand(item: MenuItem): Boolean {
                    closeSearchOnBackPressedCallback.isEnabled = true
                    return true
                }
            },
        )
        (searchItem.actionView as SearchView).setOnQueryTextListener(
            object : SearchView.OnQueryTextListener {
                override fun onQueryTextSubmit(query: String?): Boolean = true

                override fun onQueryTextChange(newText: String?): Boolean {
                    if (newText == null) return false

                    // Debounced: every keystroke used to start a full scan of a multi-MB log
                    searchDebounceJob?.cancel()
                    searchDebounceJob = viewLifecycleOwner.lifecycleScope.launch {
                        delay(SEARCH_DEBOUNCE_MS)
                        send(CrashDetailsCommand.SearchInLog(newText))
                    }
                    return true
                }
            },
        )

        copyButton.setOnClickListener {
            send(CrashDetailsCommand.CopyCrashLog)
        }

        shareButton.setOnClickListener {
            send(CrashDetailsCommand.ShareCrashLog)
        }

        exportButton.setOnClickListener {
            send(CrashDetailsCommand.ExportCrashToFileClicked)
        }

        zipButton.setOnClickListener {
            send(CrashDetailsCommand.ExportCrashToZipClicked)
        }

        requireActivity().onBackPressedDispatcher.apply {
            addCallback(viewLifecycleOwner, closeSearchOnBackPressedCallback)
        }
    }

    private var crashMissingHandled = false

    private fun closeBecauseCrashIsMissing() {
        if (!isAdded) return

        // Shown on the activity: this fragment is popped right away
        activity?.findViewById<View>(android.R.id.content)?.snackbar(getString(Strings.crash_deleted))
        runCatching { findNavController().popBackStack() }
    }

    override fun render(state: CrashDetailsViewState) {
        val diagnosisAvailable = !state.diagnosisText.isNullOrEmpty()
        val flags = MenuFlags(
            notifications = notificationsChannelsAvailable &&
                state.useSeparateNotificationsChannelsForCrashes,
            wrapLines = state.wrapCrashLogLines,
            dumpAvailable = state.crash?.logDumpFile != null,
            mappingAvailable = state.mappingAvailable,
            diagnosisAvailable = diagnosisAvailable,
        )

        // Touching MenuItem.isVisible/isChecked unconditionally goes through MenuItemImpl's
        // invalidate path; a render happens on every search debounce, wrap toggle and font size.
        if (flags != lastMenuFlags) {
            lastMenuFlags = flags
            binding.toolbar.menu.apply {
                findItem(R.id.notifications_item).isVisible = flags.notifications
                findItem(R.id.wrap_lines_item).isChecked = flags.wrapLines
                findItem(R.id.dump_item).isVisible = flags.dumpAvailable
                findItem(R.id.clear_mapping_item).isVisible = flags.mappingAvailable
                findItem(R.id.copy_diagnosis_item).isVisible = flags.diagnosisAvailable
                findItem(R.id.ai_explain_item).isVisible = flags.diagnosisAvailable
                findItem(R.id.export_report_md_item).isVisible = flags.diagnosisAvailable
                findItem(R.id.export_report_json_item).isVisible = flags.diagnosisAvailable
                findItem(R.id.export_report_txt_item).isVisible = flags.diagnosisAvailable
            }
        }

        // Chinese crash diagnosis card (CrashLens engine): only re-set the text when it changed
        // so that typing in search or toggling wrap does not reset its text selection/scroll
        if (shownDiagnosis != state.diagnosisText) {
            shownDiagnosis = state.diagnosisText
            binding.diagnosisCard.isVisible = !state.diagnosisText.isNullOrEmpty()
            binding.diagnosisText.text = state.diagnosisText.orEmpty()
        }

        // System exit history (Android 11+): empty on older devices and for apps the system
        // keeps quiet about, in which case the whole card stays hidden
        if (shownExitReasons != state.exitReasons) {
            shownExitReasons = state.exitReasons
            binding.exitReasonsCard.isVisible = state.exitReasons.isNotEmpty()
            binding.exitReasonsContainer.removeAllViews()
            state.exitReasons.forEach { exitInfo ->
                binding.exitReasonsContainer.addView(exitReasonRow(exitInfo))
            }
        }

        // Switch visibility here and not inside setupFor(): the preference is applied
        // by a separate command, and setupFor() is skipped while the crash is not
        // loaded yet - that made the switch appear checked while wrapping was off
        // (F0x1d/LogFox#263)
        binding.logText.isVisible = state.wrapCrashLogLines
        binding.logTextScrollableContainer.isVisible = state.wrapCrashLogLines.not()

        val textSize = state.textSize.toFloat()

        if (appliedTextSize != textSize) {
            appliedTextSize = textSize
            binding.logText.textSize = textSize
            binding.logTextScrollable.textSize = textSize
        }

        state.crash?.let { binding.setupFor(it, state.crashLog) }

        // Restored navigation, a notification tap after cleanup or a deletion from another
        // screen can point at a crash that is gone; an empty details screen looks broken
        if (state.loaded && state.crash == null && !crashMissingHandled) {
            crashMissingHandled = true
            binding.root.post { closeBecauseCrashIsMissing() }
        }

        binding.toolbar.menu.findItem(R.id.blacklist_item).apply {
            if (state.blacklisted == null) {
                isVisible = false
                appliedBlacklisted = null
            } else {
                isVisible = true
                // setIcon/setTitle invalidate the menu item; render runs on every keystroke
                if (appliedBlacklisted != state.blacklisted) {
                    appliedBlacklisted = state.blacklisted
                    setIcon(if (state.blacklisted) Icons.ic_check_circle else Icons.ic_block)
                    setTitle(
                        if (state.blacklisted) Strings.remove_from_blacklist else Strings.add_to_blacklist,
                    )
                }
            }
        }

        // ApplyReplace clears the query in state; the SearchView must not keep showing the old
        // text (the page then claimed to be searching while nothing was highlighted)
        val searchView = binding.searchItem.actionView as? SearchView
        if (searchView != null && state.searchQuery.isEmpty() && searchView.query.isNotEmpty()) {
            searchView.setQuery("", false)
        }

        state.crashLog?.let { log ->
            if (state.searchMatchRanges.isNotEmpty()) {
                // Building the spans copies the whole log (multi-megabyte ANR traces) and creates
                // up to 1000 span objects. Do it only when the log or the matches changed: every
                // other state change (text size, wrap, blacklist, mapping) re-rendered too.
                // wrapCrashLogLines is part of the key: only the visible TextView is updated, so
                // toggling wrap has to re-apply the highlighted text to the other one
                val key = Triple(log, state.searchMatchRanges, state.wrapCrashLogLines)

                if (key != lastHighlightKey) {
                    lastHighlightKey = key

                    val span = log.toSpannable()
                    val highlightColor = requireContext().getColor(Colors.md_theme_primaryContainer)
                    state.searchMatchRanges.forEach { range ->
                        // Ranges can belong to an older text (a mapping import reloads the log
                        // while a scan is in flight): clamp so setSpan cannot throw on the main
                        // thread with IndexOutOfBoundsException
                        val start = range.first.coerceIn(0, span.length)
                        val end = (range.last + 1).coerceIn(start, span.length)

                        if (end <= start) return@forEach

                        span.setSpan(
                            BackgroundColorSpan(highlightColor),
                            start,
                            end,
                            Spannable.SPAN_EXCLUSIVE_EXCLUSIVE,
                        )
                    }
                    // Only the visible one: the other used to lay out the whole multi-MB span too
                    if (state.wrapCrashLogLines) {
                        binding.logText.setText(span, TextView.BufferType.SPANNABLE)
                    } else {
                        binding.logTextScrollable.setText(span, TextView.BufferType.SPANNABLE)
                    }
                }
                highlightsApplied = true
            } else if (highlightsApplied) {
                // Search was closed/cleared - drop the highlight spans once, otherwise
                // they stay on the already rendered text forever
                if (state.wrapCrashLogLines) {
                    binding.logText.setText(log, TextView.BufferType.SPANNABLE)
                } else {
                    binding.logTextScrollable.setText(log, TextView.BufferType.SPANNABLE)
                }
                highlightsApplied = false
                lastHighlightKey = null
            }
        }
    }

    @SuppressLint("InlinedApi")
    override fun handleSideEffect(sideEffect: CrashDetailsSideEffect) {
        when (sideEffect) {
            is CrashDetailsSideEffect.OpenAppInfo -> {
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.fromParts("package", sideEffect.packageName, null)
                }.let(::startActivity)
            }

            is CrashDetailsSideEffect.OpenNotificationSettings -> {
                Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).apply {
                    putExtra(Settings.EXTRA_APP_PACKAGE, requireContext().packageName)
                    putExtra(Settings.EXTRA_CHANNEL_ID, sideEffect.channelId)
                }.let(::startActivity)
            }

            is CrashDetailsSideEffect.ConfirmBlacklist -> {
                showAreYouSureDialog(
                    title = Strings.blacklist,
                    message = Strings.warning_blacklist,
                ) { context ->
                    context.currentFragment<CrashDetailsFragment>()?.submit(CrashDetailsCommand.ConfirmBlacklist)
                }
            }

            is CrashDetailsSideEffect.ConfirmDelete -> {
                showAreYouSureDeleteDialog { context ->
                    context.currentFragment<CrashDetailsFragment>()?.submit(CrashDetailsCommand.ConfirmDelete)
                }
            }

            is CrashDetailsSideEffect.ShowReplace -> {
                showReplaceDialog()
            }

            is CrashDetailsSideEffect.LaunchMappingPicker -> {
                mappingLauncher.launch(arrayOf("text/plain", "application/octet-stream", "*/*"))
            }

            is CrashDetailsSideEffect.MappingImported -> {
                snackbar(mappingImportMessage(sideEffect.result))
            }

            is CrashDetailsSideEffect.CopyText -> {
                requireContext().copyText(sideEffect.text)
                snackbar(Strings.text_copied)
            }

            is CrashDetailsSideEffect.ShareCrashLog -> {
                val file = sideEffect.file

                if (file != null && file.exists()) {
                    // A file keeps the share working for multi-megabyte logs; the text
                    // variant is only a fallback for crashes without a stored log file
                    requireContext().shareFileIntent(file)
                } else {
                    requireContext().shareIntent(sideEffect.text)
                }
            }

            is CrashDetailsSideEffect.Close -> {
                findNavController().popBackStack()
            }

            is CrashDetailsSideEffect.LaunchFileExportPicker -> {
                exportCrashLauncher.launch(sideEffect.filename)
            }

            is CrashDetailsSideEffect.LaunchZipExportPicker -> {
                zipCrashLauncher.launch(sideEffect.filename)
            }

            is CrashDetailsSideEffect.LaunchReportExportPicker -> {
                reportLauncher.launch(sideEffect.filename)
            }

            is CrashDetailsSideEffect.ExportFailed -> {
                // Without this the export silently "succeeded" even when nothing was written.
                // The handler passes the actual exception message, so show it: "cannot open
                // file" alone gave the user no idea what to do next
                val message = sideEffect.message?.takeIf { it.isNotBlank() }

                requireView().snackbar(
                    if (message == null) {
                        getString(Strings.cannot_open_file)
                    } else {
                        getString(Strings.cannot_open_file) + ": " + message
                    },
                )
            }

            is CrashDetailsSideEffect.ExportSucceeded -> {
                snackbar(Strings.file_saved)
            }

            is CrashDetailsSideEffect.ViewLogDump -> {
                requireContext().viewTextFile(sideEffect.file)
            }

            is CrashDetailsSideEffect.LogDumpUnavailable -> {
                snackbar(Strings.cannot_open_file)
            }

            // Business logic side effects are handled by EffectHandler
            else -> Unit
        }
    }

    /**
     * One row of the exit reasons card: `2026-12-20 18:01:02 · 被系统杀死（低内存） · 进程名`
     * with the system's free-form description on a second line.
     *
     * Inflated from a layout instead of building a TextView in code: the old code read the text
     * colour from `TypedValue.data` of `android:textColorPrimary`, which in the Material3 themes
     * is a ColorStateList rather than a colour int - the text came out invisible and the card
     * looked blank.
     */
    private fun exitReasonRow(exitInfo: ProcessExitInfo): View {
        val row = layoutInflater.inflate(R.layout.item_exit_reason, binding.exitReasonsContainer, false)
        val title = row.findViewById<TextView>(R.id.exit_reason_title)
        val description = row.findViewById<TextView>(R.id.exit_reason_description)

        title.text = buildString {
            append(exitReasonTimeFormat.format(Date(exitInfo.timestamp)))
            append(" · ")
            append(exitInfo.reasonLabel)

            val processName = exitInfo.processName.trim()

            if (processName.isNotEmpty()) {
                append(" · ")
                append(processName)
            }
        }

        val descriptionText = exitInfo.description?.trim().orEmpty()

        if (descriptionText.isNotEmpty()) {
            description.text = descriptionText
            description.isVisible = true
        }

        return row
    }

    private fun FragmentCrashDetailsBinding.setupFor(
        appCrash: AppCrash,
        crashLog: String?,
    ) {
        // setupFor runs on every render (each search keystroke included): re-requesting the
        // same icon restarted the Glide request and its animation every time
        if (iconPackageLoaded != appCrash.packageName) {
            iconPackageLoaded = appCrash.packageName
            appLogo.loadIcon(appCrash.packageName)
        }

        appName.text = appCrash.appName ?: getString(Strings.unknown)
        appPackage.text = appCrash.packageName

        // Do not re-set the text on every render (search input, preference changes):
        // it drops the current scroll position and the search highlight spans.
        // Compared against the last rendered log instead of logText.text?.toString(): while a
        // highlight is applied the text is a SpannableString, and toString() copied the whole
        // (multi-megabyte) log on the main thread on every render
        // Compared by reference: `!=` is equals(), which walks the whole multi-MB string
        // on the main thread. Only the visible TextView gets the text: setting both used to
        // lay out two multi-MB copies on every reload/replacement.
        val wrap = logText.isVisible
        if (shownLog !== crashLog || shownLogWrap != wrap) {
            shownLog = crashLog
            shownLogWrap = wrap
            if (wrap) {
                logText.text = crashLog
            } else {
                logTextScrollable.text = crashLog
            }
            highlightsApplied = false
            lastHighlightKey = null
        }
    }

    private val FragmentCrashDetailsBinding.searchItem get() =
        toolbar.menu.findItem(R.id.search_item)

    private fun showReplaceDialog() {
        requireContext().showCallbackDialog(
            tag = "replace_dialog",
            configure = { context, _, builder ->
                val dialogBinding = DialogReplaceBinding.inflate(LayoutInflater.from(context))

                builder
                    .setTitle(Strings.replace)
                    .setView(dialogBinding.root)
                    .setPositiveButton(Strings.replace) { _, _ ->
                        val find = dialogBinding.findText.text?.toString().orEmpty()

                        if (find.isNotEmpty()) {
                            context.currentFragment<CrashDetailsFragment>()?.submit(
                                CrashDetailsCommand.ApplyReplace(
                                    find = find,
                                    replaceWith = dialogBinding.replaceText.text?.toString().orEmpty(),
                                ),
                            )
                        }
                    }
                    .setNegativeButton(android.R.string.cancel, null)
            },
        )
    }

    private fun mappingImportMessage(result: MappingImportResult): String = when (result) {
        is MappingImportResult.Success -> getString(Strings.mapping_imported)

        is MappingImportResult.Failure -> when (result.reason) {
            MappingImportResult.Reason.TOO_LARGE ->
                getString(Strings.mapping_too_large, result.maxBytes / (1024 * 1024))

            MappingImportResult.Reason.TOO_MANY_METHODS ->
                getString(Strings.mapping_too_many_methods, result.maxMethods)

            MappingImportResult.Reason.NOT_A_MAPPING -> getString(Strings.mapping_not_a_mapping)

            MappingImportResult.Reason.UNREADABLE -> getString(Strings.mapping_import_failed)
        }
    }

    /**
     * Copies the whole crash report into a free-form note.
     *
     * Crashes used to be a dead end: you could read them or export a file, but not keep the
     * conclusion anywhere inside the app. The note is editable afterwards and shows up in the
     * Notes screen (and through MCP).
     */
    private fun saveAsNote() {
        val state = viewModel.domainState.value
        val log = state.crashLog ?: state.originalCrashLog

        if (log.isNullOrBlank()) {
            snackbar(Strings.crash_log_empty)
            return
        }

        val context = requireContext()
        val crash = state.crash

        val defaultTitle = buildString {
            append(crash?.appName ?: crash?.packageName ?: getString(Strings.app_name))
            append(" - ")
            append(getString(Strings.save_as_note))
        }

        context.showEditTextDialog(
            title = context.getString(Strings.save_as_note),
            initialText = defaultTitle,
            onSave = { dialogContext, title ->
                val finalTitle = title?.trim().orEmpty().ifBlank { defaultTitle }

                // Resolve the current fragment: after a rotation the retained dialog spec runs
                // with the old fragment instance, whose view is gone (viewLifecycleOwner threw
                // IllegalStateException "Can't access the Fragment View's LifecycleOwner")
                val host = dialogContext.currentFragment<CrashDetailsFragment>()

                host?.viewLifecycleOwner?.lifecycleScope?.launch {
                    // The write is a suspend call into Room without anything protecting this
                    // coroutine: a failing insert (no space left, a locked database) used to take
                    // the whole app down instead of showing that the note was not saved
                    val saved = try {
                        host.saveNoteUseCase(id = null, title = finalTitle, body = log)

                        true
                    } catch (cancellation: CancellationException) {
                        throw cancellation
                    } catch (throwable: Throwable) {
                        Log.w("CrashDetails", "failed to save the crash as a note", throwable)

                        false
                    }

                    if (!saved) {
                        // Always through the current host: `this` may be the pre-rotation
                        // Fragment whose view is already destroyed
                        if (host.isAdded && host.view != null) {
                            host.snackbar(Strings.note_save_failed)
                        }

                        return@launch
                    }

                    if (host.isAdded && host.view != null) {
                        // Jumping straight to the new note saves a trip through the menu:
                        // the whole point of the action is keeping the crash somewhere
                        Snackbar.make(host.binding.root, Strings.note_added, Snackbar.LENGTH_LONG)
                            .setAction(Strings.view) {
                                runCatching {
                                    host.findNavController().navigate(Directions.action_global_notesFragment)
                                }
                            }
                            .show()
                    }
                }
            },
        )
    }

    private fun snackbar(message: CharSequence) {
        Snackbar.make(binding.root, message, Snackbar.LENGTH_LONG).show()
    }

    private fun snackbar(messageRes: Int) {
        Snackbar.make(binding.root, messageRes, Snackbar.LENGTH_SHORT).show()
    }
}
