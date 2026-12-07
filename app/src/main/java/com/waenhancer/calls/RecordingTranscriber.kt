package com.waenhancer.calls

import android.content.Context
import com.waenhancer.core.transcription.TranscriptionClient
import com.waenhancer.core.transcription.TranscriptionLog
import com.waenhancer.core.transcription.TranscriptionRequestHandler
import java.io.File
import java.io.IOException
import java.util.Collections
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Turns finished call recordings into text in the WAEX app process, one recording at a time.
 * The state lives in [CallRecordingStore] (table call_transcripts), so a killed process picks
 * the work up again through [resumePending]. Logs metadata only, never text or numbers.
 */
object RecordingTranscriber {
    const val STATUS_QUEUED = "queued"
    const val STATUS_WORKING = "working"
    const val STATUS_DONE = "done"
    const val STATUS_EMPTY = "empty"
    const val STATUS_FAILED = "failed"

    /** Long-running transcription jobs. */
    private val worker: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "waex-call-transcriber").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }
    }

    /** Short bookkeeping (store updates, cleanup) that must not wait behind a long transcription. */
    private val maintenance: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "waex-call-maintenance").apply { isDaemon = true }
    }

    /** Paths queued or being transcribed in this process. */
    private val active: MutableSet<String> = Collections.synchronizedSet(HashSet())
    @Volatile private var resumed = false

    /** After this many failed chunks in a row (with none transcribed yet) the job stops. */
    private const val GIVE_UP_AFTER = 2
    /** A run of failures this long stops the job even after earlier chunks worked. */
    private const val GIVE_UP_IN_A_ROW = 5

    /**
     * Kept in the error column of a "working" row that was resumed after the process died. If
     * the process dies on it again (e.g. this recording crashes the decoder) it is not retried.
     */
    private const val RESUMED_MARK = "resumed"

    private class Abort(message: String) : RuntimeException(message)

    /** Runs [task] on a background thread meant for quick bookkeeping (never on the binder thread). */
    @JvmStatic
    fun background(task: Runnable) {
        maintenance.execute {
            try {
                task.run()
            } catch (t: Throwable) {
                // Bookkeeping must never crash the app process.
            }
        }
    }

    /** True while [path] is queued or being transcribed in this process. */
    @JvmStatic
    fun isBusy(path: String): Boolean = active.contains(path)

    /**
     * Queues [recordingPath] for transcription with the settings of [target]. Returns false only
     * when the queue could not be written; a recording already queued here is left alone.
     */
    @JvmStatic
    fun enqueue(context: Context, recordingPath: String, target: String?): Boolean =
        enqueue(context, recordingPath, target, false)

    private fun enqueue(context: Context, recordingPath: String, target: String?, resumedRun: Boolean): Boolean {
        val app = context.applicationContext
        if (!active.add(recordingPath)) return true
        return try {
            CallRecordingStore.get(app).setTranscript(recordingPath, STATUS_QUEUED, null, null)
            worker.execute { run(app, recordingPath, target, resumedRun) }
            true
        } catch (t: Throwable) {
            active.remove(recordingPath)
            false
        }
    }

    /** Re-queues rows a killed process left queued or working. Cheap: does the scan once per process. */
    @JvmStatic
    fun resumePending(context: Context) {
        if (resumed) return
        resumed = true
        val app = context.applicationContext
        background(Runnable {
            val store = CallRecordingStore.get(app)
            val pending = store.transcripts().filter {
                (it.value.status == STATUS_QUEUED || it.value.status == STATUS_WORKING) && !active.contains(it.key)
            }
            if (pending.isEmpty()) return@Runnable
            val records = store.all().associateBy { it.recordingPath }
            var resumedCount = 0
            for ((path, transcript) in pending) {
                if (!File(path).isFile) {
                    // The recording is gone; drop its row instead of keeping a failure for it.
                    store.deleteTranscript(path)
                    continue
                }
                val interrupted = transcript.status == STATUS_WORKING
                if (interrupted && transcript.error == RESUMED_MARK) {
                    store.updateTranscript(path, STATUS_FAILED, null, "Transcription was interrupted twice")
                    continue
                }
                // Recordings found in older folders have no metadata row; they use the default target.
                val target = records[path]?.let { targetOf(it) }
                if (enqueue(app, path, target, interrupted)) resumedCount++
            }
            TranscriptionLog.add(app, "calls", "Resumed $resumedCount pending call transcripts")
        })
    }

    /** The WhatsApp package a recording belongs to, or null when unknown. */
    @JvmStatic
    fun targetOf(record: CallRecordingRecord): String? =
        record.targetPackage.takeIf { it == "com.whatsapp" || it == "com.whatsapp.w4b" }

    private fun run(app: Context, path: String, target: String?, resumedRun: Boolean) {
        val store = CallRecordingStore.get(app)
        val file = File(path)
        val started = System.currentTimeMillis()
        try {
            if (!file.isFile) {
                store.deleteTranscript(path)
                return
            }
            // No row: the recording was deleted after it was queued.
            if (!store.updateTranscript(path, STATUS_WORKING, null, if (resumedRun) RESUMED_MARK else null)) return
            val job = Job(app, target, file)
            job.execute()
            if (!file.exists()) {
                // Deleted while we worked: do not leave a transcript behind.
                store.deleteByPath(path)
                return
            }
            val result = job.result()
            if (!store.updateTranscript(path, result.status, result.text, result.error)) return
            TranscriptionLog.add(app, "calls", "Call transcript ${result.status}: ${job.chunks} chunks " +
                    "(${job.silent} silent, ${job.failed} failed), ${job.audioSeconds} s of audio, " +
                    "${result.text?.length ?: 0} characters, ${System.currentTimeMillis() - started} ms")
        } catch (t: Throwable) {
            runCatching { store.updateTranscript(path, STATUS_FAILED, null, "Transcription failed") }
            TranscriptionLog.add(app, "calls", "Call transcript failed: ${t.javaClass.name}")
        } finally {
            active.remove(path)
        }
    }

    private class Outcome(val status: String, val text: String?, val error: String?)

    /** One recording's transcription; not thread safe, runs on [worker]. */
    private class Job(private val app: Context, private val target: String?, private val file: File) {
        private val local = TranscriptionRequestHandler.usesLocalProvider(app, target)
        private var aacWorks = !local // the on-device model reads WAV without any re-encoding
        private val parts = ArrayList<String>()
        private var spoken = 0
        var chunks = 0
        var silent = 0
        var failed = 0
        var audioSeconds = 0L
        private var inARow = 0
        private var firstError: String? = null
        private var tailNote: String? = null

        fun execute() {
            try {
                RecordingChunks.forEachChunk(file) { chunk -> onChunk(chunk) }
            } catch (e: Abort) {
                tailNote = e.message
            } catch (e: IOException) {
                if (chunks == 0) firstError = "Could not read the recording"
                else tailNote = "(the rest of the recording could not be read)"
            }
        }

        private fun onChunk(chunk: RecordingChunks.Chunk) {
            if (!file.exists()) throw Abort("(stopped: the recording was deleted)")
            chunks++
            audioSeconds = (chunk.startSample + chunk.length) / RecordingChunks.SAMPLE_RATE
            val stamp = RecordingChunks.formatTime(chunk.startSeconds)
            if (RecordingChunks.rms(chunk.samples, 0, chunk.length) < RecordingChunks.SILENCE_RMS) {
                silent++
                return
            }
            try {
                val text = transcribe(chunk.samples, 0, chunk.length)
                inARow = 0
                spoken++
                if (text.isNotBlank()) parts += "[$stamp] ${text.trim()}"
            } catch (e: Abort) {
                throw e
            } catch (e: Exception) {
                failed++
                inARow++
                val message = if (e is TranscriptionClient.TranscriptionException)
                    e.message ?: "Transcription failed" else TranscriptionRequestHandler.networkError(e)
                if (firstError == null) firstError = message
                parts += "(part at $stamp could not be transcribed)"
                if ((spoken == 0 && inARow >= GIVE_UP_AFTER) || inARow >= GIVE_UP_IN_A_ROW) {
                    throw Abort("(stopped after $stamp: $message)")
                }
            }
        }

        /** Encodes [from, to) and transcribes it, halving pieces that are too big to upload. */
        private fun transcribe(samples: ShortArray, from: Int, to: Int): String {
            val aac = if (aacWorks) RecordingChunks.encodeAac(app.cacheDir, samples, from, to) else null
            if (aac == null) aacWorks = false
            val audio: ByteArray = aac ?: RecordingChunks.wav(samples, from, to)
            val name = if (aac != null) "call-part.m4a" else "call-part.wav"
            if (!local && audio.size > TranscriptionClient.MAX_AUDIO_BYTES && to - from > 2 * RecordingChunks.SAMPLE_RATE) {
                val span = to - from
                val mid = RecordingChunks.quietestCut(samples, from + span / 3, from + 2 * span / 3)
                val first = transcribe(samples, from, mid)
                val second = transcribe(samples, mid, to)
                return listOf(first, second).filter { it.isNotBlank() }.joinToString(" ")
            }
            return TranscriptionRequestHandler.transcribeInApp(app, audio, name, target).trim()
        }

        fun result(): Outcome {
            val error = firstError
            val hasText = parts.any { it.startsWith("[") }
            if (!hasText) {
                if (error != null) return Outcome(STATUS_FAILED, null, error)
                return Outcome(STATUS_EMPTY, null, null)
            }
            val all = ArrayList(parts)
            tailNote?.let { all += it }
            return Outcome(STATUS_DONE, all.joinToString("\n\n"), null)
        }
    }
}
