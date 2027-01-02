package com.f0x1d.logfox.vdisplay

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Typeface
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.f0x1d.logfox.feature.filters.api.domain.GetAllEnabledFiltersFlowUseCase
import com.f0x1d.logfox.nativebridge.LogFoxNative
import com.f0x1d.logfox.feature.filters.api.model.LogFilterMatcher
import com.f0x1d.logfox.feature.filters.api.model.UserFilter
import com.f0x1d.logfox.feature.filters.api.model.compileMatcher
import com.f0x1d.logfox.feature.logging.api.domain.GetLogsFlowUseCase
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayFilter
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayLogRecorder
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayLogRecordingState
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayUseCase
import com.f0x1d.logfox.feature.logging.api.model.LogLevel
import com.f0x1d.logfox.feature.logging.api.model.LogLine
import com.f0x1d.logfox.feature.preferences.api.domain.logs.GetLogsTextSizeFlowUseCase
import com.f0x1d.logfox.feature.strings.Strings
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject

/**
 * The log window that lives on the virtual display.
 *
 * Deliberately not the full logs screen: nothing on that display can be touched, so this only
 * has to show the newest lines and stay current. It is a [RecyclerView] over the shared buffer
 * rather than a single rebuilt text block, so a refresh binds the handful of new rows instead of
 * re-measuring hundreds of lines of text on every tick.
 *
 * It also ends itself when its display disappears: the task would otherwise be moved to the main
 * screen when the display is released, i.e. a log window would suddenly appear in front of the
 * user after they turned the virtual display off.
 */
@AndroidEntryPoint
class VirtualDisplayLogsActivity : AppCompatActivity() {

    @Inject
    lateinit var getLogsFlowUseCase: GetLogsFlowUseCase

    @Inject
    lateinit var getAllEnabledFiltersFlowUseCase: GetAllEnabledFiltersFlowUseCase

    @Inject
    lateinit var virtualDisplayUseCase: VirtualDisplayUseCase

    /** Mirrors the main list's text size so the window on the display reads the same. */
    @Inject
    lateinit var getLogsTextSizeFlowUseCase: GetLogsTextSizeFlowUseCase

    /** Shows an indicator while LogFox is recording logs (started from preview / MCP). */
    @Inject
    lateinit var virtualDisplayLogRecorder: VirtualDisplayLogRecorder

    private lateinit var statusView: TextView
    private lateinit var listView: RecyclerView
    private lateinit var displayManager: DisplayManager
    private lateinit var linesAdapter: LinesAdapter

    private val displayHandler = Handler(Looper.getMainLooper())
    private var ownDisplayId = -1

    /**
     * logcat produces hundreds of lines a second; the shared buffer emits on every batch.
     * Rendering (and re-measuring the list) at that rate burned CPU for a screen nobody can
     * scroll, so updates are coalesced to at most [MIN_RENDER_INTERVAL_MS].
     */
    private var latestLines: List<LogLine> = emptyList()
    private var pendingRenderJob: Job? = null

    /** Set when lines arrived while a render was in flight, so that render must run once more. */
    private var renderDirty = false
    private var lastRenderAt = 0L

    /** True only after this instance reported the log window as visible to the use case. */
    private var reportedVisible = false

    /**
     * One immutable snapshot of every filter input, published with a single write.
     *
     * These inputs used to live in five independent @Volatile fields written one after the
     * other from the main thread: a render starting in the middle of a filter change saw the
     * new level set with the old query - or a non-empty user filter list with the matcher not
     * assigned yet, which blanked the window for a frame.
     *
     * Mirrors the main screen at the moment the display was started (see VirtualDisplayFilter).
     * The user filters are the ones enabled in the app (the window used to ignore them), compiled
     * once per change, not per line.
     */
    private data class FilterSnapshot(
        val levels: Set<LogLevel> = emptySet(),
        val query: String? = null,
        val caseSensitive: Boolean = true,
        val userFilters: List<UserFilter> = emptyList(),
        val matcher: LogFilterMatcher? = null,
    ) {
        val isEmpty: Boolean
            get() = levels.isEmpty() && query == null && userFilters.isEmpty()

    }

    // @Volatile: written from the main thread, read by renders on Dispatchers.Default
    @Volatile
    private var filter = FilterSnapshot()

