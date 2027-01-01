package com.f0x1d.logfox.feature.recordings.impl.data

import android.content.Context
import com.f0x1d.logfox.core.context.toast
import com.f0x1d.logfox.core.di.IODispatcher
import com.f0x1d.logfox.core.di.MainDispatcher
import com.f0x1d.logfox.feature.database.api.data.LogRecordingDataSource
import com.f0x1d.logfox.feature.datetime.api.DateTimeFormatter
import com.f0x1d.logfox.feature.logging.api.data.LogLineFormatterRepository
import com.f0x1d.logfox.feature.logging.api.data.LoggingRepository
import com.f0x1d.logfox.feature.logging.api.model.LogLine
import com.f0x1d.logfox.feature.preferences.api.data.TerminalSettingsRepository
import com.f0x1d.logfox.feature.recordings.api.data.RecordingsRepository
import com.f0x1d.logfox.feature.recordings.api.model.LogRecording
import com.f0x1d.logfox.feature.recordings.impl.mapper.toDomainModel
import com.f0x1d.logfox.feature.recordings.impl.mapper.toEntity
import com.f0x1d.logfox.feature.strings.Strings
import com.f0x1d.logfox.feature.terminals.api.base.Terminal
import com.f0x1d.logfox.feature.terminals.api.base.TerminalType
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import javax.inject.Inject

