package com.waenhancer.calls

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

/**
 * Streams a long call recording as 16 kHz mono 16-bit PCM chunks of about [MAX_CHUNK_SECONDS],
 * cut at a quiet moment, so an hour-long call never sits in memory at once. Also encodes a
 * chunk back into a small upload (AAC-LC in .m4a, WAV as a fallback).
 */
object RecordingChunks {
    const val SAMPLE_RATE = 16_000
    const val MAX_CHUNK_SECONDS = 120
    /** Cut points are looked for in this many seconds before the chunk limit. */
    const val SEARCH_SECONDS = 15
    const val WINDOW_MS = 200
    const val MAX_TOTAL_SECONDS = 4 * 60 * 60
    /** RMS (of 16-bit samples) below which a chunk is treated as silence, about -55 dBFS. */
    const val SILENCE_RMS = 60.0
    private const val TIMEOUT_US = 10_000L
    /** Consecutive empty codec polls (10 ms each) before a stalled codec is given up on. */
    private const val MAX_IDLE_POLLS = 3_000

    /** One piece of the recording; [samples] is owned by the callee only during the callback. */
    class Chunk(val startSample: Long, val samples: ShortArray, val length: Int) {
        val startSeconds: Long get() = startSample / SAMPLE_RATE
    }

    // ---- Pure helpers (unit tested) ----

    /**
     * Index in (from, to] to cut at: the middle of the quietest [windowMs] window inside
     * [from, to). Later windows win ties, so silence keeps chunks long. Ranges shorter than one
     * window return [to].
     */
    @JvmStatic
    fun quietestCut(samples: ShortArray, from: Int, to: Int, sampleRate: Int = SAMPLE_RATE,
                    windowMs: Int = WINDOW_MS): Int {
        val window = maxOf(1, sampleRate * windowMs / 1000)
        val start = maxOf(0, from)
        val end = minOf(to, samples.size)
        if (end - start <= window) return to
        var sum = 0L
        for (i in start until start + window) sum += samples[i].toLong() * samples[i]
        var best = sum
        var bestStart = start
        var i = start + window
        while (i < end) {
            sum += samples[i].toLong() * samples[i] - samples[i - window].toLong() * samples[i - window]
            val windowStart = i - window + 1
            if (sum <= best) {
                best = sum
                bestStart = windowStart
            }
            i++
        }
        return maxOf(start + 1, bestStart + window / 2)
    }

    /** Where to end a full buffer of [length] samples: the quietest moment in its last seconds. */
    @JvmStatic
    fun cutPoint(samples: ShortArray, length: Int, sampleRate: Int = SAMPLE_RATE,
                 searchSeconds: Int = SEARCH_SECONDS, windowMs: Int = WINDOW_MS): Int =
        quietestCut(samples, maxOf(0, length - searchSeconds * sampleRate), length, sampleRate, windowMs)

    @JvmStatic
    fun rms(samples: ShortArray, from: Int, to: Int): Double {
        if (to <= from) return 0.0
        var sum = 0.0
        for (i in from until to) sum += samples[i].toDouble() * samples[i]
        return Math.sqrt(sum / (to - from))
    }

    /** "m:ss", or "h:mm:ss" from one hour on. */
    @JvmStatic
    fun formatTime(totalSeconds: Long): String {
        val s = maxOf(0L, totalSeconds)
        val h = s / 3600
        val m = (s % 3600) / 60
        val sec = s % 60
        return if (h > 0) String.format(Locale.ROOT, "%d:%02d:%02d", h, m, sec)
        else String.format(Locale.ROOT, "%d:%02d", m, sec)
    }

    @JvmStatic
    fun wav(samples: ShortArray, from: Int, to: Int, sampleRate: Int = SAMPLE_RATE): ByteArray {
        val dataBytes = (to - from) * 2
        val buffer = ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put("RIFF".toByteArray(Charsets.US_ASCII)).putInt(36 + dataBytes)
        buffer.put("WAVE".toByteArray(Charsets.US_ASCII))
        buffer.put("fmt ".toByteArray(Charsets.US_ASCII)).putInt(16)
        buffer.putShort(1).putShort(1).putInt(sampleRate).putInt(sampleRate * 2)
        buffer.putShort(2).putShort(16)
        buffer.put("data".toByteArray(Charsets.US_ASCII)).putInt(dataBytes)
        for (i in from until to) buffer.putShort(samples[i])
        return buffer.array()
    }

