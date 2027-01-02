package com.f0x1d.logfox.feature.terminals.impl

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import androidx.core.content.pm.PackageInfoCompat
import android.os.DeadObjectException
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.ParcelFileDescriptor.AutoCloseInputStream
import android.os.ParcelFileDescriptor.AutoCloseOutputStream
import android.os.RemoteException
import com.f0x1d.logfox.core.di.IODispatcher
import com.f0x1d.logfox.feature.strings.Strings
import com.f0x1d.logfox.feature.terminals.api.base.Terminal
import com.f0x1d.logfox.feature.terminals.api.base.TerminalType
import com.f0x1d.logfox.feature.terminals.api.model.TerminalProcess
import com.f0x1d.logfox.feature.terminals.api.model.TerminalResult
import com.f0x1d.logfox.feature.terminals.presentation.IUserService
import com.f0x1d.logfox.feature.terminals.presentation.service.UserService
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku
import timber.log.Timber
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.Semaphore
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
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
         * The user service splits a single command string back into arguments, so arguments
         * are joined with a unit separator to preserve boundaries (spaces inside arguments).
         */
        const val COMMAND_SEPARATOR = "\u001F"

        // Shizuku callbacks are not guaranteed to arrive (dialog dismissed, Shizuku
        // killed, device profile where the user service can't be started).
        private const val PERMISSION_TIMEOUT_MS = 30_000L
        private const val BIND_TIMEOUT_MS = 5_000L

        /** Short RPC: starting a child process and returning its id does not wait for exit. */
        private const val EXECUTE_TIMEOUT_MS = 5_000L

        /** Handing out pipe descriptors is a local lookup, so keep it short. */
        private const val DESCRIPTOR_TIMEOUT_MS = 3_000L

        /**
         * Server budget for [IUserService.executeNow] is 60 s of execution plus 2 x 5 s serial
         * pipe-drain windows (70 s). The client must outlive that budget plus margin, otherwise
         * every normal command taking 6..60 s was cut off at 5 s and reported as a failure.
         */
        private const val EXECUTE_NOW_TIMEOUT_MS = 75_000L

        /** Upper bound on one non-suspend execute() call including a possible rebind. */
        private const val EXECUTE_OVERALL_TIMEOUT_MS = 30_000L

        private const val USER_SERVICE_LOCK_POLL_MS = 20L

        private const val PREFS_NAME = "shizuku_terminal"
        private const val PREF_LAST_PERMISSION_REQUEST_AT = "last_permission_request_at"

        private const val EXIT_CODE_FAILURE = 3

        private const val PERMISSION_RETRY_COOLDOWN_MS = 5 * 60 * 1000L

        /** Threads (and concurrently parked binder calls) allowed at once. */
        private const val BLOCKING_CALLS = 4

        /** Bounded waiting room for submitted binder tasks; excess submissions fail fast. */
        private const val BLOCKING_QUEUE_CAPACITY = BLOCKING_CALLS * 2
    }

    override val type = TerminalType.Shizuku
    override val title = R.string.shizuku

    /**
     * Mutual exclusion shared by [ensureUserServiceBound], [resetUserService] and [exit].
     *
     * A [Semaphore] is used on purpose: resetUserService is non-suspend and cannot call `withLock`
     * on a coroutine Mutex, while ensureUserServiceBound suspends across threads. Semaphore
     * permits may be released on a different thread than the one that acquired them, so both
     * suspend (tryAcquire + delay) and non-suspend (acquire) callers share one lock safely.
     * ServiceConnection callbacks never touch this gate, so holding it while awaiting
     * onServiceConnected cannot deadlock.
     */
    private val userServiceMutex = Semaphore(1, true)

    /** Guards only short in-memory state transitions (never held across suspension or IPC). */
    private val serviceStateLock = Any()

    private class ConnectionState {
        @Volatile
        var cancelled = false

        /** Proxy published by this connection instance; accessed under [serviceStateLock]. */
        var service: IUserService? = null
    }

    private val permissionMutex = Mutex()

    private var lastPermissionRequestAt = loadPermissionRequestAt()

    /**
     * Binder calls here are blocking and cannot be interrupted. Runs on a bounded pool with
     * a bounded queue and a deadline: a timed-out task is cancelled and removed from the queue
     * so tasks cannot pile up without limit, and its permit is released exactly once via CAS.
     */
    private val blockingCalls: ThreadPoolExecutor = ThreadPoolExecutor(
        BLOCKING_CALLS,
        BLOCKING_CALLS,
        0L,
        TimeUnit.MILLISECONDS,
        ArrayBlockingQueue<Runnable>(BLOCKING_QUEUE_CAPACITY),
        ThreadFactory { runnable -> Thread(runnable, "shizuku-call").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy(),
    )

    private val blockingGate = Semaphore(BLOCKING_CALLS)

    @Volatile
    private var userService: IUserService? = null

    private var activeConnectionState: ConnectionState? = null

    private val userServiceArgs by lazy {
        Shizuku.UserServiceArgs(ComponentName(context, UserService::class.java))
            .daemon(false)
            .processNameSuffix("service")
            .debuggable(BuildConfig.DEBUG)
            .version(
                context.run {
                    // `versionCode` is deprecated since API 28: the compat helper reads
                    // `longVersionCode` there and falls back on older devices
                    PackageInfoCompat.getLongVersionCode(packageManager.getPackageInfo(packageName, 0)).toInt()
                },
            )
            .tag(context.getString(Strings.app_name))
    }

    override suspend fun isSupported(): Boolean {
        if (!hasPermissionSilently()) return false

        return runCatching { ensureUserServiceBound() }.getOrDefault(false)
    }

    /**
     * Permission check only (a fast binder call): the survival-sink probe uses this so that
     * binding the user service - which can take a moment on a cold start - never delays the
     * live log collection. The user service is still bound on demand by [executeNow].
     */
    override suspend fun isAvailableWithoutAsking(): Boolean = hasPermissionSilently()

    override suspend fun ensureAccess(): Boolean {
        // try/catch and not runCatching: the permission dialog suspends for up to 30s, and a
        // scope cancelled meanwhile (view destroyed, screen rotated) used to be reported as
        // "false", so the caller showed "backend unavailable" for a screen that was already gone
        val hasPermission = try {
            ensurePermission(interactive = true)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            false
        }

        if (hasPermission.not()) return false

        return try {
            ensureUserServiceBound()
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            false
        }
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
     * Never resets the user service on failure or timeout: a busy pool or one slow command is
     * not a dead service. Permit release is guarded by a shared [AtomicBoolean] because
     * `Future.cancel(true)` interrupts a running Callable rather than preventing its `finally`
     * from running - releasing in both places used to inflate the semaphore permits.
     */
    private fun <T> callBlocking(what: String, timeoutMs: Long, block: () -> T): T? {
        if (!blockingGate.tryAcquire()) {
            Timber.w("Shizuku call '$what' skipped: $BLOCKING_CALLS calls are already in flight")
            return null
        }

        val released = AtomicBoolean(false)
        val releaseOnce = {
            if (released.compareAndSet(false, true)) blockingGate.release()
        }

        // FutureTask implements Runnable, so it can be removed from the pool queue directly
        // on timeout/interrupt without any unchecked cast.
        val future = FutureTask(
            Callable {
                try {
                    block()
                } finally {
                    releaseOnce()
                }
            },
        )

        try {
            blockingCalls.execute(future)
        } catch (throwable: Throwable) {
            // Queue full or executor shutting down: the Callable will never run.
            releaseOnce()
            Timber.w(throwable, "Shizuku call '$what' could not be scheduled")
            return null
        }

        return try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (timeout: TimeoutException) {
            future.cancel(true)
            blockingCalls.remove(future)
            blockingCalls.purge()
            releaseOnce()

            Timber.w("Shizuku call '$what' timed out after $timeoutMs ms")
            null
        } catch (interrupted: InterruptedException) {
            future.cancel(true)
            blockingCalls.remove(future)
            blockingCalls.purge()
            releaseOnce()
            Thread.currentThread().interrupt()

            Timber.w("Shizuku call '$what' interrupted")
            null
        } catch (exception: ExecutionException) {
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

        else -> {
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

    private suspend fun <T> withUserServiceLock(block: suspend () -> T): T {
        while (!userServiceMutex.tryAcquire()) {
            currentCoroutineContext().ensureActive()
            delay(USER_SERVICE_LOCK_POLL_MS)
        }

        return try {
            block()
        } finally {
            userServiceMutex.release()
        }
    }

    private fun <T> withUserServiceLockBlocking(block: () -> T): T {
        var interrupted = false
        while (true) {
            try {
                userServiceMutex.acquire()
                break
            } catch (e: InterruptedException) {
                interrupted = true
            }
        }

        try {
            return block()
        } finally {
            userServiceMutex.release()
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    private suspend fun ensureUserServiceBound(): Boolean = withContext(ioDispatcher) {
        withUserServiceLock {
            ensureUserServiceBoundLocked()
        }
    }

    private suspend fun ensureUserServiceBoundLocked(): Boolean {
        // Do NOT probe the cached proxy with `asBinder().isBinderAlive` on idle checks: Shizuku's
        // binder can report false while the service is alive. Dead binders are handled on calls.
        if (userService != null) return true

        val bound = withTimeoutOrNull(BIND_TIMEOUT_MS) {
            suspendCancellableCoroutine<Boolean> { continuation ->
                val state = ConnectionState()
                val connection = object : ServiceConnection {
                    override fun onServiceConnected(componentName: ComponentName?, binder: IBinder?) {
                        val proxy = runCatching {
                            if (state.cancelled || binder == null || !binder.pingBinder()) {
                                return@runCatching null
                            }

                            IUserService.Stub.asInterface(binder)
                        }.getOrElse { throwable ->
                            Timber.w(throwable, "Failed to bind the Shizuku user service")
                            null
                        }

                        val accepted = proxy != null && synchronized(serviceStateLock) {
                            if (state.cancelled) {
                                false
                            } else {
                                activeConnectionState = state
                                state.service = proxy
                                userService = proxy
                                true
                            }
                        }

                        if (continuation.isActive) continuation.resume(accepted)
                    }

                    override fun onServiceDisconnected(componentName: ComponentName?) {
                        synchronized(serviceStateLock) {
                            // Only clear the proxy that THIS connection instance published:
                            // an old connection's callback must not wipe a newer binding.
                            if (activeConnectionState === state &&
                                (state.service == null || userService === state.service)
                            ) {
                                userService = null
                                activeConnectionState = null
                            }
                        }

                        if (!state.cancelled && continuation.isActive) continuation.resume(false)
                    }
                }

                synchronized(serviceStateLock) {
                    activeConnectionState = state
                }

                continuation.invokeOnCancellation {
                    state.cancelled = true
                    synchronized(serviceStateLock) {
                        if (activeConnectionState === state) {
                            if (userService === state.service) userService = null
                            activeConnectionState = null
                        }
                    }
                    // Never unbind(remove = true) or run blocking IPC in a cancellation callback.
                }

                runCatching { Shizuku.bindUserService(userServiceArgs, connection) }
                    .onFailure {
                        state.cancelled = true
                        synchronized(serviceStateLock) {
                            if (activeConnectionState === state) {
                                if (userService === state.service) userService = null
                                activeConnectionState = null
                            }
                        }
                        if (continuation.isActive) continuation.resume(false)
                    }
            }
        } ?: false

        if (!bound) {
            // Cleanup runs outside the cancellation callback (we are on ioDispatcher here).
            // remove = false only detaches this client's registration, never kills :service.
            runCatching { Shizuku.unbindUserService(userServiceArgs, null, false) }
        }

        return bound
    }

    override suspend fun executeNow(vararg command: String): TerminalResult = withContext(ioDispatcher) {
        if (userService == null && !ensureUserServiceBound()) {
            return@withContext TerminalResult(
                exitCode = EXIT_CODE_FAILURE,
                errorOutput = "Shizuku user service is not connected",
            )
        }

        val service = userService ?: return@withContext TerminalResult(EXIT_CODE_FAILURE)

        runCatching {
            callBlocking("executeNow", EXECUTE_NOW_TIMEOUT_MS) {
                service.executeNow(command.joinToString(COMMAND_SEPARATOR))
            } ?: TerminalResult(
                exitCode = EXIT_CODE_FAILURE,
                errorOutput = "Command timed out or Shizuku calls are busy",
            )
        }.getOrElse { throwable ->
            if (throwable is CancellationException) throw throwable

            if (isBinderConnectionError(throwable, service)) {
                Timber.w(throwable, "Shizuku binder connection is dead, resetting connection")
                resetUserService()
            } else {
                Timber.w(throwable, "Shizuku executeNow failed")
            }

            TerminalResult(EXIT_CODE_FAILURE, errorOutput = throwable.message.orEmpty())
        }
    }

    override fun execute(vararg command: String): TerminalProcess? = runCatching {
        // Non-suspend API: run blocking binder RPCs and any coroutine rebind on IO with a
        // bounded overall budget (each individual RPC is also bounded by callBlocking).
        runBlocking(ioDispatcher) {
            withTimeoutOrNull(EXECUTE_OVERALL_TIMEOUT_MS) {
                executeProcess(command)
            }
        }
    }.getOrElse { throwable ->
        if (throwable is CancellationException) throw throwable

        Timber.w(throwable, "Shizuku user service failed to start a process")
        null
    }

    private suspend fun executeProcess(command: Array<out String>): TerminalProcess? {
        if (userService == null && !ensureUserServiceBound()) return null

        val service = userService ?: return null

        val processId = try {
            callBlocking("execute", EXECUTE_TIMEOUT_MS) {
                service.execute(command.joinToString(COMMAND_SEPARATOR))
            }
        } catch (throwable: Throwable) {
            if (throwable is CancellationException) throw throwable
            if (isBinderConnectionError(throwable, service)) {
                Timber.w(throwable, "Shizuku binder died in execute, resetting connection")
                resetUserService()
            } else {
                Timber.w(throwable, "Shizuku execute command failed")
            }
            return null
        }

        if (processId == null) {
            // Busy pool / rejected / RPC timeout is not a binder connection failure.
            return null
        }

        var outputDescriptor: ParcelFileDescriptor? = null
        var errorDescriptor: ParcelFileDescriptor? = null
        var inputDescriptor: ParcelFileDescriptor? = null

        try {
            outputDescriptor = callBlocking("processOutput", DESCRIPTOR_TIMEOUT_MS) {
                service.processOutput(processId)
            }
            errorDescriptor = callBlocking("processError", DESCRIPTOR_TIMEOUT_MS) {
                service.processError(processId)
            }
            inputDescriptor = callBlocking("processInput", DESCRIPTOR_TIMEOUT_MS) {
                service.processInput(processId)
            }

            val outPfd = outputDescriptor
            val errPfd = errorDescriptor
            val inPfd = inputDescriptor

            if (outPfd == null || errPfd == null || inPfd == null) {
                closeDescriptors(outputDescriptor, errorDescriptor, inputDescriptor)
                runCatching { service.destroyProcess(processId) }
                return null
            }

            val output = AutoCloseInputStream(outPfd)
            val error = AutoCloseInputStream(errPfd)
            val input = AutoCloseOutputStream(inPfd)

            return TerminalProcess(
                output = output,
                error = error,
                input = input,
            ) {
                runCatching { input.close() }
                runCatching { error.close() }
                runCatching { output.close() }
                runCatching { service.destroyProcess(processId) }
            }
        } catch (throwable: Throwable) {
            closeDescriptors(outputDescriptor, errorDescriptor, inputDescriptor)
            runCatching { service.destroyProcess(processId) }

            if (throwable is CancellationException) throw throwable
            if (isBinderConnectionError(throwable, service)) {
                Timber.w(throwable, "Shizuku binder died getting process pipes, resetting connection")
                resetUserService()
            } else {
                Timber.w(throwable, "Shizuku process pipe RPC failed")
            }

            return null
        }
    }

    private fun closeDescriptors(vararg descriptors: ParcelFileDescriptor?) {
        descriptors.filterNotNull().forEach { descriptor ->
            runCatching { descriptor.close() }
        }
    }

    private fun isBinderConnectionError(throwable: Throwable, service: IUserService?): Boolean {
        // Shizuku rethrows some RemoteExceptions wrapped in RuntimeException: walk cause chain.
        var cause: Throwable? = throwable
        while (cause != null) {
            if (cause is DeadObjectException) return true
            cause = cause.cause
        }

        val binderAlive = runCatching { service?.asBinder()?.isBinderAlive }.getOrNull()
        if (binderAlive == false) return true

        if (throwable is RemoteException &&
            !runCatching { Shizuku.pingBinder() }.getOrDefault(true)
        ) {
            return true
        }

        return false
    }

    /**
     * Drops the cached proxy and detaches our registration, WITHOUT killing the shared
     * `:service` process (`remove = false`). Only called for real binder connection errors.
     * Shares `userServiceMutex` with ensureUserServiceBound via [withUserServiceLockBlocking].
     */
    private fun resetUserService() {
        withUserServiceLockBlocking {
            val shouldUnbind = synchronized(serviceStateLock) {
                val hadBinding = userService != null || activeConnectionState != null
                activeConnectionState?.cancelled = true
                userService = null
                activeConnectionState = null
                hadBinding
            }

            if (shouldUnbind) {
                runCatching { Shizuku.unbindUserService(userServiceArgs, null, false) }
            }
        }
    }

    override suspend fun exit() {
        withContext(ioDispatcher) {
            withUserServiceLock {
                try {
                    runCatching {
                        Shizuku.unbindUserService(userServiceArgs, null, false)
                        Shizuku.unbindUserService(userServiceArgs, null, true)
                    }
                } finally {
                    synchronized(serviceStateLock) {
                        activeConnectionState?.cancelled = true
                        userService = null
                        activeConnectionState = null
                    }
                }
            }
        }
    }
}
