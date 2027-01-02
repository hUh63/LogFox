package com.f0x1d.logfox.presentation.ui.activity

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.constraintlayout.widget.ConstraintSet
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import androidx.navigation.NavController
import androidx.navigation.NavDestination
import androidx.navigation.fragment.NavHostFragment
import androidx.navigation.ui.setupWithNavController
import androidx.transition.ChangeBounds
import androidx.transition.TransitionManager
import com.f0x1d.logfox.R
import com.f0x1d.logfox.core.compat.contrastedNavBarAvailable
import com.f0x1d.logfox.core.compat.gesturesAvailable
import com.f0x1d.logfox.core.context.hasNotificationsPermission
import com.f0x1d.logfox.core.context.hasPermissionToReadLogs
import com.f0x1d.logfox.core.context.isHorizontalOrientation
import com.f0x1d.logfox.core.context.toast
import com.f0x1d.logfox.core.ui.base.activity.BaseActivity
import com.f0x1d.logfox.core.ui.icons.Icons
import com.f0x1d.logfox.databinding.ActivityMainBinding
import com.f0x1d.logfox.feature.navigation.api.Directions
import com.f0x1d.logfox.feature.navigation.api.NavGraphs
import com.f0x1d.logfox.feature.strings.Strings
import com.f0x1d.logfox.presentation.MainCommand
import com.f0x1d.logfox.presentation.MainSideEffect
import com.f0x1d.logfox.presentation.MainViewModel
import com.f0x1d.logfox.presentation.MainViewState
import com.f0x1d.logfox.core.ui.dialog.showCallbackDialog
import com.f0x1d.logfox.feature.crashes.api.data.CrashesRepository
import com.f0x1d.logfox.feature.crashes.api.model.AppCrash
import com.f0x1d.logfox.feature.crashes.api.model.CrashType
import com.f0x1d.logfox.feature.logging.api.presentation.LoggingServiceDelegate
import com.f0x1d.logfox.startup.StartupGuard
import com.google.android.material.snackbar.Snackbar
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File
import javax.inject.Inject

