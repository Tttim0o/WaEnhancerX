package com.waenhancer.calls

import android.content.Context
import com.waenhancer.core.transcription.TranscriptionLog
import com.waenhancer.core.transcription.TranscriptionRequestHandler
import java.io.File

/**
 * Applies the "keep for N days" and "use at most N MB" limits to one target's call recordings.
 * Only touches finished recordings inside the CallRecordings directory. Blocking: call it from
 * a background thread (e.g. [RecordingTranscriber.background]).
 */
object RecordingCleanup {
    const val PREF_KEEP_DAYS = "call_recording_keep_days"
    const val PREF_MAX_MB = "call_recording_max_mb"
    /** A recording finished this recently is never removed (the user may be about to open it). */
    private const val GRACE_MS = 10 * 60 * 1000L
    private const val DAY_MS = 24 * 60 * 60 * 1000L

    @JvmStatic
    fun directory(context: Context): File {
        val base = context.getExternalFilesDir(null) ?: context.filesDir
        return File(base, "CallRecordings")
    }

    /** Returns how many recordings were deleted. */
    @JvmStatic
    fun run(context: Context, target: String?): Int {
        val app = context.applicationContext
        val keepDays = number(TranscriptionRequestHandler.readStringSetting(app, PREF_KEEP_DAYS, "0", target))
        val maxMb = number(TranscriptionRequestHandler.readStringSetting(app, PREF_MAX_MB, "0", target))
        if (keepDays <= 0 && maxMb <= 0) return 0

        val directory = directory(app).absoluteFile
        val store = CallRecordingStore.get(app)
        val now = System.currentTimeMillis()
        // This target's recordings in the directory; the size limit counts only these, so the
        // other WhatsApp's recordings in the same folder never cost this one its own.
        val owned = store.all().filter { record ->
            (target == null || record.targetPackage == target) &&
                directory == File(record.recordingPath).absoluteFile.parentFile
        }
        // Candidates: finished ones, oldest first.
        val candidates = owned.filter { record ->
            record.status == "completed" &&
                now - (record.endedAt ?: record.startedAt) >= GRACE_MS &&
                !RecordingTranscriber.isBusy(record.recordingPath)
        }.sortedBy { it.endedAt ?: it.startedAt }.toMutableList()

        var deleted = 0
        if (keepDays > 0) {
            val cutoff = now - keepDays * DAY_MS
            val iterator = candidates.iterator()
            while (iterator.hasNext()) {
                val record = iterator.next()
                if ((record.endedAt ?: record.startedAt) < cutoff) {
                    iterator.remove()
                    if (delete(store, record)) deleted++
                }
            }
        }
        if (maxMb > 0) {
            val limit = maxMb * 1024L * 1024L
            var total = owned.sumOf { sizeOf(File(it.recordingPath)) }
            for (record in candidates) {
                if (total <= limit) break
                val freed = sizeOf(File(record.recordingPath))
                if (delete(store, record)) {
                    total -= freed
                    deleted++
                }
            }
        }
        if (deleted > 0) TranscriptionLog.add(app, "calls", "Cleanup removed $deleted old call recordings")
        return deleted
    }

    /** Recording plus its metadata sidecar, 0 when the file is gone. */
    private fun sizeOf(file: File): Long =
        (if (file.isFile) file.length() else 0L) + sidecarOf(file).let { if (it.isFile) it.length() else 0L }

    /** False when it was skipped because a transcription started on it meanwhile. */
    private fun delete(store: CallRecordingStore, record: CallRecordingRecord): Boolean {
        if (RecordingTranscriber.isBusy(record.recordingPath)) return false
        val file = File(record.recordingPath)
        file.delete()
        sidecarOf(file).takeIf { it.isFile }?.delete()
        store.deleteByPath(record.recordingPath)
        return true
    }

    /** "WhatsApp_Call_x.m4a" -> "WhatsApp_Call_x.call.json" (also accepts "x.m4a.call.json"). */
    private fun sidecarOf(file: File): File {
        val base = file.name.substringBeforeLast('.', file.name)
        val plain = File(file.parentFile, "$base.call.json")
        return if (plain.isFile) plain else File(file.parentFile, file.name + ".call.json")
    }

    private fun number(value: String?): Long =
        (value?.trim()?.toLongOrNull()?.takeIf { it > 0 } ?: 0L).coerceAtMost(10_000_000L)
}