    /** Status line cache: rebuilt only when the count, filter or recording flag changed. */
    private var lastStatusCount = -1
    private var lastStatusFilter: FilterSnapshot? = null
    private var lastStatusRecording = false

    /**
     * Whether new lines should scroll the list to the tail. The render loop appends ~5x/s; a
     * user who scrolled up to read older lines was dragged back to the bottom on every append
     * (same class of bug as the wireless ADB page auto-scroll of 1.164). Touching the list
     * pauses following until the user returns to the bottom.
     */
    private var followTail = true

    /** Whether the display's own log recording is running, mirrored into the window's status line. */
    private var recordingActive = false

    /**
     * Sent by [VirtualDisplayUseCase.stop] before the host releases the display: closing the
     * window first keeps the system from moving its task onto the main screen when the
     * display disappears.
     */
    private val stopReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (ownDisplayId != android.view.Display.DEFAULT_DISPLAY) finish()
        }
    }

    private var stopReceiverRegistered = false

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit

        override fun onDisplayChanged(displayId: Int) {
            // The virtual display's size/density can change while it is running (host resize,
            // fold/unfold): the window was measured for the old size, so re-render the list
            if (displayId == ownDisplayId && latestLines.isNotEmpty()) scheduleRender(latestLines)
        }

        override fun onDisplayRemoved(displayId: Int) {
            if (displayId == ownDisplayId) finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // The display keeps running while the phone is locked: without this the window is
        // paused by the lock screen and the remote view freezes until the user unlocks.
        // setShowWhenLocked is API 27; on 24-26 the NoSuchMethodError would kill the process.
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED)
        }

        displayManager = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager

        @Suppress("DEPRECATION")
        ownDisplayId = windowManager.defaultDisplay.displayId

        // A window created while the virtual display was being torn down lands on the main
        // screen - a log page appearing in front of the user for no reason. Never stay there.
        if (ownDisplayId == android.view.Display.DEFAULT_DISPLAY) {
            finish()
            return
        }

        // This activity is exported so the privileged shell can launch it on the virtual
        // display; without this check any third-party app could start it, put it on a virtual
        // display it owns and screenshot LogFox's buffered logcat (a confused-deputy leak)
        val display = runCatching { displayManager.getDisplay(ownDisplayId) }.getOrNull()
        // The name alone is not a secret: any app can create its own VirtualDisplay named
        // "minivd" and launch this exported activity onto it. The host creates the display
        // through the shell context, so require the shell as the owner as well (API 29+)
        // Display.getOwnerPackageName() is not in the public compile SDK: reflect safely
        val owner = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            runCatching {
                display?.javaClass?.getMethod("getOwnerPackageName")?.invoke(display) as? String
            }.getOrNull()
        } else {
            null
        }
        // Fail closed only when the system reports an owner that is not the shell (or us):
        // a third-party app's own VirtualDisplay always carries its own package name here,
        // while some ROMs leave the field null for shell-created displays
        val ownedByShell = owner == null || owner == SHELL_PACKAGE || owner == packageName
        if (display?.name != VIRTUAL_DISPLAY_NAME || !ownedByShell) {
            finish()
            return
        }

        // Works on every API level, including those where the owner check cannot tell a
        // third-party display apart: only an intent carrying the nonce of our last launch
        // (known only to this process) is accepted.
        if (!virtualDisplayUseCase.isLogWindowNonceValid(intent.getStringExtra(VirtualDisplayFilter.EXTRA_NONCE))) {
            finish()
            return
        }

        readFilter(intent)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(BACKGROUND)
        }

        statusView = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            setTextColor(MUTED)
            setPadding(PADDING_PX, PADDING_PX / 2, PADDING_PX, PADDING_PX / 2)
            text = getString(Strings.virtual_display)
        }

        linesAdapter = LinesAdapter()

        listView = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@VirtualDisplayLogsActivity)
            adapter = linesAdapter
            itemAnimator = null
            setHasFixedSize(true)
            setBackgroundColor(BACKGROUND)

            addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                    if (newState == RecyclerView.SCROLL_STATE_DRAGGING) {
                        followTail = !recyclerView.canScrollVertically(1)
                    }
                }

                override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                    // Only a user-driven scroll (drag or fling) changes the follow state: a
                    // programmatic scrollToPosition leaves the state IDLE
                    if (recyclerView.scrollState != RecyclerView.SCROLL_STATE_IDLE) {
                        followTail = !recyclerView.canScrollVertically(1)
                    }
                }
            })
        }

        root.addView(
            statusView,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )

        root.addView(
            listView,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            ),
        )

        setContentView(root)

        // The display can run without this window; whoever asks (preview dialog, MCP) learns
        // from here whether the window is on it right now
        reportedVisible = true
        virtualDisplayUseCase.setLogWindowVisible(true)

        displayManager.registerDisplayListener(displayListener, displayHandler)

        runCatching {
            val filter = IntentFilter(VirtualDisplayUseCase.ACTION_STOPPING).apply {
                addAction(VirtualDisplayUseCase.ACTION_FINISH_LOGS)
            }

            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(stopReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(stopReceiver, filter)
            }

            stopReceiverRegistered = true
        }

        // A single failing emission used to end these collectors for good: the window then
        // froze while the display stayed up (the same "silent dead subscription" pattern as
        // the main list). Re-subscribe on failure instead.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                getLogsFlowUseCase()
                    .retryWhen { cause, _ ->
                        if (cause is CancellationException) return@retryWhen false

                        android.util.Log.w(LOGS_TAG, "virtual display log stream failed, resubscribing", cause)
                        delay(RESUBSCRIBE_DELAY_MS)

                        true
                    }
                    .collect { lines -> scheduleRender(lines) }
            }
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                getAllEnabledFiltersFlowUseCase()
                    .retryWhen { cause, _ ->
                        if (cause is CancellationException) return@retryWhen false

                        android.util.Log.w(LOGS_TAG, "virtual display filter stream failed, resubscribing", cause)
                        delay(RESUBSCRIBE_DELAY_MS)

                        true
                    }
                    .collect { filters ->
                        filter = filter.copy(userFilters = filters, matcher = filters.compileMatcher())

                        if (latestLines.isNotEmpty()) scheduleRender(latestLines)
                    }
            }
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                getLogsTextSizeFlowUseCase()
                    .retryWhen { cause, _ ->
                        if (cause is CancellationException) return@retryWhen false

                        android.util.Log.w(LOGS_TAG, "virtual display text size stream failed, resubscribing", cause)
                        delay(RESUBSCRIBE_DELAY_MS)

                        true
                    }
                    .collect { size ->
                        linesAdapter.setTextSize(
                            size.coerceIn(MIN_TEXT_SIZE_SP.toInt(), MAX_TEXT_SIZE_SP.toInt()).toFloat(),
                        )
                    }
            }
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                // StateFlow never completes: retryWhen here could never run, only obscure that
                // a failed recorder probe is handled by the flow itself
                virtualDisplayLogRecorder.state
                    .collect { state ->
                        val active = state == VirtualDisplayLogRecordingState.RECORDING

                        if (active != recordingActive) {
                            recordingActive = active
                            lastStatusCount = linesAdapter.itemCount
                            lastStatusFilter = filter
                            lastStatusRecording = active
                            statusView.text = describeFilter(linesAdapter.itemCount, filter)
                        }
                    }
            }
        }
    }

    override fun onResume() {
        super.onResume()

        // Belt and braces for a display that vanished before the listener fired: a window that
        // ended up on the main display is never what the user asked for
        @Suppress("DEPRECATION")
        if (windowManager.defaultDisplay.displayId == android.view.Display.DEFAULT_DISPLAY) {
            finish()
        }
    }

    override fun onDestroy() {
        // Cancelled explicitly: a pending render job would otherwise run its adapter update (and
        // its scrollToPosition) against a destroyed page
        pendingRenderJob?.cancel()
        pendingRenderJob = null

        // Only clear the flag this instance set: an instance that finished during onCreate
        // (window landed on the main screen) must not clear another display's live window
        if (reportedVisible) runCatching { virtualDisplayUseCase.setLogWindowVisible(false) }
        runCatching { displayManager.unregisterDisplayListener(displayListener) }

        if (stopReceiverRegistered) {
            runCatching { unregisterReceiver(stopReceiver) }
            stopReceiverRegistered = false
        }

        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)

        // The instance can also be reused after the host died and the system moved the window
        // onto the main screen: re-read the display this window is on now, otherwise the
        // self-destruct checks keep comparing against a stale id
        @Suppress("DEPRECATION")
        val currentDisplayId = windowManager.defaultDisplay.displayId

        if (currentDisplayId == android.view.Display.DEFAULT_DISPLAY) {
            finish()
            return
        }

        ownDisplayId = currentDisplayId

        if (!virtualDisplayUseCase.isLogWindowNonceValid(intent.getStringExtra(VirtualDisplayFilter.EXTRA_NONCE))) {
            // Ignore this intent instead of finishing: a bad nonce here is a third-party (or a
            // leftover system) intent aimed at a window that is already up, and finish() let
            // any app close the user's log window with a single startActivity(). The window
            // keeps showing what it showed. onCreate() still finishes on a bad nonce - that is
            // a forged launch, not an extra intent delivered to a live window.
            return
        }

        // Restarting the display with a different filter must change the window, not reopen
        // the old subset (singleTask keeps this instance). Recorded only for an intent that
        // passed the checks: `setIntent` also stores it for a later recreation, and a rejected
        // one used to be replayed into onCreate(), which finishes on a bad nonce
        setIntent(intent)

        readFilter(intent)

        // The status text is written by render(), from the number of lines it actually kept:
        // writing "0 lines" here made the window claim an empty filter for a whole throttle
        // window even though the new filter matched plenty. Forgetting the cached text makes
        // the next render set it again.
        lastStatusCount = -1
        lastStatusFilter = null
        // lastStatusRecording is deliberately left alone: it is compared with the current
        // recording flag by the status renderer, and storing the *inverse* here made the two
        // disagree until the recorder state changed (forgetting the count above is what forces
        // the rebuild)

        // Re-render with the new filter right away instead of waiting for the next log batch
        // (with logging paused the old subset stayed on screen)
        scheduleRender(latestLines)
    }

    private fun readFilter(intent: Intent) {
        val levels = intent
            .getStringExtra(VirtualDisplayFilter.EXTRA_LEVELS)
            ?.split(',')
            ?.mapNotNull { name -> LogLevel.entries.firstOrNull { it.name == name } }
            ?.toSet()
            ?: emptySet()

        // One write for all three inputs: a render can no longer see half of them
        filter = filter.copy(
            levels = levels,
            query = intent.getStringExtra(VirtualDisplayFilter.EXTRA_QUERY)?.takeIf { it.isNotEmpty() },
            caseSensitive = intent.getBooleanExtra(VirtualDisplayFilter.EXTRA_CASE_SENSITIVE, true),
        )
    }

    private fun scheduleRender(lines: List<LogLine>) {
        latestLines = lines

        if (isFinishing || isDestroyed) return

        val now = SystemClock.uptimeMillis()
        val since = now - lastRenderAt
        val job = pendingRenderJob

        if (job?.isActive == true) {
            // A render is already running and has read its snapshot: remember that the picture
            // on screen is stale. The running job re-checks this flag in its finally block, so
            // an emission that lands while it is finishing is never lost.
            renderDirty = true

            return
        }

        val delayMs = (MIN_RENDER_INTERVAL_MS - since).coerceAtLeast(0L)
        if (delayMs == 0L) lastRenderAt = now

        pendingRenderJob = lifecycleScope.launch {
            try {
                if (delayMs > 0L) {
                    delay(delayMs)
                    lastRenderAt = SystemClock.uptimeMillis()
                }

                renderAsync()
            } finally {
                // Clear the reference before looking at renderDirty: a producer that emitted
                // in the window between renderAsync's last check and this finally saw this job
                // as active and only set the flag, so this is the only place that can schedule
                // the catch-up render for it.
                pendingRenderJob = null

                if (renderDirty && !isFinishing && !isDestroyed) {
                    renderDirty = false
                    scheduleRender(latestLines)
                }
            }
        }
    }

    /**
     * Filters the newest lines and hands them to the adapter.
     *
     * The filtering runs on [Dispatchers.Default]: with a level/query filter active it scans up
     * to [MAX_MATCH_SCAN_ROWS] lines, and that used to happen on the main thread on every log
     * emission - 20 000 line matches every 200 ms is a visible stutter on the display nobody can
     * scroll. The adapter work itself stays on the main thread.
     */
    private suspend fun renderAsync() {
        var round = 0

        while (true) {
            renderDirty = false
            val lines = latestLines

            val visible = withContext(Dispatchers.Default) { visibleLines(lines) }

            if (isFinishing || isDestroyed) return

            val result = linesAdapter.submit(visible)

            // renderAsync() runs ~5x/s: rebuilding the status string (getString + entry filter +
            // joinToString) and setting the same text both cost a measure/layout pass. Rebuild
            // and set only when the count, the filter snapshot or the recording flag moved.
            val snapshot = filter
            if (result.count != lastStatusCount ||
                snapshot !== lastStatusFilter ||
                recordingActive != lastStatusRecording
            ) {
                lastStatusCount = result.count
                lastStatusFilter = snapshot
                lastStatusRecording = recordingActive
                statusView.text = describeFilter(result.count, snapshot)
            }

            if (result.appended && followTail) {
                // Follow the tail unless the user scrolled up to read something older
                listView.scrollToPosition(linesAdapter.itemCount - 1)
            }

            round++

            // Lines arrived while this render was in flight, so its snapshot is already stale: one
            // more pass shows them now instead of waiting for the producer to emit again. Bounded
            // - a producer faster than the renderer must not keep this loop spinning; the next
            // emission schedules the following render anyway.
            if (!renderDirty || round >= MAX_CATCH_UP_ROUNDS) return

            delay(MIN_RENDER_INTERVAL_MS)
            lastRenderAt = SystemClock.uptimeMillis()
        }
    }

    /** The rows to show for [lines] under the current filter. */
    private fun visibleLines(lines: List<LogLine>): List<LogLine> {
        val snapshot = filter

        if (snapshot.isEmpty) {
            resetMatchedCache()

            return if (lines.size > MAX_ROWS) lines.subList(lines.size - MAX_ROWS, lines.size) else lines
        }

        return matchingTail(lines, snapshot)
    }

    /**
     * Matched lines of the current filter, oldest first, grown incrementally as the buffer
     * appends. Only touched from renderAsync (one render at a time) on Dispatchers.Default.
     */
    private val matchedLines = ArrayDeque<LogLine>()

    /** Id of the newest line already merged into [matchedLines]; -1 = nothing merged yet. */
    private var matchedUpToId = -1L

    /**
     * The very line object at [matchedUpToId]. Checked by identity on every pass: the buffer
     * hands out immutable line instances, so a different object (or none) under that id means
     * the buffer was cleared and restarted - a refill that quickly passes the old id would
     * otherwise look like a continuation and the early lines would never be matched.
     */
    private var lastProcessedLine: LogLine? = null

    /** The filter snapshot [matchedLines] was built for. */
    private var matchedFilter: FilterSnapshot? = null

    private fun resetMatchedCache() {
        matchedLines.clear()
        matchedUpToId = -1L
        lastProcessedLine = null
        matchedFilter = null
    }

    /** First index whose line id is greater than [id] (ids ascend inside a buffer). */
    private fun firstIndexAfterId(lines: List<LogLine>, id: Long): Int {
        var low = 0
        var high = lines.size

        while (low < high) {
            val mid = (low + high) ushr 1

            if (lines[mid].id <= id) low = mid + 1 else high = mid
        }

        return low
    }

    /**
     * The newest [MAX_ROWS] lines that pass [snapshot].
     *
     * The previous implementation walked the buffer from the tail on every render tick, i.e.
     * up to [MAX_MATCH_SCAN_ROWS] predicate evaluations (each a query `contains` and possibly a
     * user-filter match) five times a second while the display was open. New lines are now
     * merged once as they arrive; the last line stays unconsumed because a multi-line stack
     * trace replaces the tail line in place (same id, new content) and must be re-evaluated.
     */
    private fun matchingTail(lines: List<LogLine>, snapshot: FilterSnapshot): List<LogLine> {
        val boundaryIndex = if (matchedUpToId < 0L) 0 else firstIndexAfterId(lines, matchedUpToId)
        val boundaryValid = matchedUpToId < 0L ||
            (boundaryIndex > 0 && lines[boundaryIndex - 1] === lastProcessedLine)

        // A new filter, or a boundary line that is gone / a different instance (clear logs +
        // restart, even a fast refill that passes the old id), starts over
        if (matchedFilter !== snapshot || !boundaryValid) {
            resetMatchedCache()
            matchedFilter = snapshot
        }

        if (lines.isEmpty()) return emptyList()

        // A strict filter that matches almost nothing would otherwise walk the whole buffer
        // (up to hundreds of thousands of lines): only the newest MAX_MATCH_SCAN_ROWS count
        val scanFloor = (lines.size - MAX_MATCH_SCAN_ROWS).coerceAtLeast(0)

        val scanStart = maxOf(scanFloor, if (matchedUpToId < 0L) 0 else firstIndexAfterId(lines, matchedUpToId))
        var index = scanStart

        val stableEnd = lines.size - 1

        // Batch the text query through the native folded scanner instead of running a
        // per-line Kotlin `contains(ignoreCase)` for every new row. Lines containing '\n'
        // are skipped by the batch and keep their per-line fallback.
        val queryHits = batchQueryHits(lines, index, stableEnd, snapshot)

        while (index < stableEnd) {
            val line = lines[index]

            if (matches(line, snapshot, queryHits?.get(index - scanStart))) {
                matchedLines.addLast(line)

                if (matchedLines.size > MAX_ROWS) matchedLines.removeFirst()
            }

            matchedUpToId = line.id
            lastProcessedLine = line
            index++
        }

        // Lines evicted from the head - or that fell out of the scan window - can no longer be
        // shown. Pruning only by scanFloor left matches of head-evicted lines in the cache
        // forever while the buffer was smaller than the window.
        var floorId = lines.first().id

        if (scanFloor > 0 && lines[scanFloor].id > floorId) floorId = lines[scanFloor].id

        while (matchedLines.isNotEmpty() && matchedLines.first().id < floorId) matchedLines.removeFirst()

        val tailLine = lines.last()
        val tailMatches = matches(tailLine, snapshot, queryHits?.get(stableEnd - scanStart))

        val total = matchedLines.size + if (tailMatches) 1 else 0
        val skip = (total - MAX_ROWS).coerceAtLeast(0)

        val result = ArrayList<LogLine>(minOf(total, MAX_ROWS))

        if (skip < matchedLines.size) {
            for (position in skip until matchedLines.size) result.add(matchedLines[position])
        }

        if (tailMatches && result.size < MAX_ROWS) result.add(tailLine)

        return result
    }

    /**
     * One native folded-substring scan per field for the range [start..end] (inclusive), where
     * `end` is the tail line that may be re-evaluated on every tick. Returns null when the
     * native engine is unavailable, the query is empty, or a line contains '\n' - in all those
     * cases [matches] falls back to per-line Kotlin containment.
     */
    private fun batchQueryHits(
        lines: List<LogLine>,
        start: Int,
        end: Int,
        snapshot: FilterSnapshot,
    ): BooleanArray? {
        val query = snapshot.query

        if (query.isNullOrEmpty() || !LogFoxNative.available || start > end) return null

        val count = end - start + 1
        val tags = StringBuilder()
        val contents = StringBuilder()

        for (position in start..end) {
            val line = lines[position]

            // A newline inside a field would shift the batch line indices, so keep the
            // per-line Kotlin path for the whole range instead of mis-attributing verdicts.
            if (line.tag.indexOf('\n') >= 0 || line.content.indexOf('\n') >= 0) return null

            if (position > start) {
                tags.append('\n')
                contents.append('\n')
            }

            tags.append(line.tag)
            contents.append(line.content)
        }

        val ignoreCase = !snapshot.caseSensitive
        val tagHits = LogFoxNative.scanContainsLines(tags.toString(), query, ignoreCase)
        val contentHits = LogFoxNative.scanContainsLines(contents.toString(), query, ignoreCase)
            ?: return null

        if (tagHits == null) return null

        val hits = BooleanArray(count)

        for (index in tagHits) hits[index] = true
        for (index in contentHits) hits[index] = true

        return hits
    }

    private fun matches(line: LogLine, snapshot: FilterSnapshot, queryMatch: Boolean? = null): Boolean {
        if (snapshot.levels.isNotEmpty() && line.level !in snapshot.levels) return false

        if (snapshot.userFilters.isNotEmpty() && snapshot.matcher?.matches(line) != true) return false

        if (queryMatch != null) return queryMatch

        val query = snapshot.query ?: return true
        val ignoreCase = !snapshot.caseSensitive

        return line.tag.contains(query, ignoreCase = ignoreCase) ||
            line.content.contains(query, ignoreCase = ignoreCase)
    }

    private fun describeFilter(count: Int, snapshot: FilterSnapshot): String = buildString {
        append(getString(Strings.lines_count, count))

        if (snapshot.levels.isNotEmpty()) {
            append(" · ")
            append(
                LogLevel.entries
                    .filter { it in snapshot.levels }
                    .joinToString(",") { it.letter },
            )
        }

        snapshot.query?.let { append(" · ").append('"').append(it).append('"') }

        // The window can hide most of the buffer (excluded tags/packages, include-only filters)
        // without saying so; a filtered view with no indication looks like "logcat stopped".
        if (snapshot.userFilters.isNotEmpty()) {
            append(" · ")
            append(getString(Strings.virtual_display_logs_filters_count, snapshot.userFilters.size))
        }

        if (recordingActive) append(" · ● REC")
    }

    /**
     * Incremental window over the buffer: lines only ever arrive at the tail and leave at the
     * head, so the overlap with the previous window is found by id and only the difference is
     * reported. Falls back to a full swap when the windows do not overlap (new session).
     */
    private class LinesAdapter : RecyclerView.Adapter<LinesAdapter.LineHolder>() {

        private val lines = ArrayList<LogLine>(CACHED_LINES)

        /** Text size in sp, mirrored from the main list preference (default matches the old look). */
        private var textSizeSp = TEXT_SIZE_SP

        fun setTextSize(sp: Float) {
            if (sp == textSizeSp) return

            textSizeSp = sp
            // Bind applies the new size to visible holders; this also rebinds off-screen ones
            notifyItemRangeChanged(0, lines.size)
        }

        class RowResult(val count: Int, val appended: Boolean)

        fun submit(newLines: List<LogLine>): RowResult {
            if (newLines.isEmpty()) {
                if (lines.isNotEmpty()) {
                    val removed = lines.size

                    lines.clear()
                    notifyItemRangeRemoved(0, removed)
                }

                return RowResult(0, false)
            }

            val start = indexOf(newLines[0].id)

            if (start < 0) {
                lines.clear()
                lines.addAll(newLines)
                notifyDataSetChanged()

                return RowResult(lines.size, true)
            }

            if (start > 0) {
                lines.subList(0, start).clear()
                notifyItemRangeRemoved(0, start)
            }

            // A smaller window (the display limit was lowered) drops rows at the tail
            if (lines.size > newLines.size) {
                val from = newLines.size
                val removed = lines.size - from

                lines.subList(from, lines.size).clear()
                notifyItemRangeRemoved(from, removed)
            }

            val overlap = lines.size.coerceAtMost(newLines.size)

            // The retained prefix is only reusable while the new window really continues the old
            // one. A changed filter (levels / query / user filters) or a lowered limit produces an
            // arbitrary subset whose ids no longer line up; trimming only the edges used to leave
            // rows from the old filter in the middle of the list for good.
            var diverged = false

            for (index in 0 until overlap) {
                if (lines[index].id != newLines[index].id) {
                    diverged = true
                    break
                }
            }

            if (diverged) {
                lines.clear()
                lines.addAll(newLines)
                notifyDataSetChanged()

                return RowResult(lines.size, true)
            }

            // A continuation line changes the text of the last record after it was already
            // rendered; without this the newest (and often most interesting) line stayed stale.
            // Compared by value and not by identity: the buffer re-creates the LogLine objects
            // when it reloads (a restart, a cleared buffer), and `!==` then missed the change
            if (overlap > 0 && lines[overlap - 1] != newLines[overlap - 1]) {
                lines[overlap - 1] = newLines[overlap - 1]
                notifyItemChanged(overlap - 1)
            }

            val inserted = newLines.size - lines.size

            if (inserted > 0) {
                val from = lines.size

                for (index in from until newLines.size) lines.add(newLines[index])

                notifyItemRangeInserted(from, inserted)
            }

            return RowResult(lines.size, inserted > 0 || start > 0)
        }

        private fun indexOf(id: Long): Int {
            var low = 0
            var high = lines.size

            while (low < high) {
                val middle = (low + high) ushr 1

                if (lines[middle].id < id) low = middle + 1 else high = middle
            }

            return if (low < lines.size && lines[low].id == id) low else -1
        }

        override fun getItemCount(): Int = lines.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): LineHolder {
            val view = TextView(parent.context).apply {
                typeface = Typeface.MONOSPACE
                setTextSize(TypedValue.COMPLEX_UNIT_SP, textSizeSp)
                setTextColor(TEXT)
                setPadding(PADDING_PX, 1, PADDING_PX, 1)
                gravity = Gravity.START
            }

            return LineHolder(view)
        }

        override fun onBindViewHolder(holder: LineHolder, position: Int) {
            holder.bind(lines[position], textSizeSp)
        }

        class LineHolder(private val view: TextView) : RecyclerView.ViewHolder(view) {

            private val builder = SpannableStringBuilder()

            /** `SimpleDateFormat` is not thread-safe: one instance per holder, not per class. */
            private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

            /** TextView.setTextSize re-lays out even for the same value: only apply changes. */
            private var appliedTextSize = TEXT_SIZE_SP

            fun bind(line: LogLine, textSizeSp: Float) {
                if (appliedTextSize != textSizeSp) {
                    appliedTextSize = textSizeSp
                    view.setTextSize(TypedValue.COMPLEX_UNIT_SP, textSizeSp)
                }

                builder.clear()

                builder.append(timeFormat.format(Date(line.dateAndTime)))
                builder.setSpan(
                    ForegroundColorSpan(MUTED),
                    0,
                    builder.length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )

                builder.append(' ')
                builder.append(line.level.name.first())

                val levelStart = builder.length - 1

                builder.setSpan(
                    ForegroundColorSpan(levelColor(line.level)),
                    levelStart,
                    builder.length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )

                builder.append('/')
                builder.append(line.tag)
                builder.append(": ")
                builder.append(line.content)

                view.text = builder
            }
        }

        private companion object {
            const val CACHED_LINES = 512
            const val TEXT_SIZE_SP = 12f
            const val PADDING_PX = 10

            const val TEXT = 0xFFCFD8DC.toInt()
            const val MUTED = 0xFF78909C.toInt()

            fun levelColor(level: LogLevel): Int = when (level) {
                LogLevel.VERBOSE -> 0xFF9E9E9E.toInt()
                LogLevel.DEBUG -> 0xFF64B5F6.toInt()
                LogLevel.INFO -> 0xFF81C784.toInt()
                LogLevel.WARNING -> 0xFFFFB74D.toInt()
                LogLevel.ERROR -> 0xFFE57373.toInt()
                LogLevel.FATAL -> 0xFFFF5252.toInt()
                LogLevel.SILENT -> 0xFFB0BEC5.toInt()
            }
        }
    }

    private companion object {
        /** Rows kept in the adapter; far more than the display can show, bounded for memory. */
        const val MAX_ROWS = 600

        /** Upper bound of buffered lines a filtered render walks from the tail (main thread). */
        const val MAX_MATCH_SCAN_ROWS = 20_000

        /** At most five list refreshes a second, whatever logcat's rate is. */
        const val MIN_RENDER_INTERVAL_MS = 200L

        /** Extra passes one render may make to show lines that arrived while it was in flight. */
        const val MAX_CATCH_UP_ROUNDS = 2

        /** Pause before re-subscribing a failed flow, so a hard failure cannot spin. */
        const val RESUBSCRIBE_DELAY_MS = 1_000L

        const val LOGS_TAG = "VirtualDisplayLogs"

        /** Display name assigned by tools/vd/VdMain.java (VirtualDisplay.NAME). */
        const val VIRTUAL_DISPLAY_NAME = "minivd"

        /** Owner of the display created through the shell-hosted host process. */
        const val SHELL_PACKAGE = "com.android.shell"

        const val MIN_TEXT_SIZE_SP = 6f
        const val MAX_TEXT_SIZE_SP = 24f

        const val PADDING_PX = 10
        const val BACKGROUND = 0xFF000000.toInt()
        const val MUTED = 0xFF78909C.toInt()
    }
}
