package com.f0x1d.logfox.feature.crashes.impl.data

import android.content.Context
import com.f0x1d.logfox.core.di.IODispatcher
import com.f0x1d.logfox.feature.crashes.api.data.CrashesRepository
import com.f0x1d.logfox.feature.crashes.api.data.DisabledAppsRepository
import com.f0x1d.logfox.feature.crashes.api.model.AppCrash
import com.f0x1d.logfox.feature.logging.api.domain.GetLogsSnapshotUseCase
import com.f0x1d.logfox.feature.logging.api.model.LogLine
import com.f0x1d.logfox.feature.preferences.api.data.CrashesSettingsRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import java.io.File
import timber.log.Timber
import javax.inject.Inject

internal class CrashCollectorDataSourceImpl @Inject constructor(
    @ApplicationContext private val context: Context,
    private val notificationsLocalDataSource: CrashesNotificationsLocalDataSource,
    private val crashesRepository: CrashesRepository,
    private val disabledAppsRepository: DisabledAppsRepository,
    private val crashesSettingsRepository: CrashesSettingsRepository,
    private val getLogsSnapshotUseCase: GetLogsSnapshotUseCase,
    @IODispatcher private val ioDispatcher: CoroutineDispatcher,
) : CrashCollectorDataSource {

    /**
     * File name stem for [crash]: timestamp + package.
     *
     * Two crashes of different apps can share the same millisecond (the timestamp comes from the
     * first line of the crash), and the duplicate check only rejects the same package. A
     * timestamp-only name made the second write truncate the first file, so two database rows
     * pointed at one file and deleting either of them removed the other one's stack trace.
     */
    private fun fileKey(crash: AppCrash): String =
        "${crash.dateAndTime}-${Integer.toHexString(crash.packageName.hashCode())}"

    private val logsDir = File(context.filesDir, "crashes").apply {
        if (!exists()) mkdirs()
    }

    override suspend fun collectCrash(
        appCrash: AppCrash,
        logLines: List<LogLine>,
        backfill: Boolean,
        notify: Boolean,
    ) {
        // The crash buffer is shared by every process on the device and a backfilled crash
        // whose header could not be read has no package at all: such rows would only add
        // noise to the crash list, so they are dropped on the backfill path only
        if (backfill && (appCrash.packageName.isBlank() || appCrash.packageName == UNKNOWN_PACKAGE)) {
            return
        }

        // A lookup failure must not make the crash disappear: treat it as "not disabled"
        // and "not a duplicate" and let the insert/notification below decide.
        // CancellationException is NOT a lookup failure: rethrow it so a cancelled collector
        // never proceeds to write files, insert rows or send notifications.
        if (runCatching { disabledAppsRepository.isDisabledFor(appCrash.packageName) }
                .onFailure {
                    rethrowIfCancellation(it)
                    Timber.w(it, "Failed to read disabled apps")
                }
                .getOrDefault(false)) return

        // Avoid duplicates. EXISTS keeps the legacy `log` column (hundreds of KB per row) out
        // of memory - the old version hydrated every matching row only to check for emptiness
        val alreadyStored = runCatching {
            crashesRepository.existsByDateAndTime(
                dateAndTime = appCrash.dateAndTime,
                packageName = appCrash.packageName,
            )
        }.onFailure {
            rethrowIfCancellation(it)
            Timber.w(it, "Failed to check for duplicate crash")
        }.getOrNull()
        if (alreadyStored == true) return

        val crashLog = logLines.joinToString(separator = "\n") { it.originalContent }

        val collecting = runCatching { crashesSettingsRepository.collectingFor(appCrash.crashType.name) }
            .onFailure {
                rethrowIfCancellation(it)
                Timber.w(it, "Failed to read crash collection setting")
            }
            .getOrDefault(true)

        // Only persist the log file when the crash is actually collected. It used to be
        // written unconditionally, so with collection disabled nothing referenced the file
        // and every crash left an orphan in filesDir/crashes that no cleanup ever removed
        val logFile = if (collecting) {
            withContext(ioDispatcher) {
                // A failing disk must not swallow the crash itself: the row (and the
                // notification) is more important than its log attachment
                runCatching {
                    File(logsDir, "${fileKey(appCrash)}-crash.log").apply {
                        writeText(crashLog)
                    }
                }.onFailure {
                    rethrowIfCancellation(it)
                    Timber.w(it, "Failed to write crash log")
                }.getOrNull()
            }
        } else {
            null
        }

        // The crash log above only contains the crash's own lines. The dump keeps the whole
        // buffered logcat context around it (what happened right before the crash), which is
        // what the details screen and the zip export expose as a separate file. A backfilled
        // crash is history: the buffer around it now is not the buffer it crashed in, so a
        // dump would be a misleading file (and a disk-heavy one, one per buffered crash)
        val logDumpFile = if (collecting && !backfill) writeLogDump(fileKey(appCrash)) else null

        val crashWithLog = appCrash.copy(
            logFile = logFile,
            logDumpFile = logDumpFile,
        )

        val finalCrash = if (collecting) {
            // Soft-deleted rows are only removed here; nothing else ever called it, so
            // deleted crashes (and their file paths) accumulated forever
            runCatching { crashesRepository.clearDeletedIfNeeded() }
                .onFailure { rethrowIfCancellation(it) }

            // The user asked to be told about every crash, so a failed insert still notifies
            // (with id == 0 the notification simply has no deep link)
            runCatching { crashWithLog.copy(id = crashesRepository.insert(crashWithLog)) }
                .onFailure {
                    rethrowIfCancellation(it)
                    Timber.e(it, "Failed to store crash ${appCrash.packageName}")

                    // Nothing references the files once the row is not stored: do not leave
                    // orphans behind in filesDir/crashes
                    logFile?.delete()
                    logDumpFile?.delete()
                }
                .getOrElse { crashWithLog }
        } else {
            crashWithLog
        }

        val showingNotifications = runCatching {
            crashesSettingsRepository.showingNotificationsFor(finalCrash.crashType.name)
        }.onFailure {
            rethrowIfCancellation(it)
            Timber.w(it, "Failed to read crash notification setting")
        }.getOrDefault(true)

        // A backfilled crash may be days old: notifying about it on every collection start
        // would be an alarm for something that already happened while nobody was looking.
        // `notify` carries that decision (it defaults to !backfill) and is only true for a
        // history crash the user asked for explicitly, such as a dropbox import
        if (showingNotifications && notify) {
            // Notifications can fail (restricted channel, dead PendingIntent); that must
            // neither propagate into the log pipeline nor stop other pending crashes
            runCatching { notificationsLocalDataSource.sendErrorNotification(finalCrash, crashLog) }
                .onFailure {
                    rethrowIfCancellation(it)
                    Timber.e(it, "Failed to notify crash ${appCrash.packageName}")
                }
        }
    }

    private fun rethrowIfCancellation(throwable: Throwable) {
        if (throwable is CancellationException) throw throwable
    }

    /**
     * Writes the whole buffered logcat to a file next to the crash log. Capped so a long
     * session cannot fill the disk: the dump is a context snapshot, not an archive.
     */
    private suspend fun writeLogDump(key: String): File? = withContext(ioDispatcher) {
        runCatching {
            val lines = getLogsSnapshotUseCase()

            if (lines.isEmpty()) return@runCatching null

            val dumpFile = File(logsDir, "$key-dump.log")
            var writtenChars = 0L
            var writtenLines = 0

            dumpFile.bufferedWriter().use { writer ->
                for (line in lines) {
                    if (writtenChars >= MAX_DUMP_CHARS || writtenLines >= MAX_DUMP_LINES) break

                    writer.write(line.originalContent)
                    writer.newLine()

                    writtenChars += line.originalContent.length + 1
                    writtenLines++
                }
            }

            if (writtenLines == 0) {
                dumpFile.delete()

                null
            } else {
                pruneDumps(dumpFile)

                dumpFile
            }
        }.onFailure {
            rethrowIfCancellation(it)
            Timber.w(it, "Failed to write crash log dump")
        }.getOrNull()
    }

    /**
     * Keeps the dump directory bounded.
     *
     * Each dump can be tens of megabytes and a device that crashes in a loop used to leave
     * every one of them behind, filling the app's data directory. Newest dumps win; the file
     * that was just written is never removed.
     */
    private fun pruneDumps(current: File) {
        runCatching {
            val dumps = logsDir.listFiles { file ->
                file.name.endsWith("-dump.log") || file.name.endsWith("-crash.log")
            }
                ?.sortedByDescending { it.lastModified() }
                ?: return

            var totalBytes = 0L

            dumps.forEachIndexed { index, file ->
                totalBytes += file.length()

                val overCount = index >= MAX_DUMP_FILES
                val overSize = totalBytes > MAX_DUMP_TOTAL_BYTES

                if ((overCount || overSize) && file != current) {
                    runCatching { file.delete() }
                }
            }
        }.onFailure {
            rethrowIfCancellation(it)
            Timber.w(it, "Failed to prune crash dumps")
        }
    }

    private companion object {
        // Dumping a crash used to stop at 50k lines / 16 MB, which truncated long stacktraces
        // on devices that had room for a lot more. Both limits now scale with the heap.
        val MAX_DUMP_LINES: Int = if (Runtime.getRuntime().maxMemory() >= 512L * 1024 * 1024) {
            200_000
        } else {
            100_000
        }
        val MAX_DUMP_CHARS: Long = if (Runtime.getRuntime().maxMemory() >= 512L * 1024 * 1024) {
            64L * 1024 * 1024
        } else {
            32L * 1024 * 1024
        }

        /** Hard cap for the whole dump directory: ~4 dumps on a small-heap device. */
        const val MAX_DUMP_TOTAL_BYTES = 128L * 1024 * 1024
        const val MAX_DUMP_FILES = 20

        /** Package name every extractor falls back to when the header cannot be read. */
        const val UNKNOWN_PACKAGE = "unknown"
    }
}
