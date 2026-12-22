package com.f0x1d.logfox.feature.crashes.impl.domain

import com.f0x1d.logfox.feature.crashes.api.data.CrashesRepository
import com.f0x1d.logfox.feature.crashes.api.data.DisabledAppsRepository
import com.f0x1d.logfox.feature.crashes.api.domain.ImportDropboxCrashUseCase
import com.f0x1d.logfox.feature.crashes.api.model.AppCrash
import com.f0x1d.logfox.feature.crashes.api.model.CrashType
import com.f0x1d.logfox.feature.crashes.api.model.DropboxImportOutcome
import com.f0x1d.logfox.feature.crashes.impl.data.AppInfoDataSource
import com.f0x1d.logfox.feature.crashes.impl.data.CrashCollectorDataSource
import com.f0x1d.logfox.feature.logging.api.model.LogLevel
import com.f0x1d.logfox.feature.logging.api.model.LogLine
import com.f0x1d.logfox.feature.preferences.api.data.CrashesSettingsRepository
import kotlinx.coroutines.CancellationException
import timber.log.Timber
import javax.inject.Inject

/**
 * Imports one crash that LogFox did not see live (the system dropbox kept it).
 *
 * Everything goes through [CrashCollectorDataSource.collectCrash], i.e. the same insert, the
 * same `filesDir/crashes` log file, the same duplicate check, the same notification as a crash
 * detected from logcat. The only difference is the pair of flags it is called with:
 * `backfill = true` (this is history: no logcat dump is written next to it) and `notify = true`
 * (the user asked for these crashes a second ago, so they get the normal notification).
 *
 * The counters returned here describe what *actually* happened, which is why the row is looked
 * up again after the insert instead of trusting that it worked: `collectCrash` swallows write
 * failures by design (it must not break the log pipeline), so "no exception" is not proof.
 */
internal class ImportDropboxCrashUseCaseImpl @Inject constructor(
    private val crashCollectorDataSource: CrashCollectorDataSource,
    private val crashesRepository: CrashesRepository,
    private val disabledAppsRepository: DisabledAppsRepository,
    private val crashesSettingsRepository: CrashesSettingsRepository,
    private val appInfoDataSource: AppInfoDataSource,
) : ImportDropboxCrashUseCase {

    override suspend fun invoke(
        packageName: String,
        crashType: CrashType,
        dateAndTime: Long,
        crashLog: String,
    ): DropboxImportOutcome {
        val appPackageName = packageName.trim()

        // The dropbox entry of a crash of a system component has no package, and a row
        // without one is only noise in the crash list (it cannot even be blacklisted)
        if (appPackageName.isEmpty() || appPackageName == UNKNOWN_PACKAGE) {
            return DropboxImportOutcome.SKIPPED
        }

        // A header without a usable timestamp cannot be deduplicated: importing it would add
        // the same crash again on every run
        if (dateAndTime <= 0L) return DropboxImportOutcome.SKIPPED

        val alreadyStored = runCatching {
            crashesRepository.existsByDateAndTime(
                dateAndTime = dateAndTime,
                packageName = appPackageName,
            )
        }.onFailure { Timber.w(it, "Failed to check for a duplicate dropbox crash") }.getOrNull()

        if (alreadyStored == true) return DropboxImportOutcome.DUPLICATE

        // Collection settings are per crash type: with Java crashes switched off the user does
        // not want the dropbox's Java crashes either
        val collecting = runCatching {
            crashesSettingsRepository.collectingFor(crashType.name)
        }.onFailure { Timber.w(it, "Failed to read crash collection setting") }.getOrDefault(true)

        if (!collecting) return DropboxImportOutcome.SKIPPED

        val disabled = runCatching { disabledAppsRepository.isDisabledFor(appPackageName) }
            .onFailure { Timber.w(it, "Failed to read disabled apps") }
            .getOrDefault(false)

        if (disabled) return DropboxImportOutcome.SKIPPED

        val appCrash = AppCrash(
            appName = runCatching { appInfoDataSource.getAppName(appPackageName) }.getOrNull(),
            packageName = appPackageName,
            crashType = crashType,
            dateAndTime = dateAndTime,
        )

        val written = try {
            crashCollectorDataSource.collectCrash(
                appCrash = appCrash,
                logLines = toLogLines(crashLog, appPackageName, dateAndTime),
                backfill = true,
                notify = true,
            )

            true
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (throwable: Throwable) {
            Timber.e(throwable, "Failed to store a dropbox crash of $appPackageName")

            false
        }

        if (!written) return DropboxImportOutcome.FAILED

        val nowStored = runCatching {
            crashesRepository.existsByDateAndTime(
                dateAndTime = dateAndTime,
                packageName = appPackageName,
            )
        }.onFailure { Timber.w(it, "Failed to verify an imported dropbox crash") }.getOrNull()

        return if (nowStored == true) {
            DropboxImportOutcome.STORED
        } else {
            DropboxImportOutcome.FAILED
        }
    }

    /**
     * Wraps the dropbox crash text into pseudo log lines.
     *
     * `collectCrash` only ever looks at `originalContent` (the crash log file is that text
     * joined with newlines), so the other fields are filled for the sake of a complete object:
     * the tag says where the text came from. Nothing parses the file back as logcat, so the
     * lines do not have to look like a real logcat line.
     */
    private fun toLogLines(crashLog: String, packageName: String, dateAndTime: Long): List<LogLine> {
        val text = crashLog.trim()

        if (text.isEmpty()) return emptyList()

        return text.lineSequence().mapIndexed { index, line ->
            LogLine(
                id = index.toLong(),
                dateAndTime = dateAndTime,
                uid = "",
                pid = "",
                tid = "",
                packageName = packageName,
                level = LogLevel.ERROR,
                tag = DROPBOX_LOG_TAG,
                content = line,
                originalContent = line,
            )
        }.toList()
    }

    private companion object {
        /** Package name the logcat extractors fall back to when the header cannot be read. */
        const val UNKNOWN_PACKAGE = "unknown"

        const val DROPBOX_LOG_TAG = "dropbox"
    }
}