@AndroidEntryPoint
class MainActivity :
    BaseActivity<ActivityMainBinding>(),
    NavController.OnDestinationChangedListener {

    private val viewModel by viewModels<MainViewModel>()

    @Inject
    lateinit var crashesRepository: CrashesRepository

    @Inject
    lateinit var loggingServiceDelegate: LoggingServiceDelegate

    /**
     * Every return to the foreground heals the log pipeline.
     *
     * The foreground service can be destroyed while the process survives (aggressive ROMs,
     * background restrictions). Until now nothing ever re-started it: the UI kept showing the
     * last snapshot and switching the backend sent commands to a service that was gone. This
     * call is idempotent - a healthy session is left untouched.
     */
    override fun onStart() {
        super.onStart()

        if (!StartupGuard.isSafeMode && hasPermissionToReadLogs) {
            runCatching { loggingServiceDelegate.ensureLogging() }
                .onFailure { throwable ->
                    if (throwable is kotlinx.coroutines.CancellationException) throw throwable
                    android.util.Log.w("LogFoxLogs", "ensureLogging failed", throwable)
                }
        }
    }

    private var destinationListenerRegistered = false

    private val navController by lazy {
        val navHostFragment = supportFragmentManager.findFragmentById(
            R.id.nav_host_fragment_content_main,
        ) as NavHostFragment

        navHostFragment.navController
    }

    private val requestNotificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        // The result used to be ignored, and the "asked" flag was written before the request
        // even started: after a denial the crash and recording notifications were dropped
        // silently and the permission was never asked again
        markNotificationsPermissionAsked()

        if (!granted) toast(Strings.no_notification_permission)
    }

    private var barShown = true
    private val barScene by lazy {
        ConstraintSet().apply {
            clone(this@MainActivity, R.layout.activity_main)
        }
    }
    private val noBarScene by lazy {
        ConstraintSet().apply {
            clone(this@MainActivity, R.layout.activity_main_no_bar)
        }
    }
    private val changeBoundsTransition by lazy {
        ChangeBounds().apply {
            duration =
                resources.getInteger(androidx.navigation.ui.R.integer.config_navAnimTime).toLong()
        }
    }

    override fun inflateBinding() = ActivityMainBinding.inflate(layoutInflater)

    /**
     * With `launchMode="singleTop"` a launcher / notification intent can reuse this instance.
     * `onCreate` does not read `intent`, but keeping the active intent up to date avoids a stale
     * intent after process recreation, without re-inflating or resetting the navigation graph.
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
    }

    @SuppressLint("InlinedApi")
    override fun ActivityMainBinding.onCreate(savedInstanceState: Bundle?) {
        setupNavigation(viewModel.state.value.openCrashesOnStartup)
        setupBackPressedHandling()

        barView?.setOnItemReselectedListener {
            // Just do nothing
        }
        setupBarInsets()

        showNotificationPermissionDialogIfNeeded(viewModel.state.value)

        viewModel.sideEffects.collectWithLifecycle { sideEffect ->
            when (sideEffect) {
                MainSideEffect.OpenSetup -> {
                    // A UI side effect produced while the activity was stopped is queued in
                    // the store and replayed on the recreated instance. Navigating again
                    // pushed a second setup screen, so two backs were needed to leave it
                    if (navController.currentDestination?.id != Directions.setupFragment) {
                        runCatching {
                            navController.navigate(Directions.action_global_setupFragment)
                        }
                    }
                }

                MainSideEffect.FinishActivity -> finish()

                else -> Unit // Handled by EffectHandler
            }
        }

        finishStartup()
    }

    /**
     * Called once the activity is really created (binding inflated, navigation set up).
     *
     * Clears the failed-launch counter and turns a previous launch crash into a regular crash
     * row - an app that closes right after the icon was tapped then leaves evidence in the
     * crashes screen instead of vanishing silently.
     */
    private fun finishStartup() {
        val safeMode = StartupGuard.isSafeMode
        val failure = StartupGuard.lastFailure

        StartupGuard.markLaunched()

        importStartupCrashes()

        if (safeMode) {
            showSafeModeNotice(failure)
        }
    }

    private fun importStartupCrashes() {
        val pending = StartupGuard.pendingStartupCrashes()
        if (pending.isEmpty()) return

        lifecycleScope.launch(Dispatchers.IO) {
            pending.forEach { file ->
                importStartupCrash(file)
            }
        }
    }

    private suspend fun importStartupCrash(file: File) {
        if (!file.isFile) return

        val dateAndTime = file.lastModified().takeIf { it > 0 } ?: System.currentTimeMillis()
        val crashDir = File(filesDir, "crashes")
        // Deterministic name: a retry overwrites the same file instead of leaving orphan logs,
        // and it does not start with StartupGuard's pending-report prefix.
        val persistentFile = File(
            crashDir,
            "${dateAndTime}-${Integer.toHexString(file.name.hashCode())}-crash.log",
        )
        val sourcePath = file.canonicalPathSafe()

        // A lookup failure (the database may be exactly what crashed) is not "already imported":
        // try the insert anyway, with its own persistent log file.
        val existing = catchingStartupDb {
            crashesRepository.getAllByDateAndTime(
                dateAndTime = dateAndTime,
                packageName = packageName,
            )
        }.getOrNull()

        if (existing != null && existing.isNotEmpty()) {
            // Only a row whose logFile exists AND is not the pending report itself is healthy.
            // A legacy row pointing at the pending file (or at a deleted path) must be repaired
            // before the source is cleaned up, otherwise its detail and export stay blank.
            val broken = existing.filter { crash ->
                val logFile = crash.logFile
                logFile == null || !logFile.exists() || !logFile.isFile ||
                    logFile.canonicalPathSafe() == sourcePath
            }

            if (broken.isEmpty()) {
                StartupGuard.deletePending(file)
                return
            }

            if (!writeStartupCrashLog(file, persistentFile) || !persistentFile.exists()) return

            val healed = catchingStartupDb {
                broken.forEach { crash -> crashesRepository.update(crash.copy(logFile = persistentFile)) }
            }.isSuccess

            if (healed && persistentFile.exists()) StartupGuard.deletePending(file)
            return
        }

        if (!writeStartupCrashLog(file, persistentFile) || !persistentFile.exists()) return

        val inserted = catchingStartupDb {
            crashesRepository.insert(
                AppCrash(
                    appName = getString(Strings.app_name),
                    packageName = packageName,
                    crashType = CrashType.JAVA,
                    dateAndTime = dateAndTime,
                    logFile = persistentFile,
                ),
            )
        }.getOrNull()

        // Room returns -1 on a failed insert. The row and the persistent log must both exist
        // before the pending file and its external copy are deleted.
        if (inserted != null && inserted >= 0L && persistentFile.exists()) {
            StartupGuard.deletePending(file)
        }
    }

    private suspend fun <T> catchingStartupDb(block: suspend () -> T): Result<T> = try {
        Result.success(block())
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (throwable: Exception) {
        Result.failure(throwable)
    }

    private fun File.canonicalPathSafe(): String =
        runCatching { canonicalPath }.getOrDefault(absolutePath)

    private fun writeStartupCrashLog(source: File, target: File): Boolean = runCatching {
        target.parentFile?.let { dir -> if (!dir.exists()) dir.mkdirs() }
        target.writeText(source.readText())
        target.exists() && target.isFile
    }.getOrDefault(false)

    private fun showSafeModeNotice(failure: String?) {
        runCatching {
            snackbar(
                getString(
                    Strings.startup_safe_mode,
                    failure ?: getString(Strings.startup_safe_mode_unknown),
                ),
            ).setDuration(Snackbar.LENGTH_INDEFINITE)
                .setAction(Strings.startup_safe_mode_open_crashes) {
                    runCatching { navController.navigate(Directions.crashes) }
                }
                .show()
        }
    }

    private fun setupBackPressedHandling() {
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (!navController.navigateUp()) {
                        viewModel.send(MainCommand.BackPressedAtRoot)
                    }
                }
            },
        )
    }

    private fun showNotificationPermissionDialogIfNeeded(state: MainViewState) {
        if (hasNotificationsPermission()) return

        if (state.askedNotificationsPermission) {
            showNotificationSettingsHintIfNeeded(state)
            return
        }

        // A retained dialog: the previous Activity-owned AlertDialog was destroyed by a
        // rotation, losing the prompt forever (its "shown" flag stayed true). The spec
        // lives in an Activity ViewModel, so callbacks resolve on the CURRENT activity.
        showCallbackDialog(
            tag = "notification_permission_dialog",
            configure = { context, _, builder ->
                val activity = context as MainActivity

                builder
                    .setIcon(Icons.ic_dialog_notification_important)
                    .setTitle(Strings.no_notification_permission)
                    .setMessage(Strings.notification_permission_is_required)
                    .setCancelable(false)
                    .setPositiveButton(android.R.string.ok) { _, _ ->
                        // Flagged in the result callback instead: marking it here silenced
                        // the dialog for good even if the system dialog never showed up
                        activity.requestNotificationPermission()
                    }
                    .setNegativeButton(Strings.close) { _, _ ->
                        activity.markNotificationsPermissionAsked()
                    }
            },
        )
    }

    private fun requestNotificationPermission() {
        requestNotificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    /**
     * The permission was already asked (and denied): asking again does nothing on Android 13+,
     * so the only way left is the system settings screen. This hint is shown exactly once and
     * never again, whether the user opens the settings or dismisses it.
     */
    private fun showNotificationSettingsHintIfNeeded(state: MainViewState) {
        if (state.notificationSettingsHintShown) return

        showCallbackDialog(
            tag = "notification_settings_hint_dialog",
            configure = { context, _, builder ->
                val activity = context as MainActivity

                builder
                    .setIcon(Icons.ic_dialog_notification_important)
                    .setTitle(Strings.no_notification_permission)
                    .setMessage(Strings.notification_permission_denied_hint)
                    .setCancelable(false)
                    .setPositiveButton(Strings.open_system_settings) { _, _ ->
                        activity.openAppNotificationSettings()
                        activity.markNotificationSettingsHintShown()
                    }
                    .setNegativeButton(Strings.close) { _, _ ->
                        activity.markNotificationSettingsHintShown()
                    }
            },
        )
    }

    private fun openAppNotificationSettings() {
        // ACTION_APP_NOTIFICATION_SETTINGS needs API 26 (minSdk here is 24): fall back to the
        // app details screen, where notifications can be reached as well
        val notificationSettings = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
        }

        val opened = runCatching { startActivity(notificationSettings) }.isSuccess ||
            runCatching {
                startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:$packageName"),
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }.onFailure { throwable ->
                toast(getString(Strings.error, throwable.localizedMessage))
            }.isSuccess

        if (!opened) {
            toast(getString(Strings.error, packageName))
        }
    }

    private fun markNotificationSettingsHintShown() {
        viewModel.send(MainCommand.MarkNotificationSettingsHintShown)
    }

    // Marking it when the dialog was shown meant a dialog lost to a rotation (it is not a
    // DialogFragment) silenced the prompt forever: the flag said "asked", the user never saw
    // it, and the permission was never requested
    private fun markNotificationsPermissionAsked() {
        viewModel.send(MainCommand.MarkNotificationsPermissionAsked)
    }

    private fun ActivityMainBinding.setupNavigation(openCrashesOnStartup: Boolean) {
        // Registered before the graph: assigning a graph dispatches the restored destination
        // right away, and a listener added afterwards never receives it - so after a rotation
        // the bottom bar stayed visible on screens that must hide it and the navbar colors
        // were left at their defaults
        navController.addOnDestinationChangedListener(this@MainActivity)
        destinationListenerRegistered = true

        navController.graph = navController.navInflater.inflate(NavGraphs.nav_graph).apply {
            setStartDestination(
                startDestId = if (openCrashesOnStartup) {
                    Directions.crashes
                } else {
                    Directions.logs
                },
            )
        }

        barView?.setupWithNavController(navController)
    }

    override fun onDestinationChanged(
        controller: NavController,
        destination: NavDestination,
        arguments: Bundle?,
    ) {
        val barShown = when (destination.id) {
            Directions.setupFragment -> false
            Directions.logsExtendedCopyFragment -> false
            Directions.filtersFragment -> false
            Directions.editFilterFragment -> false
            Directions.appsPickerFragment -> false
            Directions.appCrashesFragment -> false
            Directions.crashDetailsFragment -> false
            else -> true
        }
        val animateBarTransition = when (destination.id) {
            Directions.setupFragment -> false
            else -> true
        }

        if (!gesturesAvailable && contrastedNavBarAvailable) {
            // Deprecated since API 35 (edge-to-edge is enforced there), but on three-button
            // navigation devices this is the only way to tint the bar; the branch already
            // only runs when gestures are unavailable.
            @Suppress("DEPRECATION")
            window.navigationBarColor = when {
                barShown && !isHorizontalOrientation -> Color.TRANSPARENT

                else -> getColor(
                    com.f0x1d.logfox.core.ui.theme.R.color.navbar_transparent_background,
                )
            }
        } else if (gesturesAvailable) {
            window.isNavigationBarContrastEnforced = !(barShown && !isHorizontalOrientation)
        }

        if (this.barShown != barShown) {
            this.barShown = barShown

            binding.root.also {
                if (animateBarTransition) {
                    TransitionManager.beginDelayedTransition(
                        it,
                        changeBoundsTransition,
                    )
                }

                val scene = when (barShown) {
                    true -> barScene
                    else -> noBarScene
                }
                scene.applyTo(it)
            }
        }
    }

    private fun ActivityMainBinding.setupBarInsets() {
        barView?.let { view ->
            ViewCompat.setOnApplyWindowInsetsListener(view) { _, insets ->
                if (isHorizontalOrientation) {
                    val statusBarInsets = insets.getInsets(WindowInsetsCompat.Type.statusBars())

                    view.updatePadding(
                        left = statusBarInsets.left,
                        top = statusBarInsets.top,
                        right = statusBarInsets.right,
                        bottom = statusBarInsets.bottom,
                    )
                } else {
                    val navigationBarsInsets = insets.getInsets(
                        WindowInsetsCompat.Type.navigationBars(),
                    )
                    val imeInsets = insets.getInsets(WindowInsetsCompat.Type.ime())

                    // I don't want to see it above keyboard
                    val imeBottomInset = (imeInsets.bottom - view.height).coerceAtLeast(0)

                    view.updatePadding(
                        left = navigationBarsInsets.left,
                        top = navigationBarsInsets.top,
                        right = navigationBarsInsets.right,
                        bottom = navigationBarsInsets.bottom + imeBottomInset,
                    )
                }

                insets
            }
        }
    }

    override fun onDestroy() {
        // The permission dialog is a DialogFragment now: the FragmentManager owns it and
        // dismisses it with the activity, so nothing manual is needed here

        // Touching `navController` lazy for the first time here used to crash (null fragment
        // cast) when the activity died before setupNavigation ran, masking the real startup
        // error. Only detach if the listener was actually registered.
        if (destinationListenerRegistered) {
            destinationListenerRegistered = false
            runCatching { navController.removeOnDestinationChangedListener(this) }
        }

        super.onDestroy()
    }

    private val ActivityMainBinding.barView get() = bottomNavigation ?: navigationRail
}
