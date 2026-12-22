package com.f0x1d.logfox.crashselfcheck

import com.f0x1d.logfox.feature.crashes.api.domain.ImportDropboxCrashUseCase
import com.f0x1d.logfox.feature.crashes.api.domain.SyncDropboxCrashesUseCase
import com.f0x1d.logfox.feature.crashes.api.model.DropboxImportOutcome
import com.f0x1d.logfox.feature.crashes.api.model.DropboxSyncResult
import com.f0x1d.logfox.feature.crashes.api.model.DropboxSyncSummary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Pulls what the system kept in its dropbox into the crash list.
 *
 * Two steps that must stay separate: [DropboxCrashReader] reads (`dumpsys dropbox` through the
 * selected terminal), this class imports. The split is what lets the crash feature stay
 * terminal-free: importing goes through [ImportDropboxCrashUseCase], which lives in
 * `feature/crashes` and knows nothing about dropbox text.
 *
 * Import is idempotent in two layers: entries that repeat inside one batch are dropped here by
 * [DropboxCrashMapper.dedupeKey], and entries that are already in the database are refused by
 * the crash pipeline's own duplicate check (`existsByDateAndTime`). Running this twice
 * therefore reports the second run as "N duplicates" and adds no second row.
 */
@Singleton
class DropboxCrashImporter @Inject constructor(
    private val dropboxCrashReader: DropboxCrashReader,
    private val importDropboxCrashUseCase: ImportDropboxCrashUseCase,
) : SyncDropboxCrashesUseCase {

    /**
     * Serialises imports. Two taps in a row (or a tap while the settings switch fires its own
     * run) would otherwise both read the same rows and report half of them as duplicates.
     */
    private val mutex = Mutex()

    override suspend fun invoke(): DropboxSyncResult = when (val read = dropboxCrashReader.read()) {
        is DropboxReadResult.Failure -> DropboxSyncResult.Failure(
            message = read.message,
            reason = DropboxCrashMapper.failureReason(read.message),
        )

        is DropboxReadResult.Success -> DropboxSyncResult.Success(
            summary = mutex.withLock { importLocked(read) },
        )
    }

    /**
     * Imports a batch that was already read. Used by the self-check screen, which shows the
     * entries before writing them, so that it does not have to read the dropbox twice.
     */
    suspend fun importEntries(read: DropboxReadResult.Success): DropboxSyncSummary =
        mutex.withLock { importLocked(read) }

    private suspend fun importLocked(read: DropboxReadResult.Success): DropboxSyncSummary {
        var stored = 0
        var duplicates = 0
        var skipped = 0
        var failed = 0

        val seen = HashSet<String>()

        for (entry in read.entries) {
            val crashType = DropboxCrashMapper.crashTypeFor(entry.kind)

            // A tag LogFox has no crash type for is not imported: inventing one would put a
            // crash of an unknown shape in a list that only knows JAVA / JNI / ANR
            if (crashType == null) {
                skipped++
                continue
            }

            val packageName = entry.packageName?.trim().orEmpty()

            if (packageName.isEmpty()) {
                skipped++
                continue
            }

            val dateAndTime = DropboxCrashMapper.timestampToMillis(entry.timestamp)

            if (dateAndTime == null) {
                Timber.w("Dropbox entry with an unusable timestamp: ${entry.kind} ${entry.timestamp}")

                skipped++
                continue
            }

            if (!seen.add(DropboxCrashMapper.dedupeKey(entry))) {
                duplicates++
                continue
            }

            val outcome = try {
                importDropboxCrashUseCase(
                    packageName = packageName,
                    crashType = crashType,
                    dateAndTime = dateAndTime,
                    crashLog = DropboxCrashMapper.crashLogText(entry),
                )
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (throwable: Throwable) {
                // One bad entry must not cost the rest of the batch
                Timber.e(throwable, "Failed to import a dropbox crash of $packageName")

                DropboxImportOutcome.FAILED
            }

            when (outcome) {
                DropboxImportOutcome.STORED -> stored++
                DropboxImportOutcome.DUPLICATE -> duplicates++
                DropboxImportOutcome.SKIPPED -> skipped++
                DropboxImportOutcome.FAILED -> failed++
            }
        }

        return DropboxSyncSummary(
            found = read.entries.size,
            stored = stored,
            duplicates = duplicates,
            skipped = skipped,
            failed = failed,
            failures = read.failures,
            truncated = read.truncated,
        )
    }
}
