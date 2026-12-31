package com.f0x1d.logfox.mcp.impl

import android.content.Context
import com.f0x1d.logfox.feature.crashes.api.domain.GetAllCrashesFlowUseCase
import com.f0x1d.logfox.feature.crashes.api.domain.GetCrashAndLogByIdFlowUseCase
import com.f0x1d.logfox.feature.crashes.api.domain.SyncDropboxCrashesUseCase
import com.f0x1d.logfox.feature.filters.api.domain.GetAllEnabledFiltersFlowUseCase
import com.f0x1d.logfox.feature.logging.api.domain.ClearLogsUseCase
import com.f0x1d.logfox.feature.logging.api.domain.GetBufferedLogsCountUseCase
import com.f0x1d.logfox.feature.logging.api.domain.GetLogsFlowUseCase
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayRecorder
import com.f0x1d.logfox.feature.logging.api.domain.PlayVirtualDisplayRecordingUseCase
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayLogRecorder
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayUseCase
import com.f0x1d.logfox.feature.logging.api.domain.GetLogsSnapshotUseCase
import com.f0x1d.logfox.feature.logging.api.domain.GetQueryFlowUseCase
import com.f0x1d.logfox.feature.logging.api.domain.UpdateQueryUseCase
import com.f0x1d.logfox.feature.notes.domain.DeleteNoteByIdUseCase
import com.f0x1d.logfox.feature.notes.domain.GetNoteOnceUseCase
import com.f0x1d.logfox.feature.notes.domain.GetLogNoteOnceUseCase
import com.f0x1d.logfox.feature.notes.domain.GetLogNoteSummariesUseCase
import com.f0x1d.logfox.feature.notes.domain.GetNoteSummariesUseCase
import com.f0x1d.logfox.feature.notes.domain.SaveNoteUseCase
import com.f0x1d.logfox.feature.notes.domain.SearchNoteSummariesUseCase
import com.f0x1d.logfox.mcp.api.McpServerManager
import com.f0x1d.logfox.mcp.api.McpTool
import com.f0x1d.logfox.activitychain.ActivityChainStore
import com.f0x1d.logfox.dex.ApkAnalyzer
import com.f0x1d.logfox.dex.DexApkIndex
import com.f0x1d.logfox.pcap.PcapStore
import com.f0x1d.logfox.mcp.impl.regex.SafeRegex
import com.f0x1d.logfox.mcp.impl.tools.ActivityChainTool
import com.f0x1d.logfox.mcp.impl.tools.ApkGroupTool
import com.f0x1d.logfox.mcp.impl.tools.ApkReviewTool
import com.f0x1d.logfox.mcp.impl.tools.ApkScanTool
import com.f0x1d.logfox.mcp.impl.tools.ClearLogsTool
import com.f0x1d.logfox.mcp.impl.tools.DexApiTool
import com.f0x1d.logfox.mcp.impl.tools.DexGroupTool
import com.f0x1d.logfox.mcp.impl.tools.ExportGroupTool
import com.f0x1d.logfox.mcp.impl.tools.LogStatsGroupTool
import com.f0x1d.logfox.mcp.impl.tools.LogsGroupTool
import com.f0x1d.logfox.mcp.impl.tools.NetworkGroupTool
import com.f0x1d.logfox.mcp.impl.tools.ServerGroupTool
import com.f0x1d.logfox.mcp.impl.tools.DexClassesTool
import com.f0x1d.logfox.mcp.impl.tools.DexStringsTool
import com.f0x1d.logfox.mcp.impl.tools.DnsStatsTool
import com.f0x1d.logfox.mcp.impl.tools.CrashesTool
import com.f0x1d.logfox.mcp.impl.tools.DnsEventsTool
import com.f0x1d.logfox.mcp.impl.tools.ExportLogsTool
import com.f0x1d.logfox.mcp.impl.tools.HttpTransactionsTool
import com.f0x1d.logfox.mcp.impl.tools.LogStatsTool
import com.f0x1d.logfox.mcp.impl.tools.LogTimelineTool
import com.f0x1d.logfox.mcp.impl.tools.NotesTool
import com.f0x1d.logfox.mcp.impl.tools.PcapTool
import com.f0x1d.logfox.mcp.impl.tools.ProcessInfoTool
import com.f0x1d.logfox.mcp.impl.tools.QueryTool
import com.f0x1d.logfox.mcp.impl.tools.SearchAndStatsTool
import com.f0x1d.logfox.mcp.impl.tools.SearchLogsTool
import com.f0x1d.logfox.mcp.impl.tools.ServerDiagnosticsTool
import com.f0x1d.logfox.mcp.impl.tools.ServerInfoTool
import com.f0x1d.logfox.mcp.impl.tools.ReadLogsTool
import com.f0x1d.logfox.mcp.impl.tools.StoredLogsTool
import com.f0x1d.logfox.mcp.impl.tools.UiDumpTool
import com.f0x1d.logfox.mcp.impl.tools.VirtualDisplayTool
import com.f0x1d.logfox.net.dns.DnsEventStore
import com.f0x1d.logfox.net.proxy.HttpTransactionStore
import com.f0x1d.logfox.feature.logging.api.domain.GetLogcatBufferSizesUseCase
import com.f0x1d.logfox.feature.logging.api.domain.SetLogcatBufferSizeUseCase
import com.f0x1d.logfox.feature.terminals.api.domain.GetSelectedTerminalUseCase
import com.f0x1d.logfox.mcp.impl.tools.LogSnapshotScan
import androidx.preference.PreferenceManager
import com.google.gson.Gson
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.UUID
import timber.log.Timber
import java.io.File
import java.net.BindException
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class McpServerManagerImpl @Inject constructor(
    private val getLogsFlowUseCase: GetLogsFlowUseCase,
    private val virtualDisplayUseCase: VirtualDisplayUseCase,
    private val virtualDisplayRecorder: VirtualDisplayRecorder,
    private val playVirtualDisplayRecordingUseCase: PlayVirtualDisplayRecordingUseCase,
    private val virtualDisplayLogRecorder: VirtualDisplayLogRecorder,
    private val clearLogsUseCase: ClearLogsUseCase,
    private val getAllCrashesFlowUseCase: GetAllCrashesFlowUseCase,
    private val getCrashAndLogByIdFlowUseCase: GetCrashAndLogByIdFlowUseCase,
    private val getQueryFlowUseCase: GetQueryFlowUseCase,
    private val updateQueryUseCase: UpdateQueryUseCase,
    private val getAllEnabledFiltersFlowUseCase: GetAllEnabledFiltersFlowUseCase,
    private val getLogsSnapshotUseCase: GetLogsSnapshotUseCase,
    private val getBufferedLogsCountUseCase: GetBufferedLogsCountUseCase,
    private val getLogNoteSummariesUseCase: GetLogNoteSummariesUseCase,
    private val getLogNoteOnceUseCase: GetLogNoteOnceUseCase,
    private val getNoteSummariesUseCase: GetNoteSummariesUseCase,
    private val searchNoteSummariesUseCase: SearchNoteSummariesUseCase,
    private val saveNoteUseCase: SaveNoteUseCase,
    private val getNoteOnceUseCase: GetNoteOnceUseCase,
    private val deleteNoteByIdUseCase: DeleteNoteByIdUseCase,
    private val dnsEventStore: DnsEventStore,
    private val httpTransactionStore: HttpTransactionStore,
    private val activityChainStore: ActivityChainStore,
    private val pcapStore: PcapStore,
    private val syncDropboxCrashesUseCase: SyncDropboxCrashesUseCase,
    private val dexApkIndex: DexApkIndex,
    private val apkAnalyzer: ApkAnalyzer,
    private val getSelectedTerminalUseCase: GetSelectedTerminalUseCase,
    private val getLogcatBufferSizesUseCase: GetLogcatBufferSizesUseCase,
    private val setLogcatBufferSizeUseCase: SetLogcatBufferSizeUseCase,
    private val gson: Gson,
    @ApplicationContext private val context: Context,
) : McpServerManager {

    private val toolsLazy: Lazy<Map<String, McpTool>> = lazy { buildToolsMap() }

    private val tools: Map<String, McpTool>
        get() = toolsLazy.value

    @Volatile
    private var server: McpHttpServer? = null

    /**
     * Set by [stopNow], which runs from `onDestroy` and cannot take the suspend lifecycle lock.
     *
     * A stop that arrives while [startLocked] is awaiting the tool map or the token used to be
     * lost: `server` was still null, so the stop returned, and start then bound the port with
     * nobody left to close it - the server kept serving on the LAN with no service and no way
     * to stop it (the next start reported "port in use"). Every suspension point re-checks it.
     */
    private val stopRequested = AtomicBoolean(false)

    // start()/stop() are called from onCreate and from every onStartCommand action, each in
    // its own coroutine. Two overlapping starts both saw `server == null`, both bound the
    // port and the loser reported "port N is already in use" while the server was running
    private val lifecycleMutex = Mutex()

    // stopNow() is not suspend (it runs from onDestroy), but writing preferences must not happen
    // on the main thread: the first access loads a file from disk
    private val publishScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    override var port: Int = McpServerManager.DEFAULT_PORT
        private set

    override val isRunning: Boolean
        get() = server != null

    init {
        Timber.d("[MCP] McpServerManagerImpl initialized")
    }

    override suspend fun start(port: Int) {
        // Reset before taking the lock: clearing it inside startLocked raced with a stopNow()
        // that arrived while the lock was held (its request was overwritten and the server
        // ended up bound with no owner)
        stopRequested.set(false)

        // publishState touches SharedPreferences (disk on first access), so it must not run
        // while holding the lifecycle lock
        val error = lifecycleMutex.withLock { startLocked(port) }

        publishState(error = error)
    }

    private suspend fun startLocked(port: Int): String? {
        if (server != null) {
            Timber.d("[MCP] Server already running on port ${this.port}")

            return null
        }

        Timber.d("[MCP] Server start requested on port $port")

        return try {
            // Building the tool map constructs every input/output schema; keeping it on the
            // caller's (main) thread made the first start visibly janky
            val preparedTools = withContext(Dispatchers.IO) { tools }

            if (stopRequested.get()) {
                Timber.d("[MCP] Stop requested while preparing, aborting start")

                return null
            }

            val instance = McpHttpServer(
                port = port,
                token = ensureToken(),
                gson = gson,
                tools = preparedTools,
                getLogsFlowUseCase = getLogsFlowUseCase,
                virtualDisplayUseCase = virtualDisplayUseCase,
                virtualDisplayLogRecorder = virtualDisplayLogRecorder,
                exportsDir = File(context.filesDir, ExportLogsTool.EXPORT_DIR),
            )

            // Publish the instance *before* starting: start() suspends on IO while binding,
            // and if the service was destroyed in that window stopNow() saw server == null
            // and left the bound socket (and its accept loop) running forever
            server = instance
            this.port = port

            try {
                instance.start()
            } catch (e: Exception) {
                server = null
                runCatching { instance.stop() }
                throw e
            }

            // The service may have been destroyed while the socket was being bound
            if (stopRequested.get()) {
                Timber.d("[MCP] Stop requested while binding, releasing the server")

                server = null
                runCatching { instance.stop() }

                return null
            }

            Timber.d("[MCP] Server start completed, isRunning=$isRunning")

            null
        } catch (e: BindException) {
            // The port was probed with a throwaway ServerSocket before binding, which is a
            // time-of-check/time-of-use race: another process could take the port in between and
            // the start then failed with the raw "bind failed: EADDRINUSE". Bind once and
            // translate: the message the settings screen shows is the same either way.
            Timber.e(e, "[MCP] Port $port is already in use")

            "port $port is already in use"
        } catch (e: Exception) {
            Timber.e(e, "[MCP] Failed to start server on port $port")

            e.message ?: e::class.java.simpleName
        }
    }

    /**
     * Shared secret required by every request. Generated once and shown in the settings
     * screen, otherwise any device on the same network (or a web page via CSRF) could read
     * the whole logcat and clear it.
     */
    private suspend fun ensureToken(): String = withContext(Dispatchers.IO) {
        val preferences = PreferenceManager.getDefaultSharedPreferences(context)

        // Stored in its own file and excluded from Auto Backup / device transfer: the token
        // is the only thing guarding a server that listens on every interface, and the
        // default preferences file is backed up. The migration runs before the auth toggle is
        // checked - a token left behind by an older build must not stay in the backed-up file
        // even while auth is disabled.
        val secret = context.getSharedPreferences(SECRET_PREFS_NAME, Context.MODE_PRIVATE)

        val migrated = secret.getString(PREF_MCP_SERVER_TOKEN, null)?.takeIf { it.isNotBlank() }
            ?: preferences.getString(PREF_MCP_SERVER_TOKEN, null)?.takeIf { it.isNotBlank() }
                ?.also { token ->
                    runCatching {
                        secret.edit().putString(PREF_MCP_SERVER_TOKEN, token).apply()
                    }
                }

        // Always drop the legacy copy from the default prefs file (the one included in Auto
        // Backup): previously it was only removed while migrating, so a token already in the
        // secret file stayed in the backed-up file forever
        if (preferences.contains(PREF_MCP_SERVER_TOKEN)) {
            runCatching { preferences.edit().remove(PREF_MCP_SERVER_TOKEN).apply() }
        }

        // The toggle exists so LAN access can be used without a token when the user accepts
        // the risk; an empty token disables the check in McpHttpServer
        if (!preferences.getBoolean(PREF_MCP_SERVER_AUTH_ENABLED, true)) return@withContext ""

        if (migrated != null) return@withContext migrated

        val generated = UUID.randomUUID().toString().replace("-", "")

        runCatching {
            secret.edit().putString(PREF_MCP_SERVER_TOKEN, generated).apply()
        }

        generated
    }

    override suspend fun stop() {
        lifecycleMutex.withLock { stopLocked() }

        publishState(error = null)
    }

    private suspend fun stopLocked() {
        // Static caches hold compiled NFAs and scan arrays; clear them even when the server
        // object was never created in this process
        runCatching { SafeRegex.clearCache() }
        runCatching { LogSnapshotScan.clearCache() }

        if (server == null) {
            Timber.d("[MCP] Server not running, ignoring")

            return
        }

        Timber.d("[MCP] Server stop requested")

        stopNow()

        Timber.d("[MCP] Server stop completed")
    }

    override fun stopNow() {
        stopRequested.set(true)

        // The compiled-pattern cache is static: a stopped server must not keep large NFAs alive
        runCatching { SafeRegex.clearCache() }

        // Same for the static scan cache (it held the spec's regex and MBs of scan arrays)
        runCatching { LogSnapshotScan.clearCache() }

        // Background work owned by tools (repeating virtual display replays) stops with the
        // server; only close tools that were actually built (never build the map here)
        if (toolsLazy.isInitialized()) {
            tools.values.forEach { tool -> runCatching { tool.close() } }
        }

        val instance = server ?: return

        runCatching { instance.stop() }
            .onFailure { Timber.e(it, "[MCP] Failed to stop server") }

        server = null

        // onDestroy must not block on a preferences disk read
        publishScope.launch { publishState(error = null) }

        Timber.d("[MCP] Server stopped successfully")
    }

    /**
     * Mirrors the current server state into default shared preferences so that the
     * settings screen (which lives in another Gradle module) can render it.
     */
    private suspend fun publishState(error: String?) = withContext(Dispatchers.IO) {
        publishStateInternal(error)
    }

    private fun publishStateInternal(error: String?) {
        runCatching {
            val editor = PreferenceManager.getDefaultSharedPreferences(context)
                .edit()
                .putBoolean(PREF_MCP_SERVER_RUNNING, server != null)
                .putInt(PREF_MCP_SERVER_ACTIVE_PORT, port)
                .putString(PREF_MCP_SERVER_ERROR, error)

            // The settings screen lives in another module and cannot see the tool map;
            // publishing the names lets it show what the server actually offers. Sorted so
            // the list reads the same on every start instead of following registration order.
            //
            // Only when the map already exists: stopNow() runs from onDestroy and used to build
            // the whole tool table (every input/output schema) just to publish its names.
            if (toolsLazy.isInitialized()) {
                editor.putString(PREF_MCP_TOOL_NAMES, tools.keys.sorted().joinToString(", "))
            }

            editor.apply()
        }
    }

    private fun buildToolsMap(): Map<String, McpTool> {
        Timber.d("[MCP] Building tools map...")

        val result = LinkedHashMap<String, McpTool>()

        // Merged tools (1.165): one exposed name per domain, an `action` selects the operation
        // and forwards to the single-purpose implementation below (26 tools used to be listed).
        val readLogsTool = ReadLogsTool(
            getLogsSnapshotUseCase = getLogsSnapshotUseCase,
            getLogsFlowUseCase = getLogsFlowUseCase,
        )
        val searchLogsTool = SearchLogsTool(getLogsSnapshotUseCase = getLogsSnapshotUseCase)
        val clearLogsTool = ClearLogsTool(clearLogsUseCase = clearLogsUseCase)
        val logStatsTool = LogStatsTool(getLogsSnapshotUseCase = getLogsSnapshotUseCase)
        val logTimelineTool = LogTimelineTool(getLogsSnapshotUseCase = getLogsSnapshotUseCase)
        val searchAndStatsTool = SearchAndStatsTool(getLogsSnapshotUseCase = getLogsSnapshotUseCase)
        val exportLogsTool = ExportLogsTool(context = context, getLogsSnapshotUseCase = getLogsSnapshotUseCase)
        val storedLogsTool = StoredLogsTool(context = context)
        val serverInfoTool = ServerInfoTool(
            context = context,
            getBufferedLogsCountUseCase = getBufferedLogsCountUseCase,
            getAllEnabledFiltersFlowUseCase = getAllEnabledFiltersFlowUseCase,
        )
        val serverDiagnosticsTool = ServerDiagnosticsTool()
        val dnsEventsTool = DnsEventsTool(eventStore = dnsEventStore)
        val dnsStatsTool = DnsStatsTool(eventStore = dnsEventStore)
        val httpTransactionsTool = HttpTransactionsTool(store = httpTransactionStore)
        val apkScanTool = ApkScanTool(context = context)
        val apkReviewTool = ApkReviewTool(context = context, analyzer = apkAnalyzer)
        val dexClassesTool = DexClassesTool(context = context, index = dexApkIndex, analyzer = apkAnalyzer)
        val dexStringsTool = DexStringsTool(context = context, index = dexApkIndex, analyzer = apkAnalyzer)
        val dexApiTool = DexApiTool(context = context, index = dexApkIndex, analyzer = apkAnalyzer)

        listOf(
            LogsGroupTool(read = readLogsTool, search = searchLogsTool, clear = clearLogsTool),
            LogStatsGroupTool(summary = logStatsTool, timeline = logTimelineTool, search = searchAndStatsTool),
            ExportGroupTool(export = exportLogsTool, stored = storedLogsTool),
            ServerGroupTool(info = serverInfoTool, diagnostics = serverDiagnosticsTool),
            NetworkGroupTool(dns = dnsEventsTool, dnsStats = dnsStatsTool, http = httpTransactionsTool),
            ApkGroupTool(scan = apkScanTool, review = apkReviewTool),
            DexGroupTool(classes = dexClassesTool, strings = dexStringsTool, api = dexApiTool),
            QueryTool(
                getQueryFlowUseCase = getQueryFlowUseCase,
                updateQueryUseCase = updateQueryUseCase,
                getLogcatBufferSizesUseCase = getLogcatBufferSizesUseCase,
                setLogcatBufferSizeUseCase = setLogcatBufferSizeUseCase,
            ),
            CrashesTool(
                getAllCrashesFlowUseCase = getAllCrashesFlowUseCase,
                getCrashAndLogByIdFlowUseCase = getCrashAndLogByIdFlowUseCase,
                getLogsSnapshotUseCase = getLogsSnapshotUseCase,
                syncDropboxCrashesUseCase = syncDropboxCrashesUseCase,
            ),
            ProcessInfoTool(context = context, getLogsSnapshotUseCase = getLogsSnapshotUseCase),
            NotesTool(
                getNoteSummariesUseCase = getNoteSummariesUseCase,
                searchNoteSummariesUseCase = searchNoteSummariesUseCase,
                getLogNoteSummariesUseCase = getLogNoteSummariesUseCase,
                getLogNoteOnceUseCase = getLogNoteOnceUseCase,
                saveNoteUseCase = saveNoteUseCase,
                getNoteOnceUseCase = getNoteOnceUseCase,
                deleteNoteByIdUseCase = deleteNoteByIdUseCase,
            ),
            VirtualDisplayTool(
                context = context,
                virtualDisplayUseCase = virtualDisplayUseCase,
                recorder = virtualDisplayRecorder,
                playRecordingUseCase = playVirtualDisplayRecordingUseCase,
                logRecorder = virtualDisplayLogRecorder,
            ),
            UiDumpTool(
                context = context,
                getSelectedTerminalUseCase = getSelectedTerminalUseCase,
            ),
            ActivityChainTool(store = activityChainStore),
            PcapTool(store = pcapStore),
        ).forEach { tool ->
            result[tool.name] = tool

            Timber.d("[MCP] Added tool: ${tool.name}")
        }

        Timber.i("[MCP] Tools map built, total ${result.size} tools")

        return result
    }

    private companion object {
        const val PREF_MCP_SERVER_RUNNING = "pref_mcp_server_running"
        const val PREF_MCP_SERVER_TOKEN = "pref_mcp_server_token"
        const val SECRET_PREFS_NAME = "mcp_secret"
        const val PREF_MCP_SERVER_AUTH_ENABLED = "pref_mcp_server_auth_enabled"
        const val PREF_MCP_SERVER_ACTIVE_PORT = "pref_mcp_server_active_port"
        const val PREF_MCP_SERVER_ERROR = "pref_mcp_server_error"
        const val PREF_MCP_TOOL_NAMES = "pref_mcp_tool_names"
    }
}
