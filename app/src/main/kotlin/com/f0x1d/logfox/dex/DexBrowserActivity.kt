package com.f0x1d.logfox.dex

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.inputmethod.EditorInfo
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.f0x1d.logfox.R
import com.f0x1d.logfox.core.context.toast
import com.f0x1d.logfox.databinding.ActivityDexBrowserBinding
import com.f0x1d.logfox.feature.strings.Strings
import com.google.android.material.chip.Chip
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject

/**
 * The DEX browser: pick an installed package, and look at what its APK is made of without
 * leaving the phone.
 *
 * Four tabs over one parsed index: an overview (the SuperAnalysis verdict-free summary), the
 * class list, the string tables and the API references. Everything the screen shows comes from
 * [DexApkIndex]; the parsing happens on `Dispatchers.IO` and every list is capped, because the
 * package under inspection can be a 20 MB APK with 40 000 classes and the device is a phone.
 *
 * Nothing is written to disk and nothing is sent anywhere: the APK is read from the path the
 * package manager reports, in memory.
 */
@AndroidEntryPoint
class DexBrowserActivity : AppCompatActivity() {

    private companion object {
        const val KEY_PACKAGE = "package"
        const val KEY_TAB = "tab"
        const val KEY_QUERY = "query"

        /** Rows a list may hold: enough to scroll, small enough to bind in one frame. */
        const val CLASS_ROWS = 300
        const val STRING_ROWS = 200
        const val API_ROWS = 200

        /** A shorter string query would match half of the string table of any app. */
        const val STRING_MIN_QUERY = 3

        /** Debounce before scanning up to 40 000 class names / API keys on each keystroke. */
        const val SEARCH_DEBOUNCE_MS = 150L

        /** Caps a pasted query so a pathological pattern cannot multiply its cost. */
        const val MAX_QUERY_CHARS = 256

        const val STRING_ROW_LENGTH = 200

        /** Launcher apps offered as one-tap chips. */
        const val MAX_LAUNCHER_CHIPS = 8

        /** Lines of the member dialog before it is cut off. */
        const val MAX_MEMBER_LINES = 240
    }

    private enum class DexTab {
        OVERVIEW,
        CLASSES,
        STRINGS,
        API,
    }

    @Inject
    lateinit var index: DexApkIndex

    @Inject
    lateinit var analyzer: ApkAnalyzer

    private lateinit var binding: ActivityDexBrowserBinding

    private lateinit var adapter: DexEntryAdapter

    private var analysisJob: Job? = null

    /**
     * Guards progress callbacks and stale completion: incrementing this on every new analysis
     * or Cancel invalidates work that is still unwinding on a worker thread.
     */
    @Volatile
    private var analysisGeneration: Long = 0L

    private var searchJob: Job? = null

    private var packageName: String = ""

    private var tab: DexTab = DexTab.OVERVIEW

    private var snapshot: DexApkSnapshot? = null

    private var review: ApkReview? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        binding = ActivityDexBrowserBinding.inflate(layoutInflater)

        setContentView(binding.root)

        adapter = DexEntryAdapter(::onRowClicked)

        binding.dexBrowserList.layoutManager = LinearLayoutManager(this)
        binding.dexBrowserList.adapter = adapter

