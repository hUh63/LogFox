package com.f0x1d.logfox.feature.filters.presentation.edit

import android.app.ActivityManager
import android.content.Context
import com.f0x1d.logfox.core.di.IODispatcher
import com.f0x1d.logfox.core.tea.EffectHandler
import com.f0x1d.logfox.feature.filters.api.domain.CreateFilterUseCase
import com.f0x1d.logfox.feature.filters.api.domain.ExportFiltersToUriUseCase
import com.f0x1d.logfox.feature.filters.api.domain.GetFilterByIdFlowUseCase
import com.f0x1d.logfox.feature.filters.api.domain.UpdateFilterUseCase
import com.f0x1d.logfox.feature.logging.api.domain.GetLogsSnapshotUseCase
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject

internal class EditFilterEffectHandler @Inject constructor(
    private val getFilterByIdFlowUseCase: GetFilterByIdFlowUseCase,
    private val createFilterUseCase: CreateFilterUseCase,
    private val updateFilterUseCase: UpdateFilterUseCase,
    private val exportFiltersToUriUseCase: ExportFiltersToUriUseCase,
    private val getLogsSnapshotUseCase: GetLogsSnapshotUseCase,
    @ApplicationContext private val context: Context,
    @IODispatcher private val ioDispatcher: CoroutineDispatcher,
) : EffectHandler<EditFilterSideEffect, EditFilterCommand> {

    // Auto-save fires on every keystroke and every effect runs in its own coroutine, so two
    // saves can overlap and an older snapshot can win the race and overwrite newer text.
    // Only the newest snapshot is allowed to be written, and writes are serialized.
    private val saveMutex = Mutex()
    private val saveVersion = AtomicLong(0L)

    // Auto-save used to write on every keystroke: typing 30 characters meant 30 Room
    // UPDATEs and 30 state emissions. Snapshots are coalesced now and only the latest one
    // is written, with an immediate flush when the screen is closed.
    private val pendingSave = AtomicReference<EditFilterSideEffect.SaveFilter?>(null)
    private val debounceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val debounceMutex = Mutex()
    private var debounceJob: Job? = null

    // Two fast "back" taps used to run SaveAndClose twice: the filter was created twice and
    // Close was emitted twice, popping both the editor and the filter list
    private val closeRequested = AtomicBoolean(false)

    override suspend fun handle(
        effect: EditFilterSideEffect,
        onCommand: suspend (EditFilterCommand) -> Unit,
    ) {
        when (effect) {
            is EditFilterSideEffect.LoadFilter -> {
                getFilterByIdFlowUseCase(effect.filterId ?: -1L)
                    .distinctUntilChanged()
                    .take(1)
                    .collect { filter ->
                        if (filter != null) {
                            onCommand(EditFilterCommand.FilterLoaded(filter))
                        }
                    }
            }

            is EditFilterSideEffect.SaveAndClose -> {
                if (!closeRequested.compareAndSet(false, true)) return

                // Write the final snapshot right away, skipping the debounce window
                pendingSave.set(null)

                // A failing write used to leave closeRequested set, so every later back press
                // and every later save was dropped - the screen could only be left by killing
                // the app.
                val saved = try {
                    Result.success(save(effect.save.copy(), isFinal = true))
                } catch (cancellation: kotlinx.coroutines.CancellationException) {
                    // Never swallow cancellation: the caller would report a failed save and
                    // drop the SavedAndClose command instead of unwinding
                    throw cancellation
                } catch (throwable: Throwable) {
                    Result.failure(throwable)
                }

                if (saved.isFailure) {
                    saved.exceptionOrNull()?.printStackTrace()
                    closeRequested.set(false)
                    return
                }

                onCommand(EditFilterCommand.SavedAndClose)
            }

            is EditFilterSideEffect.SaveFilter -> {
                if (closeRequested.get()) return

                pendingSave.set(effect)
                scheduleDebouncedSave()
            }

            is EditFilterSideEffect.ExportFilter -> {
                exportFiltersToUriUseCase(effect.uri, listOfNotNull(effect.filter))
            }

            is EditFilterSideEffect.LoadTagSuggestions -> {
                // The buffer holds up to tens of thousands of lines: counting the tags belongs
                // on the IO thread, never in the reducer (which runs on Main)
                val tags = withContext(ioDispatcher) { topTags() }

                onCommand(EditFilterCommand.TagSuggestionsReady(tags))
            }

            is EditFilterSideEffect.ResolveAppProcess -> {
                // Package manager, ActivityManager, /proc and the log buffer: all of it is a
                // query that can block, so it runs off the main thread and the fields are filled
                // in when it comes back
                val (uid, pid) = withContext(ioDispatcher) {
                    val resolvedUid = resolveAppUid(effect.packageName)

                    resolvedUid to resolveAppPid(effect.packageName, resolvedUid)
                }

                onCommand(
                    EditFilterCommand.AppProcessResolved(
                        packageName = effect.packageName,
                        uid = uid?.toString(),
                        pid = pid?.toString(),
                    ),
                )
            }

            // UI side effects - handled by Fragment
            is EditFilterSideEffect.NavigateToAppPicker -> Unit
            is EditFilterSideEffect.Close -> Unit
        }
    }

    private fun scheduleDebouncedSave() {
        debounceScope.launch {
            debounceMutex.withLock {
                debounceJob?.cancel()

                val job = launch {
                    delay(SAVE_DEBOUNCE_MS)
                    flushPendingSave()
                }

                debounceJob = job
            }
        }
    }

    private suspend fun flushPendingSave() {
        val effect = pendingSave.getAndSet(null) ?: return

        save(effect)
    }

    private suspend fun save(effect: EditFilterSideEffect.SaveFilter, isFinal: Boolean = false) {
        val version = saveVersion.incrementAndGet()

        saveMutex.withLock {
            // A newer snapshot is already queued up, writing this one would only
            // overwrite fresher text with older text
            if (version != saveVersion.get()) return@withLock

            // A debounced flush that grabbed the old snapshot just before "save and close"
            // could otherwise win the version race and overwrite the final text
            if (!isFinal && closeRequested.get()) return@withLock

            if (effect.filter == null) {
                createFilterUseCase(
                    name = effect.name,
                    including = effect.including,
                    enabled = effect.enabled,
                    enabledLogLevels = effect.enabledLogLevels,
                    uid = effect.uid,
                    pid = effect.pid,
                    tid = effect.tid,
                    packageName = effect.packageName,
                    tag = effect.tag,
                    content = effect.content,
                    tagRegex = effect.tagRegex,
                    contentRegex = effect.contentRegex,
                )
            } else {
                updateFilterUseCase(
                    userFilter = effect.filter,
                    name = effect.name,
                    including = effect.including,
                    enabled = effect.enabled,
                    enabledLogLevels = effect.enabledLogLevels,
                    uid = effect.uid,
                    pid = effect.pid,
                    tid = effect.tid,
                    packageName = effect.packageName,
                    tag = effect.tag,
                    content = effect.content,
                    tagRegex = effect.tagRegex,
                    contentRegex = effect.contentRegex,
                )
            }
        }
    }

    /**
     * The most frequent tags of the current log buffer, at most [TAG_SUGGESTIONS_MAX].
     *
     * Callers run this on the IO dispatcher: the buffer is what the log screen renders (tens of
     * thousands of lines) and walking it on the main thread would drop frames. A failure (a
     * closed buffer, a cancelled coroutine) yields no candidates instead of an empty list
     * crash: the field simply shows no drop down.
     */
    private suspend fun topTags(): List<String> = try {
        val counts = HashMap<String, Int>()

        getLogsSnapshotUseCase().forEach { logLine ->
            val tag = logLine.tag

            if (tag.isNotEmpty()) counts[tag] = (counts[tag] ?: 0) + 1
        }

        // Most used first, ties broken alphabetically: the list must not jump around between
        // two openings of the same screen
        counts.entries
            .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            .take(TAG_SUGGESTIONS_MAX)
            .map { it.key }
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (throwable: Throwable) {
        emptyList()
    }

    /**
     * uid of [packageName].
     *
     * Primary source is the package manager: that is the real uid a filter line has to match.
     * The log buffer is the fallback - on most devices its `uid` column is `u0_a123`, which is
     * `userId * 100000 + 10000 + appId`, decoded here instead of giving up on the uid.
     */
    private suspend fun resolveAppUid(packageName: String): Int? {
        val fromPackageManager = runCatching {
            context.packageManager.getApplicationInfo(packageName, 0).uid
        }.getOrNull()

        if (fromPackageManager != null) return fromPackageManager

        val fromLogs = runCatching {
            getLogsSnapshotUseCase().lastOrNull { it.packageName == packageName }?.uid
        }.getOrNull() ?: return null

        fromLogs.toIntOrNull()?.let { return it }

        val match = APP_UID_REGEX.find(fromLogs) ?: return null
        val userId = match.groupValues[1].toIntOrNull() ?: return null
        val appId = match.groupValues[2].toIntOrNull() ?: return null

        return userId * 100_000 + 10_000 + appId
    }

    /**
     * A likely pid of [packageName], with the same three fallbacks the MCP `process_info` tool
     * uses:
     *
     * 1. `ActivityManager.runningAppProcesses` - accurate, but since Android 5.1 it only lists
     *    the caller's own process;
     * 2. the log buffer - a line whose package name resolved to this package carries its pid;
     * 3. `/proc/<pid>/status` - every process whose uid matches [uid].
     *
     * Returns null when nothing matched: the field then keeps whatever the user typed.
     */
    private suspend fun resolveAppPid(packageName: String, uid: Int?): Int? {
        runningProcessId(packageName)?.let { return it }

        val fromLogs = runCatching {
            getLogsSnapshotUseCase()
                .lastOrNull { it.packageName == packageName && it.pid.toIntOrNull() != null }
                ?.pid
                ?.toIntOrNull()
        }.getOrNull()

        if (fromLogs != null) return fromLogs

        if (uid == null) return null

        return procPidForUid(uid)
    }

    private fun runningProcessId(packageName: String): Int? = runCatching {
        val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager

        activityManager?.runningAppProcesses
            ?.firstOrNull { process ->
                process.processName == packageName || process.processName.startsWith("$packageName:")
            }
            ?.pid
    }.getOrNull()

    /** First pid in `/proc` whose `Uid:` is [uid], looking at [MAX_PROC_SCAN] entries at most. */
    private fun procPidForUid(uid: Int): Int? {
        val entries = runCatching { File("/proc").listFiles() }.getOrNull() ?: return null

        var scanned = 0

        for (entry in entries) {
            val pid = entry.name.toIntOrNull() ?: continue

            if (++scanned > MAX_PROC_SCAN) break

            if (runCatching { procStatusUid(pid) }.getOrNull() == uid) return pid
        }

        return null
    }

    /** The `Uid:` value of `/proc/<pid>/status`; read line by line, the first match wins. */
    private fun procStatusUid(pid: Int): Int? {
        val statusFile = File("/proc/$pid/status")

        if (!statusFile.exists()) return null

        statusFile.bufferedReader().use { reader ->
            while (true) {
                val line = reader.readLine() ?: break

                if (line.startsWith("Uid:")) {
                    return line.substringAfter("Uid:")
                        .trim()
                        .split(WHITESPACE)
                        .firstOrNull()
                        ?.toIntOrNull()
                }
            }
        }

        return null
    }

    /**
     * The store is being cleared (the editor screen went away): cancel the debounce scope so a
     * pending delayed save does not keep running and writing to the database afterwards.
     */
    override fun close() {
        debounceJob?.cancel()
        debounceScope.cancel()
    }

    private companion object {
        const val SAVE_DEBOUNCE_MS = 400L

        /** How many tag candidates the tag field offers. */
        const val TAG_SUGGESTIONS_MAX = 32

        /** `/proc` entries examined at most while looking for a uid. */
        const val MAX_PROC_SCAN = 512

        /** `u0_a123`: userId 0, appId 123. */
        val APP_UID_REGEX = Regex("^u(\\d+)_a(\\d+)$")

        val WHITESPACE = Regex("\\s+")
    }
}
