package com.f0x1d.logfox.feature.logging.impl.vdisplay

import android.content.Context
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayAction
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayRecordStart
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayRecorder
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayRecording
import dagger.hilt.android.qualifiers.ApplicationContext
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Records steps and keeps them in `files/virtual_display/recordings.json`.
 *
 * Capture is in-memory while recording: every step would otherwise rewrite the file, and a
 * drag-based script is dozens of steps. The file is written once when [stop] is called, through
 * a temporary file and a rename, so a kill in the middle cannot leave a half-written list (the
 * previous recordings stay readable).
 */
@Singleton
internal class VirtualDisplayRecorderImpl @Inject constructor(
    @ApplicationContext private val context: Context,
) : VirtualDisplayRecorder {

    /**
     * Guards the in-memory recording only ([captured], [currentName], [lastStepAt]).
     *
     * It used to guard the file as well: [isRecording] is called from the UI thread, and a
     * write of the whole list (encode + write + rename) held it for milliseconds, so asking
     * "am I recording?" could wait on a disk write.
     */
    private val stateLock = Any()

    /**
     * Guards the file side: the parsed-list cache and every read-modify-write of
     * `recordings.json` ([persist], [delete], [list]).
     *
     * A full read-modify-write must stay serialised or two saves lose one recording, so the
     * whole [persist] body runs under this lock - the point of the split is that it is no
     * longer the lock [isRecording]/[append] need.
     */
    private val ioLock = Any()

    private var captured: MutableList<VirtualDisplayAction>? = null
    private var currentName: String? = null

    /**
     * When the last step was captured (monotonic ms, 0 when nothing was captured yet).
     *
     * The gap between two human steps is the part a replay most needs: tapping "three times"
     * without the pauses lands on a screen that has not updated yet. Gaps are therefore stored
     * as [VirtualDisplayAction.Wait] steps, which [VirtualDisplayRecording.atSpeed] can then
     * stretch or shorten.
     */
    private var lastStepAt = 0L

    private val idCounter = java.util.concurrent.atomic.AtomicLong()

    /** False while a playback runs, so it does not record itself. */
    @Volatile
    private var capturing = true

    /** Depth of active [withoutCapture] scopes (nested/overlapping replays). */
    private val captureSuppressed = java.util.concurrent.atomic.AtomicInteger(0)

    /** Parsed list, read from disk once per process until something is written. */
    @Volatile
    private var cached: List<VirtualDisplayRecording>? = null

    /** Stamp of the file [cached] was read from, so external edits are picked up. */
    @Volatile
    private var cachedStamp: Long = -1L

    /** Set when the last persist() had something to store but the write failed. */
    @Volatile
    private var writeFailed = false

    override val lastWriteFailed: Boolean get() = writeFailed

    private val file: File
        get() = File(context.filesDir, "$DIR_NAME/recordings.json")

    override fun isRecording(): Boolean = synchronized(stateLock) { captured != null }

    override fun recordingName(): String? = synchronized(stateLock) { captured?.let { currentName } }

    override fun start(name: String?): VirtualDisplayRecordStart = synchronized(stateLock) {
        if (captured != null) return VirtualDisplayRecordStart.ALREADY_RECORDING

        // A replay is running and [withoutCapture] disabled capture for it: every step appended
        // from now on is dropped, so starting "successfully" reported a recording that recorded
        // nothing at all. Saying why is the difference between "already recording" and "not now"
        if (captureSuppressed.get() > 0) return VirtualDisplayRecordStart.PLAYBACK_RUNNING

        captured = mutableListOf()
        currentName = name?.takeIf { it.isNotBlank() } ?: defaultName()
        lastStepAt = 0L

        // The flag describes the last save: a failure of a previous recording must not be
        // reported for this one
        writeFailed = false

        VirtualDisplayRecordStart.STARTED
    }

    override fun cancel() = synchronized(stateLock) {
        captured = null
        currentName = null
        lastStepAt = 0L
    }

    override fun stop(): VirtualDisplayRecording? {
        // Reset before anything can fail: [lastWriteFailed] is read right after this call to
        // tell "nothing was captured" from "the file could not be written", and the answer of an
        // earlier session used to be reported for this one
        writeFailed = false

        var buffer: MutableList<VirtualDisplayAction>? = null
        var name = ""

        synchronized(stateLock) {
            buffer = captured ?: return null
            name = currentName ?: defaultName()

            captured = null
            currentName = null
            lastStepAt = 0L
        }

        val actions = buffer?.toList().orEmpty()

        // A recording without steps is a mistap, not a recording
        if (actions.isEmpty()) return null

        return persist(name, actions)
    }

    override fun save(name: String?, actions: List<VirtualDisplayAction>): VirtualDisplayRecording? {
        if (actions.isEmpty()) return null

        return persist(name?.takeIf { it.isNotBlank() } ?: defaultName(), actions.toList())
    }

    /** Builds the recording, keeps the list ordered and bounded, and writes it once. */
    private fun persist(name: String, actions: List<VirtualDisplayAction>): VirtualDisplayRecording? = synchronized(ioLock) {
        val recording = VirtualDisplayRecording(
            // Two saves in the same millisecond used to share an id, which made get() return
            // the wrong one and delete() remove both
            id = System.currentTimeMillis().toString() + "-" + idCounter.incrementAndGet(),
            name = name,
            createdAt = System.currentTimeMillis(),
            actions = actions,
        )

        // Read-modify-write serialised by [ioLock] (the lock every write of this file takes):
        // two concurrent persist() calls used to read the same old list and the later write
        // dropped the earlier recording. If the existing file cannot be read, refuse to overwrite
        // it: treating an unreadable file as an empty list wiped all prior recordings with one
        // save (and cached the empty list so every later save kept them gone).
        val existing = readExistingLocked()
            ?: run {
                writeFailed = true
                return null
            }

        val stored = write(
            (existing + recording)
                .sortedByDescending { it.createdAt }
                .take(MAX_RECORDINGS),
        )

        writeFailed = !stored

        // A failed write must not report a recording that is not on disk (it would vanish on
        // the next process start)
        return if (stored) recording else null
    }

    override fun append(action: VirtualDisplayAction) {
        synchronized(stateLock) {
            if (!capturing) return

            val buffer = captured ?: return
            val now = SystemClock.uptimeMillis()

            // Only a real pause is stored: steps that come back-to-back (a script, a fling's
            // single swipe) must not grow a wall of 1 ms waits
            if (lastStepAt != 0L) {
                val gap = now - lastStepAt

                // Clamped to the longest pause the executor will honour: a phone left alone
                // for ten minutes between two taps used to store a 600 000 ms wait that the
                // replay silently shortened anyway
                if (gap >= MIN_STEP_GAP_MS) buffer.add(VirtualDisplayAction.Wait(gap.coerceAtMost(MAX_GAP_MS)))
            }

            buffer.add(action)
            lastStepAt = now
        }
    }

    override suspend fun <T> withoutCapture(block: suspend () -> T): T {
        // Counter instead of a saved boolean: two overlapping replays (a background playback
        // plus a manual one) restored capturing when the first finished while the other was
        // still injecting steps into the step recording
        // Under stateLock, together with append(): the check-then-act on the counter used to be
        // visible to append() before `capturing` was flipped, so the first replay step could
        // still be recorded as a user action
        synchronized(stateLock) {
            if (captureSuppressed.incrementAndGet() == 1) capturing = false
        }

        return try {
            block()
        } finally {
            // Decrement and restore in ONE lock block: the check `decrementAndGet() == 0` used
            // to happen outside the lock, so a replay starting right after it could already
            // have incremented the counter (capturing = false) when this block restored
            // capturing = true - and its injected steps were recorded as user actions
            synchronized(stateLock) {
                if (captureSuppressed.decrementAndGet() == 0) {
                    capturing = true
                    // The time spent replaying is not a pause the user made: without this reset
                    // the first step after a replay stored a bogus 30 s Wait, because append()
                    // returns early while capturing is false and lastStepAt stayed behind
                    lastStepAt = 0L
                }
            }
        }
    }

    override fun list(): List<VirtualDisplayRecording> = synchronized(ioLock) { listLocked() }

    /** Caller must hold [ioLock] (it may read `recordings.json`). */
    private fun listLocked(): List<VirtualDisplayRecording> = readExistingLocked() ?: emptyList()

    /**
     * Returns the authoritative list of stored recordings, or null when the file exists but
     * could not be read/parsed. Caller must hold [ioLock].
     *
     * Only a missing file and a well-formed (including empty) array are authoritative answers.
     * A transient read failure or a corrupt/truncated file must never be cached as "no
     * recordings" and must never be the base of a read-modify-write.
     */
    private fun readExistingLocked(): List<VirtualDisplayRecording>? {
        val stamp = file.lastModified()

        cached?.let { if (cachedStamp == stamp) return it }

        val parsed = read() ?: return null

        // Only cache when the file was not replaced while read() was decoding it: stamping
        // the old parsed content with the NEW file's mtime made `cachedStamp == stamp` hit
        // forever, so external writes stayed invisible until this process wrote the file.
        val after = file.lastModified()
        if (after == stamp) {
            cached = parsed
            cachedStamp = after
        }

        return parsed
    }

    override fun get(id: String): VirtualDisplayRecording? =
        list().firstOrNull { recording -> recording.id == id }

    override fun delete(id: String): Boolean = synchronized(ioLock) {
        val existing = readExistingLocked()
            ?: run {
                // Cannot confirm what is on disk: never overwrite the file from a guess
                writeFailed = true
                return false
            }
        val remaining = existing.filterNot { it.id == id }

        if (remaining.size == existing.size) {
            // Nothing to write: an earlier write failure is not this call's answer
            writeFailed = false

            return false
        }

        val stored = write(remaining)

        // A failed write left the recording on disk: saying "no such recording" (what the MCP
        // tool did with a bare false) hid a storage error
        writeFailed = !stored

        stored
    }

    // A fresh formatter per call: SimpleDateFormat is not thread-safe and this is called from
    // the UI (dialog) as well as from MCP tool threads (record_stop / record_save)
    private fun defaultName(): String = NAME_FORMAT.get()!!.format(Date())

    /** Null means "could not confirm the contents", never "empty". Caller holds [ioLock]. */
    private fun read(): List<VirtualDisplayRecording>? = runCatching {
        val source = file

        // A `.tmp` left behind by a write that was interrupted (process killed mid-write) is
        // never read and used to stay in the app's files forever: drop it here, under the same
        // [ioLock] the writes take so it can never be the temporary of a write in progress
        runCatching { File(source.parentFile, "${source.name}.tmp").takeIf { it.exists() }?.delete() }

        // A missing file is the one authoritative empty answer.
        if (!source.isFile) return@runCatching emptyList()

        val text = source.readText()
        if (text.isBlank()) {
            Timber.w("Virtual display recordings file is empty/truncated: %s", source.absolutePath)
            return@runCatching null
        }

        val root = JSONObject(text)
        val array = root.optJSONArray(KEY_RECORDINGS)
            ?: run {
                Timber.w("Virtual display recordings file has no recordings array: %s", source.absolutePath)
                return@runCatching null
            }

        (0 until array.length()).mapNotNull { index -> parseRecording(array.optJSONObject(index)) }
    }.getOrElse { throwable ->
        Timber.w(throwable, "Reading virtual display recordings failed")

        null
    }

    private fun parseRecording(json: JSONObject?): VirtualDisplayRecording? {
        if (json == null) return null

        val actionsJson = json.optJSONArray(KEY_ACTIONS) ?: return null
        val actions = (0 until actionsJson.length())
            .mapNotNull { index -> parseAction(actionsJson.optJSONObject(index)) }

        return VirtualDisplayRecording(
            id = json.optString(KEY_ID).takeIf { it.isNotEmpty() } ?: return null,
            name = json.optString(KEY_NAME),
            createdAt = json.optLong(KEY_CREATED_AT),
            actions = actions,
        )
    }

    private fun parseAction(json: JSONObject?): VirtualDisplayAction? {
        if (json == null) return null

        val type = json.optString("t")

        return when (type) {
            "tap" -> VirtualDisplayAction.Tap(json.optInt("x"), json.optInt("y"))

            "swipe" -> VirtualDisplayAction.Swipe(
                fromX = json.optInt("fx"),
                fromY = json.optInt("fy"),
                toX = json.optInt("tx"),
                toY = json.optInt("ty"),
                durationMs = json.optInt("d", 200),
            )

            "key" -> json.optString("k")
                .let(VirtualDisplayAction::Key)
                .normalized()
                .takeIf { it.isNotEmpty() }
                ?.let(VirtualDisplayAction::Key)

            "text" -> json.optString("v").let(VirtualDisplayAction::Text)

            "start" -> json.optString("c").takeIf { it.isNotEmpty() }?.let(VirtualDisplayAction::Start)

            "wait" -> VirtualDisplayAction.Wait(json.optLong("ms"))

            else -> null
        }
    }

    private fun encodeRecording(recording: VirtualDisplayRecording): JSONObject = JSONObject().apply {
        put(KEY_ID, recording.id)
        put(KEY_NAME, recording.name)
        put(KEY_CREATED_AT, recording.createdAt)
        put(
            KEY_ACTIONS,
            JSONArray().apply { recording.actions.forEach { action -> put(encodeAction(action)) } },
        )
    }

    private fun encodeAction(action: VirtualDisplayAction): JSONObject = JSONObject().apply {
        when (action) {
            is VirtualDisplayAction.Tap -> {
                put("t", "tap")
                put("x", action.x)
                put("y", action.y)
            }

            is VirtualDisplayAction.Swipe -> {
                put("t", "swipe")
                put("fx", action.fromX)
                put("fy", action.fromY)
                put("tx", action.toX)
                put("ty", action.toY)
                put("d", action.durationMs)
            }

            is VirtualDisplayAction.Key -> {
                put("t", "key")
                put("k", action.key)
            }

            is VirtualDisplayAction.Text -> {
                put("t", "text")
                put("v", action.text)
            }

            is VirtualDisplayAction.Start -> {
                put("t", "start")
                put("c", action.component)
            }

            is VirtualDisplayAction.Wait -> {
                put("t", "wait")
                put("ms", action.millis)
            }
        }
    }

    private fun write(recordings: List<VirtualDisplayRecording>): Boolean = runCatching {
        val target = file
        target.parentFile?.mkdirs()

        val text = JSONObject().apply {
            put(
                KEY_RECORDINGS,
                JSONArray().apply { recordings.forEach { recording -> put(encodeRecording(recording)) } },
            )
        }.toString()

        val temporary = File(target.parentFile, "${target.name}.tmp")
        try {
            writeDurably(temporary, text)

            // renameTo() refuses to replace an existing file on some file systems. The old
            // fallback deleted the target first (losing the file if rename then failed), and
            // writing straight over it truncated the original if the write failed. Back up the
            // existing file before the fallback write and restore it on any failure.
            if (!temporary.renameTo(target)) {
                val backup = File(target.parentFile, "${target.name}.bak")
                val backedUp = target.exists() &&
                    runCatching {
                        target.copyTo(backup, overwrite = true)
                        true
                    }.getOrDefault(false)

                try {
                    writeDurably(target, text)
                    runCatching { temporary.delete() }
                    if (backedUp) runCatching { backup.delete() }
                } catch (error: Throwable) {
                    if (backedUp) {
                        runCatching {
                            backup.copyTo(target, overwrite = true)
                            backup.delete()
                        }
                    }
                    throw error
                }
            }

            // The rename is only durable once the directory entry is on the disk too
            syncDirectory(target.parentFile)
        } catch (throwable: Throwable) {
            // A failed write used to leave recordings.json.tmp behind, once per attempt
            runCatching { temporary.delete() }

            throw throwable
        }

        cached = recordings
        cachedStamp = file.lastModified()
        true
    }.onFailure { throwable ->
        Timber.w(throwable, "Writing virtual display recordings failed")
    }.getOrDefault(false)

    /**
     * Writes [text] to [target] and fsyncs it.
     *
     * The file is written through a buffer (one `write` syscall, not one per 8 KB chunk) and the
     * descriptor is synced before returning: without the fsync the rename below could publish
     * the name while the data blocks were still only in the page cache, and a power cut left an
     * empty `recordings.json` - every step recording gone.
     */
    private fun writeDurably(target: File, text: String) {
        FileOutputStream(target).use { stream ->
            val buffered = BufferedOutputStream(stream, WRITE_BUFFER_BYTES)

            buffered.write(text.toByteArray(Charsets.UTF_8))
            buffered.flush()

            stream.fd.sync()
        }
    }

    /** fsync of the containing directory, so a rename/creation survives a power cut. */
    private fun syncDirectory(directory: File?) {
        if (directory == null) return

        runCatching {
            val fd = Os.open(directory.absolutePath, OsConstants.O_RDONLY, 0)

            try {
                Os.fsync(fd)
            } finally {
                Os.close(fd)
            }
        }.onFailure { throwable ->
            // Not fatal (some file systems refuse to open a directory) and not worth a crash
            Timber.w(throwable, "Syncing %s failed", directory.absolutePath)
        }
    }

    private companion object {
        /** Thread-local: SimpleDateFormat is expensive to build and not thread-safe. */
        val NAME_FORMAT: ThreadLocal<SimpleDateFormat> = ThreadLocal.withInitial {
            SimpleDateFormat(NAME_FORMAT_PATTERN, Locale.getDefault())
        }

        const val DIR_NAME = "virtual_display"
        const val KEY_RECORDINGS = "recordings"
        const val KEY_ID = "id"
        const val KEY_NAME = "name"
        const val KEY_CREATED_AT = "createdAt"
        const val KEY_ACTIONS = "actions"

        /**
         * Storage bound, not a feature limit: a step is a few dozen bytes and the list is
         * rewritten on every stop. Old recordings are the ones nobody replays.
         */
        const val MAX_RECORDINGS = 100

        /** Gaps shorter than this are input jitter, not intent. */
        const val MIN_STEP_GAP_MS = 80L

        /**
         * Longest pause stored for a gap. Mirrors the executor's wait cap
         * (`VirtualDisplayUseCaseImpl.MAX_WAIT_MS`): storing more than can be replayed would
         * only make the recording look longer than its replay.
         */
        const val MAX_GAP_MS = 30_000L

        const val NAME_FORMAT_PATTERN = "MM-dd HH:mm:ss"

        /**
         * Buffer of the write in [writeDurably]. The list is rewritten as a whole on every stop
         * and drag recordings reach a few dozen KB: one buffered write instead of one syscall
         * per 8 KB chunk.
         */
        const val WRITE_BUFFER_BYTES = 32 * 1024
    }
}
