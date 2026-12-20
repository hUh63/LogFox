package com.f0x1d.logfox.feature.terminals.impl

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.ParcelFileDescriptor.AutoCloseInputStream
import android.os.ParcelFileDescriptor.AutoCloseOutputStream
import com.f0x1d.logfox.core.di.IODispatcher
import com.f0x1d.logfox.feature.strings.Strings
import com.f0x1d.logfox.feature.terminals.api.base.Terminal
import com.f0x1d.logfox.feature.terminals.api.base.TerminalType
import com.f0x1d.logfox.feature.terminals.api.model.TerminalProcess
import com.f0x1d.logfox.feature.terminals.api.model.TerminalResult
import com.f0x1d.logfox.feature.terminals.presentation.IUserService
import com.f0x1d.logfox.feature.terminals.presentation.service.UserService
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume

@Singleton
internal class ShizukuTerminal @Inject constructor(
    @ApplicationContext private val context: Context,
    @IODispatcher private val ioDispatcher: CoroutineDispatcher,
) : Terminal {

    companion object {
        private const val SHIZUKU_PERMISSION_REQUEST_ID = 8

        /**
         * The user service re-splits a single string with StringTokenizer, so a plain space
         * separator broke every argument containing a space (`-T "01-01 00:00:00.000"` for
         * logcat, tags with spaces). Arguments are joined with a unit separator and split back
         * into an array inside the service.
         */
        const val COMMAND_SEPARATOR = "\u001F"

        // Shizuku callbacks are not guaranteed to arrive (dialog dismissed, Shizuku
        // killed, device profile where the user service can't be started). Waiting
        // forever left the setup screen doing literally nothing on click, see
        // F0x1d/LogFox#249 and F0x1d/LogFox#256
        private const val PERMISSION_TIMEOUT_MS = 30_000L
        private const val BIND_TIMEOUT_MS = 5_000L

        /** A single binder round trip must never take longer than this. */
        private const val EXECUTE_TIMEOUT_MS = 5_000L

        /** Handing out the three pipe descriptors is a local map lookup, not a shell start. */
        private const val DESCRIPTOR_TIMEOUT_MS = 2_000L

        private const val PREFS_NAME = "shizuku_terminal"
        private const val PREF_LAST_PERMISSION_REQUEST_AT = "last_permission_request_at"

        private const val EXIT_CODE_FAILURE = 3

        private const val PERMISSION_RETRY_COOLDOWN_MS = 5 * 60 * 1000L

        /** Threads (and concurrently parked binder calls) allowed at once. */
        private const val BLOCKING_CALLS = 4
    }

    override val type = TerminalType.Shizuku
    override val title = R.string.shizuku

    private val userServiceMutex = Mutex()

    // Two callers (setup screen + logging start-up) used to request the permission at the
    // same time: the second dialog request is dropped by Shizuku, its listener never fires and
    // the 30 s timeout turned "already granted" into "not supported"
    private val permissionMutex = Mutex()

    // Retrying the system dialog on every logging start would cost 30 s each time, so a
    // denied request is only repeated after this cooldown. It is persisted because a fresh
    // process reset the in-memory value and re-opened the dialog (and its 30 s wait) on every
    // cold start - the "first launch hangs on the logs screen" report.
    private var lastPermissionRequestAt = loadPermissionRequestAt()

    /**
     * Binder calls here are blocking and cannot be interrupted. When the Shizuku user service
     * wedged (or the system was busy), the call never returned, the collection job stayed
     * "active" forever and no restart ever happened: the log list just stayed empty. Every
     * blocking call therefore runs here with a deadline, so a stuck binder costs one thread
     * and a restart instead of the whole pipeline.
     *
     * Fixed pool plus a gate: `newCachedThreadPool` never bounded anything - a thread parked
     * in a binder transaction never becomes idle again, so each timed-out call forked another.
     */
    private val blockingCalls = java.util.concurrent.Executors.newFixedThreadPool(BLOCKING_CALLS) { runnable ->
        Thread(runnable, "shizuku-call").apply { isDaemon = true }
    }

    private val blockingGate = java.util.concurrent.Semaphore(BLOCKING_CALLS)

    @Volatile
    private var userService: IUserService? = null

    private val userServiceArgs by lazy {
        Shizuku.UserServiceArgs(ComponentName(context, UserService::class.java))
            .daemon(false)
            .processNameSuffix("service")
            .debuggable(BuildConfig.DEBUG)
            .version(
                context.run {
                    packageManager.getPackageInfo(packageName, 0).versionCode
                },
            )
            .tag(context.getString(Strings.app_name))
    }

    /**
     * Silent availability check.
     *
     * This used to ask for the permission when it was missing, i.e. every log-collection start
     * during the first launch opened the Shizuku dialog and then waited up to 30 s for an
     * answer. The log list stayed empty for that whole time with no explanation, which is
     * exactly the "the app hangs on the logs screen" report. Probing availability must never
     * block on user interaction: [ensureAccess] is the interactive variant, called only when
     * the user actually picks the Shizuku backend.
     */
    override suspend fun isSupported(): Boolean {
        if (!hasPermissionSilently()) return false

        return runCatching { ensureUserServiceBound() }.getOrDefault(false)
    }

    override suspend fun ensureAccess(): Boolean {
        // Interactive: called because the user picked this backend. The cooldown only exists
        // to keep the silent start-up path from reopening the dialog every launch - applying
        // it here meant that after one denied/dismissed request, picking the backend again
        // showed "unavailable" and never asked again (for 5 minutes, persisted across
        // restarts). Explicitly selecting a backend always requests access.
        val hasPermission = runCatching { ensurePermission(interactive = true) }.getOrDefault(false)

        if (hasPermission.not()) return false

        return runCatching { ensureUserServiceBound() }.getOrDefault(false)
    }

    private fun hasPermissionSilently(): Boolean = runCatching {
        Shizuku.pingBinder() &&
            !Shizuku.isPreV11() &&
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    private fun preferences() = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun loadPermissionRequestAt(): Long = runCatching {
        preferences().getLong(PREF_LAST_PERMISSION_REQUEST_AT, 0L)
    }.getOrDefault(0L)

    private fun persistPermissionRequestAt() {
        runCatching { preferences().edit().putLong(PREF_LAST_PERMISSION_REQUEST_AT, lastPermissionRequestAt).apply() }
    }

    /**
     * Runs a blocking binder call with a deadline.
     *
     * A timed-out call keeps its thread parked inside the binder transaction (that cannot be
     * undone), so the pool is bounded and the user service is reset afterwards: the next call
     * binds a fresh service instead of queueing behind the stuck one.
     */
    private fun <T> callBlocking(what: String, timeoutMs: Long, block: () -> T): T? {
        if (!blockingGate.tryAcquire()) {
            // Every slot is parked in a stuck binder transaction: fail fast instead of queueing
            // another call (and leaving a dead user service bound)
            Timber.w("Shizuku call '$what' skipped: $BLOCKING_CALLS calls are already stuck")
            resetUserService()

            return null
        }

        val future = try {
            blockingCalls.submit(java.util.concurrent.Callable {
                try {
                    block()
                } finally {
                    blockingGate.release()
                }
            })
        } catch (throwable: Throwable) {
            blockingGate.release()

            throw throwable
        }

        return try {
            future.get(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (timeout: java.util.concurrent.TimeoutException) {
            // cancel(true) returns true only when the task never started: its Callable (and
            // therefore its finally block) will never run, so the slot has to be returned here.
            // When it returns false the task is still running and releases the gate itself.
            if (future.cancel(true)) blockingGate.release()

            Timber.w("Shizuku call '$what' timed out after $timeoutMs ms")
            resetUserService()

            null
        } catch (exception: java.util.concurrent.ExecutionException) {
            throw exception.cause ?: exception
        }
    }

    private suspend fun ensurePermission(interactive: Boolean = false): Boolean = permissionMutex.withLock {
        requestPermissionLocked(interactive)
    }

    private suspend fun requestPermissionLocked(interactive: Boolean): Boolean = when {
        runCatching { Shizuku.pingBinder() }.getOrDefault(false).not() -> false

        Shizuku.isPreV11() -> false

        Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED -> true

        // Both branches (rationale shown / "don't ask again") go through the same cooldown.
        // When the user picked "don't ask again", requestPermission never calls back, so every
        // start used to block for PERMISSION_TIMEOUT_MS (30 s) and then report Shizuku as
        // unusable - on every single launch, because this path never recorded the attempt.
        else -> {
            // Wall clock, not elapsedRealtime: the timestamp is persisted, and
            // elapsedRealtime restarts from 0 on reboot, so the saved value was larger than
            // "now" and the negative difference kept the cooldown active for hours. A
            // negative difference (clock moved back) is treated as expired as well.
            val now = System.currentTimeMillis()
            val sinceLast = now - lastPermissionRequestAt

            if (!interactive && sinceLast in 0 until PERMISSION_RETRY_COOLDOWN_MS) {
                false
            } else {
                lastPermissionRequestAt = now
                persistPermissionRequestAt()

                requestPermissionDialog()
            }
        }
    }

    private suspend fun requestPermissionDialog(): Boolean = withTimeoutOrNull(PERMISSION_TIMEOUT_MS) {
            suspendCancellableCoroutine<Boolean> { continuation ->
                val listener = object : Shizuku.OnRequestPermissionResultListener {
                    override fun onRequestPermissionResult(requestCode: Int, grantResult: Int) {
                        if (requestCode != SHIZUKU_PERMISSION_REQUEST_ID) return

                        runCatching { Shizuku.removeRequestPermissionResultListener(this) }

                        if (continuation.isActive) {
                            continuation.resume(grantResult == PackageManager.PERMISSION_GRANTED)
                        }
                    }
                }

                continuation.invokeOnCancellation {
                    runCatching { Shizuku.removeRequestPermissionResultListener(listener) }
                }

                Shizuku.addRequestPermissionResultListener(listener)

                runCatching { Shizuku.requestPermission(SHIZUKU_PERMISSION_REQUEST_ID) }
                    .onFailure {
                        runCatching { Shizuku.removeRequestPermissionResultListener(listener) }

                        if (continuation.isActive) continuation.resume(false)
                    }
            }
    } ?: false

    private suspend fun ensureUserServiceBound(): Boolean = userServiceMutex.withLock {
        // Do NOT probe the cached proxy with `asBinder().isBinderAlive` here. The binder
        // handed out by Shizuku can report false while the user service is perfectly
        // alive, which made every isSupported() drop the proxy, rebind and time out -
        // the Shizuku backend was then shown as "unavailable" despite granted permission.
        // A genuinely dead proxy is already detected by execute()/executeNow(), which
        // call resetUserService() on RemoteException and rebind on the next call.
        if (userService != null) return@withLock true

        withTimeoutOrNull(BIND_TIMEOUT_MS) {
            suspendCancellableCoroutine<Boolean> { continuation ->
                val connection = object : ServiceConnection {
                    override fun onServiceConnected(componentName: ComponentName?, binder: IBinder?) {
                        // pingBinder() throws when Shizuku dies between bind and connect, and
                        // an exception thrown from a binder callback is fatal to the process
                        val bound = runCatching {
                            if (binder == null || !binder.pingBinder()) return@runCatching false

                            userService = IUserService.Stub.asInterface(binder)

                            true
                        }.getOrElse { throwable ->
                            Timber.w(throwable, "Failed to bind the Shizuku user service")
                            false
                        }

                        if (continuation.isActive) continuation.resume(bound)
                    }

                    override fun onServiceDisconnected(componentName: ComponentName?) {
                        userService = null
                    }
                }

                continuation.invokeOnCancellation {
                    runCatching { Shizuku.unbindUserService(userServiceArgs, connection, true) }
                }

                runCatching { Shizuku.bindUserService(userServiceArgs, connection) }
                    .onFailure {
                        if (continuation.isActive) continuation.resume(false)
                    }
            }
        } ?: false
    }

    override suspend fun executeNow(vararg command: String) = withContext(ioDispatcher) {
        val service = userService ?: return@withContext TerminalResult(EXIT_CODE_FAILURE)

        // The binder can die at any moment (Shizuku restarted, user service update, app
        // just granted READ_LOGS and the service is being recreated). An uncaught
        // RemoteException here used to crash the app right after the first
        // Shizuku authorization
        runCatching {
            callBlocking("executeNow", EXECUTE_TIMEOUT_MS) {
                service.executeNow(command.joinToString(COMMAND_SEPARATOR))
            } ?: TerminalResult(EXIT_CODE_FAILURE)
        }.getOrElse { throwable ->
            Timber.w(throwable, "Shizuku user service failed, resetting")
            resetUserService()

            TerminalResult(EXIT_CODE_FAILURE)
        }
    }

    override fun execute(vararg command: String) = runCatching {
        userService?.run {
            val processId = callBlocking("execute", EXECUTE_TIMEOUT_MS) {
                execute(command.joinToString(COMMAND_SEPARATOR))
            } ?: return@run null

            // Every binder call can return null (the :service process restarted, its
            // process table was cleared, ...). Returning on the first null leaked the
            // pipes already created AND left the logcat child running in the service
            // process forever - the 10 s retry kept adding more of them.
            val outputDescriptor = callBlocking("processOutput", DESCRIPTOR_TIMEOUT_MS) {
                processOutput(processId)
            }
            val errorDescriptor = callBlocking("processError", DESCRIPTOR_TIMEOUT_MS) {
                processError(processId)
            }
            val inputDescriptor = callBlocking("processInput", DESCRIPTOR_TIMEOUT_MS) {
                processInput(processId)
            }

            if (outputDescriptor == null || errorDescriptor == null || inputDescriptor == null) {
                listOfNotNull(outputDescriptor, errorDescriptor, inputDescriptor)
                    .forEach { descriptor -> runCatching { descriptor.close() } }
                runCatching { destroyProcess(processId) }

                return@run null
            }

            val output = AutoCloseInputStream(outputDescriptor)
            val error = AutoCloseInputStream(errorDescriptor)
            val input = AutoCloseOutputStream(inputDescriptor)

            TerminalProcess(
                output = output,
                error = error,
                input = input,
            ) {
                runCatching { input.close() }
                runCatching { error.close() }
                runCatching { output.close() }
                runCatching { destroyProcess(processId) }
            }
        }
    }.getOrElse { throwable ->
        Timber.w(throwable, "Shizuku user service failed to start a process, resetting")
        resetUserService()

        null
    }

    private fun resetUserService() {
        userService = null

        runCatching { Shizuku.unbindUserService(userServiceArgs, null, false) }
        runCatching { Shizuku.unbindUserService(userServiceArgs, null, true) }
    }

    override suspend fun exit() {
        try {
            // Catching as binder might not even was received
            runCatching {
                // With true flag it does not remove connection from cache
                Shizuku.unbindUserService(userServiceArgs, null, false)
                Shizuku.unbindUserService(userServiceArgs, null, true)
            }
        } finally {
            // Must be cleared even when unbinding throws: a stale proxy used to stay cached
            // forever and every later isSupported() kept returning true
            userService = null
        }
    }
}