internal class RecordingsRepositoryImpl @Inject constructor(
    @ApplicationContext private val context: Context,
    private val logRecordingDataSource: LogRecordingDataSource,
    private val dateTimeFormatter: DateTimeFormatter,
    private val loggingRepository: LoggingRepository,
    private val logLineFormatterRepository: LogLineFormatterRepository,
    private val terminalSettingsRepository: TerminalSettingsRepository,
    private val terminals: Map<TerminalType, @JvmSuppressWildcards Terminal>,
    @IODispatcher private val ioDispatcher: CoroutineDispatcher,
    @MainDispatcher private val mainDispatcher: CoroutineDispatcher,
) : RecordingsRepository {

    private val recordingsDir = File("${context.filesDir.absolutePath}/recordings").apply {
        if (!exists()) mkdirs()
    }

    override suspend fun saveAll(): LogRecording = withContext(ioDispatcher) {
        val recordingTime = System.currentTimeMillis()
        val recordingFile = uniqueRecordingFile(recordingTime)

        var writtenLines = 0

        try {
            FileOutputStream(recordingFile, false).use { out ->
                val batch = mutableListOf<LogLine>()

                loggingRepository
                    .dumpLogs(
                        terminals.getValue(terminalSettingsRepository.selectedTerminalType().value),
                    )
                    .collect { line ->
                        batch += line

                        if (batch.size >= BATCH_SIZE) {
                            // One settings snapshot per batch instead of 9 preference reads per line
                            out.write(
                                (logLineFormatterRepository.formatForExport(batch).joinToString("\n") + "\n")
                                    .encodeToByteArray(),
                            )
                            writtenLines += batch.size
                            batch.clear()
                        }
                    }

                if (batch.isNotEmpty()) {
                    out.write(
                        (logLineFormatterRepository.formatForExport(batch).joinToString("\n") + "\n")
                            .encodeToByteArray(),
                    )
                    writtenLines += batch.size
                }
            }
        } catch (e: IOException) {
            withContext(mainDispatcher) {
                context.toast(Strings.error_saving_logs)
            }
            e.printStackTrace()

            // uniqueRecordingFile() already created the file on disk; throwing without
            // deleting it left a 0-byte orphan that nothing ever cleaned up
            runCatching { recordingFile.delete() }

            // A row pointing at a file that was never written opened an empty recording
            throw e
        } catch (e: TimeoutCancellationException) {
            // A timeout IS a cancellation: swallowing it left a half-written 0-row file and
            // skipped the cleanup below. dumpLogs() ends normally via withTimeoutOrNull.
            if (!currentCoroutineContext().isActive) throw e
        } catch (e: Throwable) {
            // Cancellation (or anything else) in the middle of writing used to leave a file
            // with no database row behind, and nothing ever cleaned those up
            runCatching { recordingFile.delete() }

            throw e
        }

        // An empty buffer wrote a 0-byte "recording" that opened as a blank screen
        if (writtenLines == 0) {
            runCatching { recordingFile.delete() }

            withContext(mainDispatcher) {
                context.toast(Strings.error_saving_logs)
            }

            error("No logs were written to ${recordingFile.name}")
        }

        LogRecording(
            title = "${context.getString(
                Strings.record_file,
            )} ${logRecordingDataSource.count() + 1}",
            dateAndTime = recordingTime,
            file = recordingFile,
        ).let {
            it.copy(id = logRecordingDataSource.insert(it.toEntity()))
        }
    }

    override suspend fun createRecordingFrom(lines: List<LogLine>): Unit = withContext(ioDispatcher) {
        // Nothing selected any more (lines evicted while the user was choosing): an empty
        // "recording" would be inserted and open as a blank screen
        if (lines.isEmpty()) return@withContext

        val recordingTime = System.currentTimeMillis()

        val recordingFile = uniqueRecordingFile(recordingTime)

        try {
            recordingFile.writeText(
                logLineFormatterRepository.formatForExport(lines).joinToString("\n"),
            )
        } catch (e: Throwable) {
            // uniqueRecordingFile() already created the file on disk; a failed write used to
            // leave a 0-byte orphan behind (same leak saveAll() already guarded against)
            runCatching { recordingFile.delete() }
            throw e
        }

        LogRecording(
            title = "${context.getString(
                Strings.record_file,
            )} ${logRecordingDataSource.count() + 1}",
            dateAndTime = recordingTime,
            file = recordingFile,
        ).let { logRecordingDataSource.insert(it.toEntity()) }
    }

    /**
     * The filename comes from the user-configurable date/time format. Without a unique suffix
     * two saves inside the same formatted interval landed in the same file and were appended
     * to each other.
     */
    private fun uniqueRecordingFile(time: Long): File {
        val base = dateTimeFormatter.formatForExport(time)

        for (index in 0 until MAX_NAME_ATTEMPTS) {
            val file = File(
                recordingsDir,
                if (index == 0) "$base.log" else "$base-$index.log",
            )

            // createNewFile is the atomic claim: an exists() check let the recorder and
            // "save logs" pick the same name inside one formatted tick and overwrite
            // each other's content
            val created = try {
                file.createNewFile()
            } catch (e: IOException) {
                // The directory itself is unusable (ENOSPC, revoked storage, …): retrying
                // forever used to pin an IO thread and allocate until OOM
                throw IOException("Cannot create recording file in $recordingsDir", e)
            }

            if (created) return file
        }

        throw IOException("Could not allocate a unique recording file name after $MAX_NAME_ATTEMPTS attempts")
    }

    override suspend fun updateTitle(recordingId: Long, newTitle: String) {
        val recording = getById(recordingId) ?: return
        update(recording.copy(title = newTitle))
    }

    override fun getAllAsFlow(): Flow<List<LogRecording>> = logRecordingDataSource
        .getAllAsFlow()
        .map { list -> list.map { it.toDomainModel() } }
        .distinctUntilChanged()
        .flowOn(ioDispatcher)

    override fun getByIdAsFlow(id: Long): Flow<LogRecording?> = logRecordingDataSource.getByIdAsFlow(id)
        .map { it?.toDomainModel() }
        .flowOn(ioDispatcher)

    override suspend fun getAll(): List<LogRecording> = withContext(ioDispatcher) {
        logRecordingDataSource.getAll().map { it.toDomainModel() }
    }

    override suspend fun getById(id: Long): LogRecording? = withContext(ioDispatcher) {
        logRecordingDataSource.getById(id)?.toDomainModel()
    }

    override suspend fun update(item: LogRecording) = withContext(ioDispatcher) {
        logRecordingDataSource.update(item.toEntity())
    }

    override suspend fun delete(item: LogRecording) {
        withContext(ioDispatcher) {
            // Rows first, files second: deleting the file first left a database row pointing at a
            // log that no longer existed when the DB delete failed (same order as CrashesRepositoryImpl)
            logRecordingDataSource.delete(item.toEntity())
            item.deleteFile()
        }
    }

    override suspend fun clear() {
        withContext(ioDispatcher) {
            val recordings = getAll()

            // Snapshot before deleting the rows, then remove all rows before touching the files
            logRecordingDataSource.deleteAll()
            recordings.forEach { it.deleteFile() }
        }
    }

    private companion object {
        const val BATCH_SIZE = 100

        /** Upper bound for `$base-<index>.log` probing (matches RecordingLocalDataSourceImpl). */
        const val MAX_NAME_ATTEMPTS = 1000
    }
}