        binding.dexBrowserToolbar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }
        binding.dexBrowserAnalyzeButton.setOnClickListener { analyze(readPackage()) }
        binding.dexBrowserCancelButton.setOnClickListener { cancelAnalysis() }

        binding.dexBrowserPackage.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE) {
                analyze(readPackage())

                true
            } else {
                false
            }
        }

        binding.dexBrowserTabs.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener

            val next = tabOf(checkedId)

            if (next == tab) return@addOnButtonCheckedListener

            tab = next

            render()
        }

        binding.dexBrowserQuery.doAfterTextChanged { render() }

        packageName = savedInstanceState?.getString(KEY_PACKAGE).orEmpty()

        val savedTab = savedInstanceState?.getInt(KEY_TAB) ?: 0

        tab = DexTab.entries.getOrElse(savedTab) { DexTab.OVERVIEW }

        binding.dexBrowserPackage.setText(packageName)
        binding.dexBrowserQuery.setText(savedInstanceState?.getString(KEY_QUERY).orEmpty())
        binding.dexBrowserTabs.check(buttonOf(tab))

        render()

        if (packageName.isNotEmpty()) analyze(packageName)

        loadLauncherPackages()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)

        outState.putString(KEY_PACKAGE, packageName)
        outState.putInt(KEY_TAB, tab.ordinal)
        outState.putString(KEY_QUERY, binding.dexBrowserQuery.text?.toString().orEmpty())
    }

    // ---------------------------------------------------------------------------------------
    // analysis
    // ---------------------------------------------------------------------------------------

    private fun readPackage(): String = binding.dexBrowserPackage.text?.toString()?.trim().orEmpty()

    /** Parses [requested] on a worker thread; a second request cancels the first one. */
    private fun analyze(requested: String) {
        val target = requested.trim()

        if (target.isEmpty()) return

        analysisJob?.cancel()
        searchJob?.cancel()
        val generation = ++analysisGeneration

        packageName = target
        snapshot = null
        review = null

        if (binding.dexBrowserPackage.text?.toString() != target) {
            binding.dexBrowserPackage.setText(target)
        }

        binding.dexBrowserProgress.isVisible = true
        binding.dexBrowserCancelButton.isVisible = true
        binding.dexBrowserStatus.text = getString(Strings.dex_browser_status_parsing, target)

        analysisJob = lifecycleScope.launch {
            val jobContext = currentCoroutineContext()
            val isCancelled = {
                generation != analysisGeneration ||
                    !jobContext.isActive ||
                    Thread.currentThread().isInterrupted
            }
            var failure: String? = null
            var loadedReview: ApkReview? = null
            var loadedSnapshot: DexApkSnapshot? = null

            try {
                withContext(Dispatchers.IO) {
                    val apkFile = analyzer.apkFile(applicationContext, target)

                    if (apkFile != null && !isCancelled()) {
                        val result = analyzer.review(
                            context = applicationContext,
                            packageName = target,
                            onProgress = { progress -> reportProgress(progress, generation) },
                            isCancelled = isCancelled,
                        )

                        if (result != null && !isCancelled()) {
                            // the review just parsed this APK, so the index answers from its cache
                            loadedReview = result
                            loadedSnapshot = index.snapshot(apkFile, isCancelled = isCancelled)
                        }
                    }
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (throwable: Exception) {
                failure = throwable.message ?: throwable.javaClass.simpleName
            }

            if (isFinishing || isDestroyed) return@launch
            if (isCancelled()) return@launch

            val finalReview = loadedReview

            review = finalReview
            snapshot = loadedSnapshot

            binding.dexBrowserProgress.isVisible = false
            binding.dexBrowserCancelButton.isVisible = false

            binding.dexBrowserStatus.text = when {
                failure != null -> getString(Strings.dex_browser_status_failed, target, failure.orEmpty())
                finalReview == null -> getString(Strings.dex_browser_status_not_installed, target)
                else -> getString(Strings.dex_browser_status_done, finalReview.elapsedMs.toInt())
            }

            render()
        }
    }

    /** Called from the parsing thread once per dex entry. */
    private fun reportProgress(progress: DexScanProgress, generation: Long) {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            // A queued progress callback from a cancelled analysis must not overwrite the idle status
            if (generation != analysisGeneration) return@runOnUiThread

            binding.dexBrowserStatus.text = getString(
                Strings.dex_browser_status_progress,
                progress.index + 1,
                progress.total,
                progress.dexName,
                progress.bytesDone / 1024,
            )
        }
    }

    private fun cancelAnalysis() {
        // Invalidate queued progress callbacks before cancelling the parsing job
        analysisGeneration++
        analysisJob?.cancel()
        searchJob?.cancel()

        binding.dexBrowserProgress.isVisible = false
        binding.dexBrowserCancelButton.isVisible = false
        binding.dexBrowserStatus.setText(Strings.dex_browser_status_idle)

        render()
    }

    override fun onDestroy() {
        analysisGeneration++
        analysisJob?.cancel()
        searchJob?.cancel()

        super.onDestroy()
    }

    /** One-tap chips with the apps that have a launcher entry: no permission is needed for this. */
    private fun loadLauncherPackages() {
        lifecycleScope.launch {
            val packages = try {
                withContext(Dispatchers.IO) { launcherPackages() }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Exception) {
                emptyList()
            }

            if (isFinishing || isDestroyed) return@launch
            if (packages.isEmpty()) return@launch

            binding.dexBrowserPackages.removeAllViews()

            for (name in packages) {
                val chip = Chip(this@DexBrowserActivity)

                chip.text = name
                chip.isCheckable = false
                chip.isClickable = true
                chip.setOnClickListener { analyze(name) }

                binding.dexBrowserPackages.addView(chip)
            }

            binding.dexBrowserPackagesScroll.isVisible = true
        }
    }

    @Suppress("DEPRECATION")
    private fun launcherPackages(): List<String> {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = runCatching { packageManager.queryIntentActivities(intent, 0) }.getOrNull().orEmpty()
        val names = LinkedHashSet<String>()

        for (info in resolved) {
            if (names.size >= MAX_LAUNCHER_CHIPS) break

            val name = info.activityInfo?.packageName ?: continue

            names.add(name)
        }

        return names.toList()
    }

    // ---------------------------------------------------------------------------------------
    // rendering
    // ---------------------------------------------------------------------------------------

    private fun render() {
        when (tab) {
            DexTab.OVERVIEW -> {
                searchJob?.cancel()
                renderOverview()
            }
            DexTab.CLASSES -> renderClasses()
            DexTab.STRINGS -> renderStrings()
            DexTab.API -> renderApi()
        }
    }

    private fun renderOverview() {
        binding.dexBrowserQuery.isVisible = false

        val loaded = review

        if (loaded == null) {
            adapter.submitRows(emptyList())
            showEmpty(true, Strings.dex_browser_empty_idle)

            return
        }

        val rows = ArrayList<DexEntryRow>()

        rows.add(
            DexEntryRow(
                title = getString(Strings.dex_browser_row_package),
                subtitle = loaded.packageName + " · " + loaded.label,
                copy = loaded.packageName,
            ),
        )

        rows.add(
            DexEntryRow(
                title = getString(Strings.dex_browser_row_version),
                subtitle = loaded.versionName + " (" + loaded.versionCode + ")",
            ),
        )

        rows.add(
            DexEntryRow(
                title = getString(Strings.dex_browser_row_sdk),
                subtitle = loaded.minSdk.toString() + " / " + loaded.targetSdk,
            ),
        )

        val state = if (loaded.debuggable) {
            getString(Strings.dex_browser_value_debuggable)
        } else {
            getString(Strings.dex_browser_value_release)
        }

        rows.add(
            DexEntryRow(
                title = getString(Strings.dex_browser_row_dex),
                subtitle = getString(
                    Strings.dex_browser_value_dex,
                    loaded.dexCount,
                    loaded.dexBytes / 1024,
                    state,
                ),
            ),
        )

        rows.add(
            DexEntryRow(
                title = getString(Strings.dex_browser_row_counts),
                subtitle = getString(
                    Strings.dex_browser_value_counts,
                    loaded.classCount,
                    loaded.methodCount,
                    loaded.fieldCount,
                    loaded.stringCount,
                ),
            ),
        )

        rows.add(
            DexEntryRow(
                title = getString(Strings.dex_browser_row_score),
                subtitle = getString(Strings.dex_browser_value_score, loaded.score, loaded.grade),
                copy = loaded.grade,
            ),
        )

        rows.add(
            DexEntryRow(
                title = getString(Strings.dex_browser_row_state),
                subtitle = getString(
                    if (loaded.truncated) Strings.dex_browser_value_truncated else Strings.dex_browser_value_complete,
                ),
            ),
        )

        for (finding in loaded.findings) {
            val titleRes = ApkFindingText.titleRes(finding.titleKey)

            rows.add(
                DexEntryRow(
                    title = if (titleRes != 0) getString(titleRes) else finding.id,
                    subtitle = getString(
                        Strings.dex_browser_value_finding,
                        getString(ApkFindingText.severityRes(finding.severity)),
                        finding.count,
                        finding.owners.joinToString(", "),
                    ),
                    copy = finding.id,
                ),
            )
        }

        if (loaded.nativeLibs.isNotEmpty()) {
            rows.add(
                DexEntryRow(
                    title = getString(Strings.dex_browser_row_native),
                    subtitle = loaded.nativeLibs.take(8).joinToString(", "),
                    copy = loaded.nativeLibs.joinToString("\n"),
                ),
            )
        }

        adapter.submitRows(rows)
        showEmpty(false, Strings.dex_browser_empty_idle)
    }

    private fun renderClasses() {
        val loaded = snapshot

        searchJob?.cancel()

        if (loaded == null) {
            adapter.submitRows(emptyList())
            showEmpty(true, Strings.dex_browser_empty_idle)

            return
        }

        showQuery(Strings.dex_browser_query_classes_hint)

        val needle = queryText()
        val wildcard = DexWildcard.hasWildcard(needle)
        val expectedTab = tab

        searchJob = lifecycleScope.launch {
            delay(SEARCH_DEBOUNCE_MS)

            val rows = try {
                withContext(Dispatchers.Default) {
                    val filterContext = currentCoroutineContext()
                    val result = ArrayList<DexEntryRow>(CLASS_ROWS)

                    for ((index, info) in loaded.classes.withIndex()) {
                        if ((index and 0x3FF) == 0) filterContext.ensureActive()
                        if (result.size >= CLASS_ROWS) break

                        val matches = when {
                            needle.isEmpty() -> true
                            wildcard -> DexWildcard.matches(needle, info.javaName)
                            else -> info.javaName.contains(needle, ignoreCase = true)
                        }

                        if (!matches) continue

                        result.add(
                            DexEntryRow(
                                title = info.javaName,
                                subtitle = getString(
                                    Strings.dex_browser_class_subtitle,
                                    info.superclass ?: "-",
                                    info.methodCount,
                                    info.fieldCount,
                                ),
                                copy = info.javaName,
                            ),
                        )
                    }

                    result
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            }

            if (isFinishing || isDestroyed) return@launch
            if (tab != expectedTab) return@launch
            if (snapshot !== loaded) return@launch
            if (queryText() != needle) return@launch

            adapter.submitRows(rows)
            showEmpty(rows.isEmpty(), Strings.dex_browser_empty_classes)
        }
    }

    private fun renderStrings() {
        val loaded = snapshot

        if (loaded == null) {
            adapter.submitRows(emptyList())
            showEmpty(true, Strings.dex_browser_empty_idle)

            return
        }

        showQuery(Strings.dex_browser_query_strings_hint)

        searchJob?.cancel()

        val needle = queryText()

        if (needle.length < STRING_MIN_QUERY) {
            adapter.submitRows(emptyList())
            showEmpty(true, Strings.dex_browser_empty_strings_short)

            return
        }

        adapter.submitRows(emptyList())
        showEmpty(false, Strings.dex_browser_empty_strings)

        val expectedTab = tab

        searchJob = lifecycleScope.launch {
            delay(SEARCH_DEBOUNCE_MS)

            val result = try {
                withContext(Dispatchers.IO) {
                    val searchContext = currentCoroutineContext()

                    index.searchStrings(
                        apkFile = File(loaded.apkPath),
                        limit = STRING_ROWS,
                        maxLength = STRING_ROW_LENGTH,
                        isCancelled = { !searchContext.isActive || Thread.currentThread().isInterrupted },
                    ) { value -> value.contains(needle, ignoreCase = true) }
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Exception) {
                null
            }

            if (isFinishing || isDestroyed) return@launch
            if (tab != expectedTab) return@launch
            if (snapshot !== loaded) return@launch
            if (queryText() != needle) return@launch

            val rows = result?.matches.orEmpty().map { match ->
                DexEntryRow(
                    title = match.value,
                    subtitle = match.dexName,
                    copy = match.value,
                )
            }

            adapter.submitRows(rows)
            showEmpty(rows.isEmpty(), Strings.dex_browser_empty_strings)
        }
    }

    private fun renderApi() {
        val loaded = snapshot

        searchJob?.cancel()

        if (loaded == null) {
            adapter.submitRows(emptyList())
            showEmpty(true, Strings.dex_browser_empty_idle)

            return
        }

        showQuery(Strings.dex_browser_query_api_hint)

        val needle = queryText()
        val expectedTab = tab

        searchJob = lifecycleScope.launch {
            delay(SEARCH_DEBOUNCE_MS)

            val rows = try {
                withContext(Dispatchers.Default) {
                    val filterContext = currentCoroutineContext()
                    val matches = if (needle.isEmpty()) {
                        emptyList()
                    } else {
                        index.apiMatches(
                            snapshot = loaded,
                            query = needle,
                            limit = API_ROWS,
                            isCancelled = { !filterContext.isActive || Thread.currentThread().isInterrupted },
                        )
                    }

                    matches.map { match ->
                        DexEntryRow(
                            title = match.api,
                            subtitle = getString(
                                Strings.dex_browser_api_subtitle,
                                match.callers.size,
                                match.callers.take(3).joinToString(", "),
                            ),
                            copy = match.api,
                        )
                    }
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            }

            if (isFinishing || isDestroyed) return@launch
            if (tab != expectedTab) return@launch
            if (snapshot !== loaded) return@launch
            if (queryText() != needle) return@launch

            adapter.submitRows(rows)
            showEmpty(rows.isEmpty(), Strings.dex_browser_empty_api)
        }
    }

    private fun queryText(): String =
        binding.dexBrowserQuery.text?.toString()?.trim().orEmpty().take(MAX_QUERY_CHARS)

    /**
     * Shows the query box of a tab and sets its hint.
     *
     * The hint goes through the `CharSequence` setter on purpose: `TextView.setHint(int)` only
     * exists from API 29 and would crash on the older devices this app still supports.
     */
    private fun showQuery(hint: Int) {
        binding.dexBrowserQuery.isVisible = true
        binding.dexBrowserQuery.hint = getString(hint)
    }

    private fun showEmpty(show: Boolean, textRes: Int) {
        binding.dexBrowserEmpty.isVisible = show
        binding.dexBrowserEmpty.setText(textRes)
    }

    // ---------------------------------------------------------------------------------------
    // interactions
    // ---------------------------------------------------------------------------------------

    private fun onRowClicked(row: DexEntryRow) {
        if (tab == DexTab.CLASSES) {
            showMembers(row.title)
        } else {
            row.copy?.let { text -> copyToClipboard(text) }
        }
    }

    /** Opens one class: its members are read from the dex on demand. */
    private fun showMembers(className: String) {
        val loaded = snapshot ?: return
        val info = loaded.classes.firstOrNull { candidate -> candidate.javaName == className } ?: return

        if (info.classDataOff <= 0) {
            showMembersDialog(info, DexClassMembers(methods = emptyList(), fields = emptyList(), truncated = false))

            return
        }

        lifecycleScope.launch {
            val members = try {
                withContext(Dispatchers.IO) { index.classMembers(loaded, info.dexName, info.classDataOff) }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Exception) {
                DexClassMembers(methods = emptyList(), fields = emptyList(), truncated = true)
            }

            if (isFinishing || isDestroyed) return@launch

            showMembersDialog(info, members)
        }
    }

    private fun showMembersDialog(info: DexClassInfo, members: DexClassMembers) {
        val text = buildString {
            append(getString(Strings.dex_browser_members_count, members.methods.size, members.fields.size))

            if (members.methods.isEmpty() && members.fields.isEmpty()) {
                append("\n\n").append(getString(Strings.dex_browser_members_empty))
            }

            var lines = 0

            if (members.methods.isNotEmpty()) {
                append("\n")

                for (method in members.methods) {
                    if (lines >= MAX_MEMBER_LINES) break

                    lines += 1

                    append('\n')
                    append(DexAccessFlags.describe(method.accessFlags)).append(' ')
                    append(method.name).append(method.signature)
                }
            }

            if (members.fields.isNotEmpty()) {
                append("\n")

                for (field in members.fields) {
                    if (lines >= MAX_MEMBER_LINES) break

                    lines += 1

                    append('\n')
                    append(DexAccessFlags.describe(field.accessFlags)).append(' ')
                    append(field.type).append(' ').append(field.name)
                }
            }

            if (members.truncated || lines >= MAX_MEMBER_LINES) {
                append("\n\n").append(getString(Strings.dex_browser_members_truncated))
            }
        }

        MaterialAlertDialogBuilder(this)
            .setTitle(info.javaName)
            .setMessage(text)
            .setPositiveButton(Strings.dex_browser_close, null)
            .show()
    }

    /** Clipboard write, same shape as the layout inspector's copy (no clipboard cap needed). */
    private fun copyToClipboard(text: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager

        val copied = clipboard != null && runCatching {
            clipboard.setPrimaryClip(ClipData.newPlainText("LogFox", text))
        }.isSuccess

        if (copied) {
            toast(Strings.copied)
        } else {
            toast(getString(Strings.error, text.take(80)))
        }
    }

    private fun tabOf(checkedId: Int): DexTab = when (checkedId) {
        R.id.dex_browser_tab_classes -> DexTab.CLASSES
        R.id.dex_browser_tab_strings -> DexTab.STRINGS
        R.id.dex_browser_tab_api -> DexTab.API
        else -> DexTab.OVERVIEW
    }

    private fun buttonOf(tab: DexTab): Int = when (tab) {
        DexTab.OVERVIEW -> R.id.dex_browser_tab_overview
        DexTab.CLASSES -> R.id.dex_browser_tab_classes
        DexTab.STRINGS -> R.id.dex_browser_tab_strings
        DexTab.API -> R.id.dex_browser_tab_api
    }
}