    // ---- Decoding ----

    /**
     * Decodes [file] and hands over chunks in order. Blocking; the callback may take long
     * (network), the decoder simply waits. Stops after [MAX_TOTAL_SECONDS].
     */
    @JvmStatic
    @Throws(IOException::class)
    fun forEachChunk(file: File, consumer: (Chunk) -> Unit) {
        val capacity = MAX_CHUNK_SECONDS * SAMPLE_RATE
        val maxTotal = MAX_TOTAL_SECONDS.toLong() * SAMPLE_RATE
        val buffer = ShortArray(capacity)
        var filled = 0
        var bufferStart = 0L
        var produced = 0L
        var done = false

        val sink: (Short) -> Unit = sink@{ sample ->
            if (done) return@sink
            buffer[filled++] = sample
            produced++
            if (produced >= maxTotal) done = true
            if (filled == capacity) {
                val cut = cutPoint(buffer, filled)
                consumer(Chunk(bufferStart, buffer, cut))
                System.arraycopy(buffer, cut, buffer, 0, filled - cut)
                filled -= cut
                bufferStart += cut
            }
        }
        decode(file, sink) { done }
        if (filled > 0) consumer(Chunk(bufferStart, buffer, filled))
    }

    private fun decode(file: File, sink: (Short) -> Unit, stop: () -> Boolean) {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(file.absolutePath)
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val candidate = extractor.getTrackFormat(i)
                if (candidate.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) {
                    extractor.selectTrack(i)
                    format = candidate
                    break
                }
            }
            if (format == null) throw IOException("No audio track")
            codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
            codec.configure(format, null, null, 0)
            codec.start()

