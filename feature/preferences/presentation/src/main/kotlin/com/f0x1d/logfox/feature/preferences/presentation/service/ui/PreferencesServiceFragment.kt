package com.f0x1d.logfox.feature.preferences.presentation.service.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.util.Log
import android.view.View
import android.widget.EditText
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections
import java.util.UUID
import androidx.core.content.ContextCompat
import androidx.fragment.app.viewModels
import androidx.lifecycle.lifecycleScope
import androidx.preference.Preference
import androidx.preference.PreferenceManager
import androidx.preference.SwitchPreferenceCompat
import com.f0x1d.logfox.core.context.isHorizontalOrientation
import com.f0x1d.logfox.core.context.toast
import com.f0x1d.logfox.core.tea.BaseStorePreferenceFragment
import com.f0x1d.logfox.core.ui.icons.Icons
import com.f0x1d.logfox.core.ui.preference.setupAsListPreference
import com.f0x1d.logfox.core.ui.view.setupBackButtonForNavController
import com.f0x1d.logfox.feature.logging.api.domain.GetLogcatBufferSizesUseCase
import com.f0x1d.logfox.feature.logging.api.domain.SetLogcatBufferSizeUseCase
import com.f0x1d.logfox.feature.preferences.presentation.R
import com.f0x1d.logfox.feature.preferences.presentation.service.PreferencesServiceCommand
import com.f0x1d.logfox.feature.preferences.presentation.service.PreferencesServiceSideEffect
import com.f0x1d.logfox.feature.preferences.presentation.service.PreferencesServiceState
import com.f0x1d.logfox.feature.preferences.presentation.service.PreferencesServiceViewModel
import com.f0x1d.logfox.feature.preferences.presentation.service.PreferencesServiceViewState
import com.f0x1d.logfox.feature.strings.Strings
import com.f0x1d.logfox.feature.terminals.api.base.TerminalType
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.f0x1d.logfox.core.ui.dialog.currentFragment
import com.f0x1d.logfox.core.ui.dialog.showCallbackDialog
import dagger.hilt.android.AndroidEntryPoint
import dev.chrisbanes.insetter.applyInsetter
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@AndroidEntryPoint
internal class PreferencesServiceFragment :
    BaseStorePreferenceFragment<
        PreferencesServiceViewState,
        PreferencesServiceState,
        PreferencesServiceCommand,
        PreferencesServiceSideEffect,
        PreferencesServiceViewModel,
        >() {

    override val viewModel by viewModels<PreferencesServiceViewModel>()

    // Terminal-dependent actions of this screen (logcat buffer resize) go through the same
    // use cases the rest of the app uses, so they run on whichever backend is selected
    @Inject
    lateinit var getLogcatBufferSizesUseCase: GetLogcatBufferSizesUseCase

    @Inject
    lateinit var setLogcatBufferSizeUseCase: SetLogcatBufferSizeUseCase

    /**
     * The delayed MCP refreshes that are still waiting on the view.
     *
     * They used to be posted and forgotten: after leaving the screen the queued runnables kept
     * the fragment view reachable for up to [MCP_REFRESH_DELAY_MS] * 6 ms, and opening the
     * screen again within that window stacked yet another three of them. They are tracked so
     * [onDestroyView] can take them back.
     */
    private val pendingMcpRefreshes = mutableListOf<Runnable>()

    /** The open logcat buffer dialog, dismissed in [onDestroyView] so rotation cannot leak it. */
    private var logcatBufferDialog: LogcatBufferDialog? = null

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        val sharedPreferences = PreferenceManager.getDefaultSharedPreferences(requireContext())

        if (!sharedPreferences.contains(PREF_MCP_SERVER_ENABLED_DEFAULT_V2)) {
            val editor = sharedPreferences.edit()
                .putBoolean(PREF_MCP_SERVER_ENABLED_DEFAULT_V2, true)

            // Off for fresh installs: exposing logcat over the network is opt-in. Existing
            // users keep the value they chose (the key already exists for them).
            if (!sharedPreferences.contains(PREF_MCP_SERVER_ENABLED)) {
                editor.putBoolean(PREF_MCP_SERVER_ENABLED, false)
            }

            editor.apply()
        }

        addPreferencesFromResource(R.xml.settings_service)

        findPreference<SwitchPreferenceCompat>("pref_start_on_boot")?.apply {
            setOnPreferenceChangeListener { _, newValue ->
                send(PreferencesServiceCommand.StartOnBootChanged(newValue as Boolean))
                true
            }
        }

        findPreference<SwitchPreferenceCompat>("pref_show_logs_from_app_launch")?.apply {
            setOnPreferenceChangeListener { _, newValue ->
                send(PreferencesServiceCommand.ShowLogsFromAppLaunchChanged(newValue as Boolean))
                true
            }
        }

        setupMcpPreferences()

        setupWirelessAdbPreference()
        setupLogcatBufferPreference()
        setupBatteryOptimizationPreference()
    }

    /**
     * Opens the wireless ADB setup screen.
     *
     * That screen has to live in the `app` module (it needs the concrete connection manager and
     * a layout), and a feature module may not reference app classes - so it is addressed by its
     * class name. The string is the one declared in the manifest fragment for this change.
     */
    private fun setupWirelessAdbPreference() {
        findPreference<Preference>(PREF_ADB_PAIRING)?.setOnPreferenceClickListener {
            openWirelessAdbSetup()

            true
        }
    }

    /** Opens the wireless ADB screen, which lives in the app module (addressed by class name). */
    private fun openWirelessAdbSetup() {
        val ctx = context ?: return
        val intent = Intent().setClassName(ctx.packageName, ADB_SETUP_ACTIVITY)

        // No manifest entry yet: a toast beats an ActivityNotFoundException
        runCatching { startActivity(intent) }
            .onFailure { ctx.toast(Strings.adb_setup_unavailable) }
    }

    private fun setupLogcatBufferPreference() {
        findPreference<Preference>(PREF_LOGCAT_BUFFER_SIZE)?.setOnPreferenceClickListener {
            showLogcatBufferSizeDialog()

            true
        }
    }

    /**
     * Battery optimization whitelist entry.
     *
     * The text is the state, so the item is only useful if the summary is refreshed whenever the
     * screen comes back: the user leaves for the system dialog, allows LogFox there, and returns.
     * `onResume` does that refresh - see [refreshBatteryOptimizationPreference].
     */
    private fun setupBatteryOptimizationPreference() {
        findPreference<Preference>(PREF_BATTERY_OPTIMIZATION)?.setOnPreferenceClickListener {
            openBatteryOptimizationSettings()

            true
        }
    }

    private fun refreshBatteryOptimizationPreference() {
        val ctx = context ?: return

        val ignored = BatteryOptimization.isIgnoring(ctx)

        findPreference<Preference>(PREF_BATTERY_OPTIMIZATION)?.summary = ctx.getString(
            if (ignored) {
                Strings.battery_optimization_summary_ignored
            } else {
                Strings.battery_optimization_summary_not_ignored
            },
        )
    }

    /**
     * Not ignored: ask the system directly ("allow to run in the background?").
     * Already ignored: the full battery optimization list, where the entry can be removed again.
     *
     * Both activities are optional - OEM builds ship without one or the other, and the direct
     * request also needs REQUEST_IGNORE_BATTERY_OPTIMIZATIONS in the manifest - so a failure falls
     * back to the settings list, and only when that fails too the user gets a toast instead of a
     * crash. No exception is swallowed silently here: the toast tells the user nothing happened.
     */
    private fun openBatteryOptimizationSettings() {
        val ctx = context ?: return

        val ignored = BatteryOptimization.isIgnoring(ctx)

        val opened = runCatching { ctx.startActivity(BatteryOptimization.requestIntent(ctx, ignored)) }.isSuccess ||
            runCatching { ctx.startActivity(BatteryOptimization.settingsIntent()) }.isSuccess

        if (!opened) ctx.toast(Strings.battery_optimization_settings_unavailable)
    }

    /**
     * Shows [LogcatBufferDialog]: it reads `logcat -g` on the click (never while the screen is
     * being built, that would fork a shell on open), offers presets and a custom KiB value, and
     * explains a permission failure with the next step instead of a raw shell message.
     */
    private fun showLogcatBufferSizeDialog() {
        val ctx = context ?: return

        logcatBufferDialog?.dismiss()

        val dialog = LogcatBufferDialog(
            context = ctx,
            scope = viewLifecycleOwner.lifecycleScope,
            getSizes = { getLogcatBufferSizesUseCase() },
            setSize = { buffers, sizeKiB -> setLogcatBufferSizeUseCase(buffers, sizeKiB) },
            onOpenWirelessAdb = { openWirelessAdbSetup() },
            onSizesChanged = { sizes ->
                findPreference<Preference>(PREF_LOGCAT_BUFFER_SIZE)?.summary = ctx.getString(
                    Strings.logcat_buffer_current,
                    sizes.entries.joinToString(" · ") { (name, sizeKiB) ->
                        "$name ${LogcatBufferDialog.formatSize(sizeKiB)}"
                    }.ifEmpty { ctx.getString(Strings.logcat_buffer_unknown) },
                )
            },
        )
        logcatBufferDialog = dialog
        dialog.show()
    }

    private fun setupMcpPreferences() {
        findPreference<SwitchPreferenceCompat>(PREF_MCP_SERVER_ENABLED)?.apply {
            val preferences = PreferenceManager.getDefaultSharedPreferences(requireContext())

            if (!preferences.contains(PREF_MCP_SERVER_ENABLED)) {
                // Off by default: the server exposes logcat over the network, so turning it
                // on is an explicit decision, not something a fresh install does silently
                preferences.edit().putBoolean(PREF_MCP_SERVER_ENABLED, false).apply()

                isChecked = false
            }

            setOnPreferenceChangeListener { _, newValue ->
                if (newValue as Boolean) {
                    startMcpServer()
                } else {
                    stopMcpServer()
                }

                true
            }
        }

        findPreference<SwitchPreferenceCompat>(PREF_MCP_SERVER_AUTH)?.setOnPreferenceChangeListener { _, value ->
            val enabled = value as Boolean

            PreferenceManager.getDefaultSharedPreferences(requireContext())
                .edit()
                .putBoolean(PREF_MCP_SERVER_AUTH, enabled)
                .apply()

            // The token is read when the server starts, so a restart is required
            restartMcpServer()

            true
        }

        findPreference<Preference>(PREF_MCP_SERVER_TOKEN)?.setOnPreferenceClickListener {
            if (isMcpAuthEnabled()) {
                copyMcpText(mcpToken())
            } else {
                requireContext().toast(Strings.mcp_token_auth_off)
            }

            true
        }

        findPreference<Preference>(PREF_MCP_SERVER_TOKEN_REGENERATE)?.setOnPreferenceClickListener {
            confirmRegenerateToken()

            true
        }

        findPreference<Preference>(PREF_MCP_SERVER_TOKEN_CUSTOM)?.setOnPreferenceClickListener {
            showCustomTokenDialog()

            true
        }

        findPreference<Preference>(PREF_MCP_SERVER_PORT)?.setOnPreferenceClickListener {
            showMcpPortDialog()

            true
        }

        findPreference<Preference>(PREF_MCP_SERVER_LOCAL_LINK)?.setOnPreferenceClickListener { preference ->
            copyMcpLink(preference.summary?.toString())

            true
        }

        findPreference<Preference>(PREF_MCP_SERVER_LAN_LINK)?.setOnPreferenceClickListener { preference ->
            copyMcpLink(preference.summary?.toString())

            true
        }

        findPreference<Preference>(PREF_MCP_SERVER_COPY_CONFIG)?.setOnPreferenceClickListener {
            copyMcpClientConfig()

            true
        }

        refreshMcpPreferences()
    }

    private fun refreshMcpPreferences() {
        val preferences = PreferenceManager.getDefaultSharedPreferences(requireContext())

        val enabled = preferences.getBoolean(PREF_MCP_SERVER_ENABLED, false)
        val configuredPort = preferences.getInt(PREF_MCP_SERVER_PORT, MCP_DEFAULT_PORT)

        val running = preferences.getBoolean(PREF_MCP_SERVER_RUNNING, false)
        val activePort = preferences.getInt(PREF_MCP_SERVER_ACTIVE_PORT, configuredPort)
        val error = preferences.getString(PREF_MCP_SERVER_ERROR, null)

        findPreference<SwitchPreferenceCompat>(PREF_MCP_SERVER_ENABLED)?.isChecked = enabled
        findPreference<SwitchPreferenceCompat>(PREF_MCP_SERVER_AUTH)?.isChecked =
            preferences.getBoolean(PREF_MCP_SERVER_AUTH, true)

        findPreference<Preference>(PREF_MCP_SERVER_STATUS)?.summary = when {
            running -> getString(Strings.server_running, activePort)
            !error.isNullOrBlank() -> getString(Strings.server_start_failed, error)
            else -> getString(Strings.server_stopped)
        }

        findPreference<Preference>(PREF_MCP_SERVER_PORT)?.summary = getString(Strings.default_port, configuredPort.toString())

        // What a client can actually call; the list is published by the server manager
        findPreference<Preference>(PREF_MCP_SERVER_TOOLS)?.summary =
            preferences.getString(PREF_MCP_TOOL_NAMES, null)?.takeIf { it.isNotBlank() } ?: "—"

        // The token lives in its own (non-backed-up) preferences file - reading it from the
        // default file here is why the settings screen never showed one. The address no
        // longer carries the secret: clients send `Authorization: Bearer <token>`.
        val authEnabled = preferences.getBoolean(PREF_MCP_SERVER_AUTH, true)

        findPreference<Preference>(PREF_MCP_SERVER_TOKEN)?.apply {
            summary = if (authEnabled) {
                "${maskToken(mcpToken())}\n${getString(Strings.mcp_access_token_desc)}"
            } else {
                getString(Strings.mcp_token_auth_off)
            }
        }

        findPreference<Preference>(PREF_MCP_SERVER_TOKEN_REGENERATE)?.isEnabled = authEnabled
        findPreference<Preference>(PREF_MCP_SERVER_TOKEN_CUSTOM)?.isEnabled = authEnabled

        val localLink = if (running) "http://127.0.0.1:$activePort/mcp" else null
        val lanLink = if (running) lanAddress()?.let { "http://$it:$activePort/mcp" } else null

        findPreference<Preference>(PREF_MCP_SERVER_LOCAL_LINK)?.summary =
            localLink ?: getString(Strings.not_set)

        findPreference<Preference>(PREF_MCP_SERVER_LAN_LINK)?.summary =
            lanLink ?: getString(Strings.not_set)
    }

    // Enumerating interfaces is a binder/kernel walk (tens of milliseconds on a device with
    // many interfaces), and one screen refresh used to ask for it up to four times. A short TTL
    // keeps the shown address correct while collapsing those calls into one - and the walk now
    // runs on Dispatchers.IO: doing it on the main thread in onCreatePreferences dropped frames
    // every time the screen opened. Until the probe answers the cached (or null) value is shown.
    private var lanAddressCache: String? = null
    private var lanAddressFetchedAt = 0L
    private var lanAddressFetching = false

    private fun lanAddress(): String? {
        val now = System.currentTimeMillis()

        if (now - lanAddressFetchedAt < LAN_ADDRESS_TTL_MS) return lanAddressCache

        if (!lanAddressFetching) {
            lanAddressFetching = true

            viewLifecycleOwner.lifecycleScope.launch {
                try {
                    val resolved = withContext(Dispatchers.IO) { resolveLanAddress() }

                    lanAddressCache = resolved
                    lanAddressFetchedAt = System.currentTimeMillis()

                    if (view != null) refreshMcpPreferences()
                } finally {
                    lanAddressFetching = false
                }
            }
        }

        return lanAddressCache
    }

    private fun resolveLanAddress(): String? = runCatching {
        Collections.list(NetworkInterface.getNetworkInterfaces())
            .filter { it.isUp && !it.isLoopback && !it.isVirtual }
            .sortedByDescending { it.name.startsWith("wlan") || it.name.startsWith("eth") }
            .flatMap { Collections.list(it.inetAddresses) }
            .filterIsInstance<Inet4Address>()
            .firstOrNull { it.isSiteLocalAddress && !it.isLoopbackAddress }
            ?.hostAddress
    }.getOrNull()

    // ---- MCP access token -------------------------------------------------------------
    // The token must NOT live in the default preferences file: that file is included in Auto
    // Backup, and the token is the only thing guarding a server that listens on the LAN.
    // Constants are kept in sync with McpServerManagerImpl (same file name and key).

    private fun secretPreferences(context: Context) =
        context.getSharedPreferences(MCP_SECRET_PREFS_NAME, Context.MODE_PRIVATE)

    private fun secretPreferences() = secretPreferences(requireContext())

    private fun isMcpAuthEnabled() = PreferenceManager.getDefaultSharedPreferences(requireContext())
        .getBoolean(PREF_MCP_SERVER_AUTH, true)

    /**
     * Current token, generating one on first use so the settings screen can always show what
     * a client has to send. Mirrors the migration the server does (older builds stored it in
     * the default file).
     */
    private fun mcpToken(): String = mcpToken(requireContext())

    /**
     * Context-based variant: a retained dialog spec re-runs its configure block after a rotation,
     * when the fragment that opened it is no longer attached (requireContext() threw
     * IllegalStateException and crashed the app).
     */
    private fun mcpToken(context: Context): String {
        val secret = secretPreferences(context)

        secret.getString(PREF_MCP_SERVER_TOKEN, null)?.takeIf { it.isNotBlank() }?.let { return it }

        val legacy = PreferenceManager.getDefaultSharedPreferences(context)
            .getString(PREF_MCP_SERVER_TOKEN, null)
            ?.takeIf { it.isNotBlank() }

        val token = legacy ?: UUID.randomUUID().toString().replace("-", "")

        secret.edit().putString(PREF_MCP_SERVER_TOKEN, token).apply()

        if (legacy != null) {
            PreferenceManager.getDefaultSharedPreferences(context)
                .edit().remove(PREF_MCP_SERVER_TOKEN).apply()
        }

        return token
    }

    private fun storeMcpToken(token: String) {
        secretPreferences().edit().putString(PREF_MCP_SERVER_TOKEN, token).apply()
    }

    private fun maskToken(token: String): String = when {
        // `first()` and `repeat(-1)` both throw: a blank token (a hand-edited or restored
        // preferences file) crashed the settings screen instead of showing an empty value
        token.isEmpty() -> ""

        token.length <= 12 -> token.first() + "•".repeat(token.length - 1)

        else -> token.take(4) + "…" + token.takeLast(4)
    }

    private fun copyMcpText(value: String) {
        val context = requireContext()

        // Feedback outside the runCatching: when the clipboard refused (or is unavailable) the
        // old code swallowed the failure together with the only toast, so a tap did nothing
        val copied = runCatching {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                ?: return@runCatching false

            clipboard.setPrimaryClip(ClipData.newPlainText(context.getString(Strings.mcp_access_token), value))
            true
        }.getOrDefault(false)

        context.toast(
            if (copied) {
                context.getString(Strings.preference_copied, value)
            } else {
                context.getString(Strings.error, "clipboard")
            },
        )
    }

    private fun confirmRegenerateToken() = requireContext().showCallbackDialog(
        tag = "mcp_token_regenerate_dialog",
        configure = { context, _, builder ->
            builder
                .setIcon(Icons.ic_dialog_warning)
                .setTitle(Strings.mcp_token_regenerate)
                .setMessage(Strings.mcp_token_regenerate_confirm)
                .setPositiveButton(Strings.yes) { _, _ ->
                    val token = UUID.randomUUID().toString().replace("-", "")

                    context.currentFragment<PreferencesServiceFragment>()?.apply {
                        storeMcpToken(token)
                        restartMcpServer()
                        refreshMcpPreferencesLater()
                        // The toast says "copied to clipboard": actually put the new token there
                        copyMcpText(token)
                    }
                }
                .setNegativeButton(Strings.no, null)
        },
    )

    private fun showCustomTokenDialog() = requireContext().showCallbackDialog(
        tag = "mcp_token_custom_dialog",
        configure = { context, _, builder ->
            val editText = EditText(context).apply {
                // Stable id: CallbackDialogFragment restores widget state by id, and a view
                // without one was skipped, so a typed token was lost on rotation
                id = TOKEN_EDIT_ID
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                isSingleLine = true
                setText(mcpToken(context))
                setSelection(text.length)
            }

            builder
                .setIcon(Icons.ic_dialog_terminal)
                .setTitle(Strings.mcp_token_custom)
                .setMessage(Strings.mcp_token_custom_desc)
                .setView(editText)
                .setPositiveButton(Strings.save) { _, _ ->
                    val value = editText.text?.toString()?.trim().orEmpty()

                    context.currentFragment<PreferencesServiceFragment>()?.let { fragment ->
                        if (!TOKEN_PATTERN.matches(value)) {
                            context.toast(Strings.mcp_token_custom_invalid)
                            return@let
                        }

                        fragment.storeMcpToken(value)
                        fragment.restartMcpServer()
                        fragment.refreshMcpPreferencesLater()
                        context.toast(Strings.mcp_token_updated)
                    }
                }
                .setNegativeButton(Strings.no, null)
        },
    )

    /**
     * The service starts/stops on a background thread and publishes its state afterwards, so
     * a single refresh often ran before the new status existed and the screen stayed on
     * "stopped". Retry a few times instead of asking the user to reopen the screen.
     */
    private fun refreshMcpPreferencesLater() {
        val view = view ?: return

        listOf(MCP_REFRESH_DELAY_MS, MCP_REFRESH_DELAY_MS * 3, MCP_REFRESH_DELAY_MS * 6).forEach { delayMs ->
            lateinit var refresh: Runnable

            refresh = Runnable {
                // Remove the executed callback so the list (and the view it captures) does not
                // grow with every MCP setting toggle until the view is destroyed.
                pendingMcpRefreshes.remove(refresh)
                view.removeCallbacks(refresh)

                if (isAdded && this.view === view) refreshMcpPreferences()
            }

            pendingMcpRefreshes.add(refresh)

            runCatching { view.postDelayed(refresh, delayMs) }
        }
    }

    override fun onDestroyView() {
        val view = view

        if (view != null) pendingMcpRefreshes.forEach { refresh -> view.removeCallbacks(refresh) }

        pendingMcpRefreshes.clear()
        logcatBufferDialog?.dismiss()
        logcatBufferDialog = null

        super.onDestroyView()
    }

    /**
     * Builds a ready-to-paste `mcpServers` entry for the current backend, token included.
     *
     * Handing the user a working snippet removes the usual failure mode (URL without /mcp,
     * token in the wrong place) that looks like "the server does not work".
     */
    private fun copyMcpClientConfig() {
        val context = requireContext()
        val preferences = PreferenceManager.getDefaultSharedPreferences(context)

        val port = preferences.getInt(PREF_MCP_SERVER_ACTIVE_PORT, MCP_DEFAULT_PORT)
        val host = lanAddress() ?: "127.0.0.1"
        val token = if (isMcpAuthEnabled()) mcpToken() else null

        val json = buildString {
            append("{\"mcpServers\":{\"logfox\":{\"type\":\"http\",\"url\":\"http://")
            append(host).append(':').append(port).append("/mcp\"")

            if (token != null) {
                append(",\"headers\":{\"Authorization\":\"Bearer ").append(token).append("\"}")
            }

            append("}}}")
        }

        runCatching {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager

            clipboard.setPrimaryClip(ClipData.newPlainText(context.getString(Strings.mcp_server), json))

            context.toast(Strings.mcp_config_copied)
        }
    }

    private fun copyMcpLink(link: String?) {
        val context = requireContext()

        if (link.isNullOrBlank() || link == getString(Strings.not_set)) {
            return
        }

        runCatching {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager

            clipboard.setPrimaryClip(ClipData.newPlainText(context.getString(Strings.mcp_server), link))

            context.toast(context.getString(Strings.preference_copied, link))
        }
    }

    private fun startMcpServer() {
        runCatching {
            ContextCompat.startForegroundService(requireContext(), mcpServerIntent())
        }

        refreshMcpPreferencesLater()
    }

    private fun stopMcpServer() {
        runCatching {
            ContextCompat.startForegroundService(
                requireContext(),
                mcpServerIntent().apply { action = MCP_SERVICE_ACTION_STOP },
            )
        }

        refreshMcpPreferencesLater()
    }

    private fun restartMcpServer() {
        runCatching {
            ContextCompat.startForegroundService(
                requireContext(),
                mcpServerIntent().apply { action = MCP_SERVICE_ACTION_RESTART },
            )
        }

        refreshMcpPreferencesLater()
    }

    private fun mcpServerIntent() = Intent().apply {
        component = ComponentName(requireContext().packageName, MCP_SERVICE_CLASS)
    }

    private fun showMcpPortDialog() = requireContext().showCallbackDialog(
        tag = "mcp_port_dialog",
        configure = { context, _, builder ->
            val preferences = PreferenceManager.getDefaultSharedPreferences(context)

            val editText = EditText(context).apply {
                id = PORT_EDIT_ID
                inputType = InputType.TYPE_CLASS_NUMBER
                setText(preferences.getInt(PREF_MCP_SERVER_PORT, MCP_DEFAULT_PORT).toString())
            }

            builder
                .setTitle(Strings.server_port)
                .setView(editText)
                .setPositiveButton(Strings.save) { _, _ ->
                    val port = editText.text.toString().toIntOrNull()

                    if (port == null || port < MCP_MIN_PORT || port > MCP_MAX_PORT) {
                        context.toast(Strings.invalid_port)

                        return@setPositiveButton
                    }

                    preferences.edit().putInt(PREF_MCP_SERVER_PORT, port).apply()

                    // The dialog spec outlives this fragment instance across a rotation, so
                    // resolve the current fragment instead of touching the old view tree
                    val host = context.currentFragment<PreferencesServiceFragment>()

                    host?.findPreference<Preference>(PREF_MCP_SERVER_PORT)?.summary =
                        context.getString(Strings.default_port, port.toString())

                    if (preferences.getBoolean(PREF_MCP_SERVER_ENABLED, false)) {
                        host?.restartMcpServer()
                    } else {
                        host?.refreshMcpPreferences()
                    }
                }
                .setNegativeButton(Strings.close, null)
        },
    )

    override fun onResume() {
        super.onResume()

        runCatching { refreshMcpPreferences() }

        // Coming back from the system battery optimization dialog/window: the whitelist state
        // lives outside the app, so the summary has to be re-read instead of remembered
        runCatching { refreshBatteryOptimizationPreference() }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        view.findViewById<MaterialToolbar>(R.id.toolbar).apply {
            setTitle(Strings.service)
            setupBackButtonForNavController()
        }

        listView.apply {
            clipToPadding = false
            applyInsetter {
                type(navigationBars = true) {
                    padding(vertical = requireContext().isHorizontalOrientation)
                }
            }
        }
    }

    override fun render(state: PreferencesServiceViewState) {
        findPreference<Preference>("pref_selected_terminal_index")?.apply {
            // Fall back to the raw keys while the names have not been loaded yet: returning
            // early left the item without any click listener, so it looked dead
            val terminalNamesArray = state.terminalNames
                .ifEmpty { TerminalType.entries.map { it.key } }
                .toTypedArray()
            val selectedIndex = TerminalType.entries.indexOf(state.selectedTerminalType)

            setupAsListPreference(
                setupDialog = { setIcon(Icons.ic_dialog_terminal) },
                items = terminalNamesArray,
                selected = { _ -> selectedIndex },
                onSelected = { context, index ->
                    val type = TerminalType.entries[index]

                    Log.d(TERMINAL_LOG_TAG, "backend selected: $type")

                    context.currentFragment<PreferencesServiceFragment>()
                        ?.submit(PreferencesServiceCommand.TerminalSelected(type))
                },
            )

            val name = terminalNamesArray.getOrNull(selectedIndex) ?: ""
            summary = if (state.switching) {
                "${getString(Strings.waiting_confirmation)} $name"
            } else {
                name
            }
        }
    }

    override fun handleSideEffect(sideEffect: PreferencesServiceSideEffect) {
        when (sideEffect) {
            is PreferencesServiceSideEffect.ShowTerminalChangedToast -> {
                requireContext().toast(Strings.terminal_changed)
            }

            is PreferencesServiceSideEffect.ShowTerminalRestartDialog -> {
                requireContext().showCallbackDialog(
                    tag = "terminal_restart_dialog",
                    configure = { context, _, builder ->
                        builder
                            .setIcon(Icons.ic_dialog_terminal)
                            .setTitle(Strings.new_terminal_selected)
                            .setMessage(Strings.new_terminal_selected_question)
                            .setPositiveButton(Strings.yes) { _, _ ->
                                context.currentFragment<PreferencesServiceFragment>()?.submit(
                                    PreferencesServiceCommand.ConfirmRestartLogging,
                                )
                            }
                            // "No" is a negative answer, not a neutral one: it must also drop
                            // the not-yet-saved selection, otherwise the screen keeps showing
                            // a backend that is not running
                            .setNegativeButton(Strings.no) { _, _ ->
                                context.currentFragment<PreferencesServiceFragment>()?.submit(
                                    PreferencesServiceCommand.CancelRestartLogging,
                                )
                            }
                    },
                )
            }

            is PreferencesServiceSideEffect.ShowTerminalUnavailableToast -> {
                // The reason matters: "Backend is unavailable" gave no hint about what to fix
                requireContext().toast(
                    when (sideEffect.type) {
                        TerminalType.Root -> Strings.root_unavailable
                        TerminalType.Shizuku -> Strings.shizuku_unavailable
                        // No saved address / no network: tapping ADB in the picker must say
                        // where to pair instead of a generic "unavailable"
                        TerminalType.Adb -> Strings.adb_unavailable
                        else -> Strings.terminal_unavailable
                    },
                )
            }

            is PreferencesServiceSideEffect.ShowAndroid13WarningDialog -> {
                requireContext().showCallbackDialog(
                    tag = "android13_boot_warning_dialog",
                    configure = { _, _, builder ->
                        builder
                            .setIcon(Icons.ic_dialog_warning)
                            .setTitle(Strings.warning)
                            .setMessage(Strings.android13_start_on_boot_warning)
                            .setCancelable(false)
                            .setPositiveButton(android.R.string.ok, null)
                    },
                )
            }

            // Business logic side effects - handled by EffectHandler
            else -> Unit
        }
    }

    companion object {
        // Stable dialog widget ids (per process), so the saved widget state matches on rotation
        private val TOKEN_EDIT_ID = View.generateViewId()
        private val PORT_EDIT_ID = View.generateViewId()

        private const val TERMINAL_LOG_TAG = "LogFoxTerminal"
        private const val MCP_SERVICE_CLASS = "com.f0x1d.logfox.mcp.impl.McpServerService"
        private const val MCP_SERVICE_ACTION_STOP = "mcp.STOP_SERVER"
        private const val MCP_SERVICE_ACTION_RESTART = "mcp.RESTART_SERVER"

        private const val PREF_MCP_SERVER_ENABLED = "pref_mcp_server_enabled"
        private const val PREF_MCP_SERVER_ENABLED_DEFAULT_V2 = "pref_mcp_server_enabled_default_v2"

        // Keys from res/xml/settings_service.xml
        private const val PREF_ADB_PAIRING = "pref_adb_pairing"
        private const val PREF_LOGCAT_BUFFER_SIZE = "pref_logcat_buffer_size"
        private const val PREF_BATTERY_OPTIMIZATION = "pref_battery_optimization"

        /** The setup screen lives in the app module; a feature module only sees its name. */
        private const val ADB_SETUP_ACTIVITY = "com.f0x1d.logfox.adb.AdbSetupActivity"

        /** Sizes offered after "do not change": 256 KiB, 1 MiB, 4 MiB, 16 MiB. */
        private val LOGCAT_BUFFER_OPTIONS_KIB = listOf(256, 1024, 4096, 16384)
        private const val PREF_MCP_SERVER_PORT = "pref_mcp_server_port"
        private const val PREF_MCP_SERVER_STATUS = "pref_mcp_server_status"
        private const val PREF_MCP_SERVER_TOKEN = "pref_mcp_server_token"
        private const val PREF_MCP_SERVER_AUTH = "pref_mcp_server_auth_enabled"
        private const val PREF_MCP_SERVER_TOKEN_REGENERATE = "pref_mcp_server_token_regenerate"
        private const val PREF_MCP_SERVER_TOKEN_CUSTOM = "pref_mcp_server_token_custom"

        // Must match McpServerManagerImpl.SECRET_PREFS_NAME / PREF_MCP_SERVER_TOKEN
        private const val MCP_SECRET_PREFS_NAME = "mcp_secret"

        private val TOKEN_PATTERN = Regex("[A-Za-z0-9_.-]{8,128}")

        private const val PREF_MCP_SERVER_COPY_CONFIG = "pref_mcp_server_copy_config"

        private const val PREF_MCP_SERVER_LOCAL_LINK = "pref_mcp_server_local_link"
        private const val PREF_MCP_SERVER_LAN_LINK = "pref_mcp_server_lan_link"

        private const val PREF_MCP_SERVER_RUNNING = "pref_mcp_server_running"
        private const val PREF_MCP_SERVER_ACTIVE_PORT = "pref_mcp_server_active_port"
        private const val PREF_MCP_SERVER_ERROR = "pref_mcp_server_error"

        // Published by McpServerManagerImpl.publishState (tool names never change at runtime)
        private const val PREF_MCP_TOOL_NAMES = "pref_mcp_tool_names"
        private const val PREF_MCP_SERVER_TOOLS = "pref_mcp_server_tools"

        private const val MCP_DEFAULT_PORT = 8765
        private const val MCP_MIN_PORT = 1024
        private const val MCP_MAX_PORT = 65535

        private const val MCP_REFRESH_DELAY_MS = 700L

        /** How long a resolved LAN address is reused before the interfaces are enumerated again. */
        private const val LAN_ADDRESS_TTL_MS = 5_000L
    }
}