            var resampler = Resampler(
                if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) format.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 48_000,
                if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 1,
                AudioFormat.ENCODING_PCM_16BIT, sink
            )
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var idle = 0
            while (!stop()) {
                var progressed = false
                if (!inputDone) {
                    val index = codec.dequeueInputBuffer(TIMEOUT_US)
                    if (index >= 0) {
                        progressed = true
                        val input = codec.getInputBuffer(index)
                        val size = if (input == null) -1 else extractor.readSampleData(input, 0)
                        if (size < 0) {
                            codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(index, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val out = codec.dequeueOutputBuffer(info, TIMEOUT_US)
                if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    progressed = true
                    val outFormat = codec.outputFormat
                    val encoding = if (outFormat.containsKey(MediaFormat.KEY_PCM_ENCODING))
                        outFormat.getInteger(MediaFormat.KEY_PCM_ENCODING) else AudioFormat.ENCODING_PCM_16BIT
                    resampler = Resampler(
                        outFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE),
                        outFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT), encoding, sink
                    ).continueFrom(resampler)
                } else if (out >= 0) {
                    progressed = true
                    val output = codec.getOutputBuffer(out)
                    if (output != null && info.size > 0) {
                        output.position(info.offset)
                        output.limit(info.offset + info.size)
                        resampler.feed(output.slice().order(ByteOrder.nativeOrder()), stop)
                    }
                    codec.releaseOutputBuffer(out, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                }
                idle = if (progressed) 0 else idle + 1
                if (idle > MAX_IDLE_POLLS) throw IOException("Decoder stalled")
            }
        } catch (e: IllegalStateException) {
            throw IOException("Could not decode audio", e)
        } catch (e: IllegalArgumentException) {
            throw IOException("Could not decode audio", e)
        } finally {
            codec?.let {
                runCatching { it.stop() }
                runCatching { it.release() }
            }
            extractor.release()
        }
    }

    /** Downmixes any channel count to mono and linearly resamples to 16 kHz, streaming. */
    private class Resampler(sourceRate: Int, channels: Int, private val encoding: Int,
                            private val sink: (Short) -> Unit) {
        private val sourceRate = maxOf(1, sourceRate)
        private val channels = maxOf(1, channels)
        private var nextSourcePosition = 0.0
        private var sourceConsumed = 0L
        private var previous = 0f
        /** Box filter over about one output period, so content above 8 kHz aliases less. */
        private val taps = if (this.sourceRate >= 2 * SAMPLE_RATE) this.sourceRate / SAMPLE_RATE else 1
        private val history = FloatArray(taps)
        private var historyIndex = 0
        private var historySum = 0.0

        fun continueFrom(earlier: Resampler): Resampler {
            previous = earlier.previous
            return this
        }

        fun feed(pcm: ByteBuffer, stop: () -> Boolean) {
            val float = encoding == AudioFormat.ENCODING_PCM_FLOAT
            val frameBytes = channels * if (float) 4 else 2
            val step = sourceRate.toDouble() / SAMPLE_RATE
            while (pcm.remaining() >= frameBytes) {
                var sum = 0f
                for (c in 0 until channels) sum += if (float) pcm.float else pcm.short / 32768f
                val mono = sum / channels
                val current = if (taps == 1) mono else {
                    historySum += mono - history[historyIndex]
                    history[historyIndex] = mono
                    historyIndex = (historyIndex + 1) % taps
                    (historySum / taps).toFloat()
                }
                while (nextSourcePosition <= sourceConsumed) {
                    val fraction = (1.0 - (sourceConsumed - nextSourcePosition)).coerceIn(0.0, 1.0)
                    val value = previous + (current - previous) * fraction.toFloat()
                    sink((value * 32767f).coerceIn(-32768f, 32767f).toInt().toShort())
                    nextSourcePosition += step
                }
                previous = current
                sourceConsumed++
                if (stop()) return
            }
        }
    }

    // ---- Encoding ----

    /**
     * AAC-LC (16 kHz mono, ~32 kbps) in an .m4a container, through a temp file in [cacheDir].
     * Returns null when this device cannot encode it, so the caller can fall back to WAV.
     */
    @JvmStatic
    fun encodeAac(cacheDir: File, samples: ShortArray, from: Int, to: Int): ByteArray? {
        val temp = runCatching { File.createTempFile("call-chunk", ".m4a", cacheDir) }.getOrNull() ?: return null
        var codec: MediaCodec? = null
        var muxer: MediaMuxer? = null
        try {
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, 1).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, 32_000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384)
            }
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            muxer = MediaMuxer(temp.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            var track = -1
            var muxing = false
            var written = 0
            var position = from
            var inputDone = false
            var idle = 0
            val info = MediaCodec.BufferInfo()
            while (true) {
                var progressed = false
                if (!inputDone) {
                    val index = codec.dequeueInputBuffer(TIMEOUT_US)
                    if (index >= 0) {
                        progressed = true
                        val input = codec.getInputBuffer(index) ?: return null
                        input.clear()
                        input.order(ByteOrder.nativeOrder())
                        val count = minOf(to - position, input.remaining() / 2)
                        val timeUs = (position - from).toLong() * 1_000_000L / SAMPLE_RATE
                        if (count <= 0) {
                            codec.queueInputBuffer(index, 0, 0, timeUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            for (i in position until position + count) input.putShort(samples[i])
                            codec.queueInputBuffer(index, 0, count * 2, timeUs, 0)
                            position += count
                        }
                    }
                }
                val out = codec.dequeueOutputBuffer(info, TIMEOUT_US)
                if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    progressed = true
                    if (muxing) return null
                    track = muxer.addTrack(codec.outputFormat)
                    muxer.start()
                    muxing = true
                } else if (out >= 0) {
                    progressed = true
                    val output = codec.getOutputBuffer(out)
                    val config = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                    if (output != null && info.size > 0 && !config) {
                        if (!muxing) return null
                        output.position(info.offset)
                        output.limit(info.offset + info.size)
                        muxer.writeSampleData(track, output, info)
                        written++
                    }
                    codec.releaseOutputBuffer(out, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                }
                idle = if (progressed) 0 else idle + 1
                if (idle > MAX_IDLE_POLLS) return null
            }
            if (!muxing || written == 0) return null
            muxer.stop()
            muxer.release()
            muxer = null
            return temp.readBytes()
        } catch (t: Throwable) {
            return null
        } finally {
            codec?.let {
                runCatching { it.stop() }
                runCatching { it.release() }
            }
            muxer?.let { runCatching { it.release() } }
            temp.delete()
        }
    }
}
