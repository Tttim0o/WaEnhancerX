package com.waenhancer.xposed.features.media

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.waenhancer.app.R
import com.waenhancer.utils.UiText
import com.waenhancer.xposed.core.BaseFeature
import com.waenhancer.xposed.core.devkit.DexSearchEngine
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import org.luckypray.dexkit.query.FindClass
import org.luckypray.dexkit.query.enums.StringMatchType
import org.luckypray.dexkit.query.matchers.ClassMatcher
import java.io.File
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Sends audio files picked in WhatsApp (mp3, wav, m4a, ...) as voice notes, with the waveform
 * and the blue microphone, instead of as an audio file (issue #232).
 *
 * WhatsApp's media sender takes the media type (2 = audio) and an "origin" number right after
 * it: 0 is a plain audio file, 1 a recorded voice note. Setting 1 makes it a voice note. Voice
 * notes have to be Opus in Ogg or the receiver cannot play them, so the file is first converted
 * with Android's own Opus encoder (Android 10 and newer); when that is not possible the file is
 * sent unchanged as a normal audio file. The method is found the way WaEnhancer finds it: the
 * call from MessageReplyActivity.onActivityResult that takes a List, an int and a Uri.
 */
class AudioAsVoiceHook(context: Context, classLoader: ClassLoader, prefs: SharedPreferences) :
    BaseFeature(context, classLoader, prefs) {

    override val name: String get() = "Audio as voice note"
    override val category: String get() = "Media"

    override fun hook() {
        if (!isEnabled(PREF, false)) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            XposedBridge.log("$TAG needs Android 10 for the Opus encoder")
            return
        }
        val sender = findSender() ?: run {
            XposedBridge.log("$TAG media sender not found on this WhatsApp version")
            return
        }
        XposedBridge.hookMethod(sender, object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                try {
                    if (!isEnabled(PREF, false)) return
                    rewrite(param.args)
                } catch (t: Throwable) {
                    XposedBridge.log("$TAG left as audio: ${t.javaClass.simpleName}")
                }
            }
        })
        XposedBridge.log("$TAG ready (${sender.declaringClass.name}.${sender.name})")
    }

    private fun findSender(): Method? = DexSearchEngine.getInstance().findMethodWithCache(
        context, classLoader, "waex_audio_as_voice_sender"
    ) { bridge, loader ->
        val activity = bridge.findClass(FindClass.create().matcher(
            ClassMatcher.create().className("MessageReplyActivity", StringMatchType.EndsWith)
        )).firstOrNull()?.getInstance(loader) ?: return@findMethodWithCache null
        val onResult = activity.declaredMethods.firstOrNull {
            it.name == "onActivityResult" && it.parameterTypes.contentEquals(
                arrayOf(Integer.TYPE, Integer.TYPE, Intent::class.java))
        } ?: return@findMethodWithCache null
        val data = bridge.getMethodData(onResult) ?: return@findMethodWithCache null
        data.invokes.asSequence().filter { it.isMethod }
            .mapNotNull { runCatching { it.getMethodInstance(loader) }.getOrNull() }
            .firstOrNull { m ->
                val p = m.parameterTypes.toList()
                List::class.java in p && Integer.TYPE in p && Uri::class.java in p
            }
    }

    private fun rewrite(args: Array<Any?>) {
        // The first two whole numbers are the media type and the origin.
        val ints = args.indices.filter { args[it] is Int }
        if (ints.size < 2) return
        val typeAt = ints[0]
        val originAt = ints[1]
        if (args[typeAt] != AUDIO || args[originAt] == VOICE) return
        val holder = args.firstOrNull { it != null && fileField(it.javaClass) != null } ?: return
        val field = fileField(holder.javaClass) ?: return
        val source = field.get(holder) as? File ?: return
        if (!source.isFile || source.length() > MAX_INPUT_BYTES) return
        toast(UiText.get(R.string.waex_ui_audio_as_voice_converting, "Converting to a voice note…"))
        val converted = OpusVoice.convert(source, File(source.parentFile, source.nameWithoutExtension + "_voice.opus"))
            ?: run {
                toast(UiText.get(R.string.waex_ui_audio_as_voice_failed, "Could not convert, sending as an audio file"))
                return
            }
        field.set(holder, converted)
        args[originAt] = VOICE
    }

    private fun fileField(type: Class<*>): Field? {
        var c: Class<*>? = type
        while (c != null && c != Any::class.java) {
            c.declaredFields.firstOrNull { it.type == File::class.java && !Modifier.isStatic(it.modifiers) }
                ?.let { it.isAccessible = true; return it }
            c = c.superclass
        }
        return null
    }

    private fun toast(text: String) {
        Handler(Looper.getMainLooper()).post {
            try { Toast.makeText(context, text, Toast.LENGTH_SHORT).show() } catch (_: Throwable) {}
        }
    }

    /** Any audio Android can decode, to mono 48 kHz Opus in Ogg: what WhatsApp records itself. */
    internal object OpusVoice {
        private const val RATE = 48000
        private const val BIT_RATE = 32000
        private const val TIMEOUT_US = 10_000L

        fun convert(input: File, output: File): File? {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
            val extractor = MediaExtractor()
            var decoder: MediaCodec? = null
            var encoder: MediaCodec? = null
            var muxer: MediaMuxer? = null
            var ok = false
            try {
                extractor.setDataSource(input.absolutePath)
                val trackIndex = (0 until extractor.trackCount).firstOrNull {
                    extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
                } ?: return null
                extractor.selectTrack(trackIndex)
                val inFormat = extractor.getTrackFormat(trackIndex)
                decoder = MediaCodec.createDecoderByType(inFormat.getString(MediaFormat.KEY_MIME)!!)
                decoder.configure(inFormat, null, null, 0)
                decoder.start()

                val outFormat = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, RATE, 1)
                outFormat.setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE)
                outFormat.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 64 * 1024)
                encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
                encoder.configure(outFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                encoder.start()
                output.delete()
                muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_OGG)

                var srcRate = inFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                var srcChannels = inFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                var floatPcm = false
                val resampler = Resampler()
                val pending = ShortQueue()
                var inputDone = false
                var decodeDone = false
                var samplesQueued = 0L
                var endQueued = false
                var track = -1
                var muxing = false
                var written = 0L
                val info = MediaCodec.BufferInfo()
                val encInfo = MediaCodec.BufferInfo()

                while (true) {
                    if (!inputDone) {
                        val i = decoder.dequeueInputBuffer(TIMEOUT_US)
                        if (i >= 0) {
                            val buf = decoder.getInputBuffer(i)!!
                            val n = extractor.readSampleData(buf, 0)
                            if (n < 0) {
                                decoder.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                decoder.queueInputBuffer(i, 0, n, extractor.sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }
                    if (!decodeDone) {
                        val o = decoder.dequeueOutputBuffer(info, TIMEOUT_US)
                        if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                            val f = decoder.outputFormat
                            srcRate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            srcChannels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                            floatPcm = f.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                                f.getInteger(MediaFormat.KEY_PCM_ENCODING) == android.media.AudioFormat.ENCODING_PCM_FLOAT
                        } else if (o >= 0) {
                            val buf = decoder.getOutputBuffer(o)
                            if (buf != null && info.size > 0) {
                                buf.position(info.offset); buf.limit(info.offset + info.size)
                                val mono = toMono(buf.order(ByteOrder.LITTLE_ENDIAN), srcChannels, floatPcm)
                                pending.add(resampler.run(mono, srcRate, RATE))
                            }
                            decoder.releaseOutputBuffer(o, false)
                            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) decodeDone = true
                        }
                    }
                    // Feed the encoder what has been decoded so far.
                    while (pending.size > 0 || (decodeDone && !endQueued)) {
                        val i = encoder.dequeueInputBuffer(TIMEOUT_US)
                        if (i < 0) break
                        val buf = encoder.getInputBuffer(i)!!.order(ByteOrder.LITTLE_ENDIAN)
                        buf.clear()
                        val n = minOf(pending.size, buf.remaining() / 2, RATE / 50 * 4)
                        for (k in 0 until n) buf.putShort(pending.poll())
                        val pts = samplesQueued * 1_000_000L / RATE
                        samplesQueued += n
                        if (n == 0 && decodeDone) {
                            encoder.queueInputBuffer(i, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            endQueued = true
                        } else {
                            encoder.queueInputBuffer(i, 0, n * 2, pts, 0)
                        }
                    }
                    // Collect encoded packets.
                    var encoderEnded = false
                    while (true) {
                        val o = encoder.dequeueOutputBuffer(encInfo, if (endQueued) TIMEOUT_US else 0)
                        if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                            if (!muxing) {
                                track = muxer.addTrack(encoder.outputFormat)
                                muxer.start()
                                muxing = true
                            }
                        } else if (o >= 0) {
                            val buf = encoder.getOutputBuffer(o)
                            val config = encInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                            if (buf != null && muxing && !config && encInfo.size > 0) {
                                buf.position(encInfo.offset); buf.limit(encInfo.offset + encInfo.size)
                                muxer.writeSampleData(track, buf, encInfo)
                                written++
                            }
                            encoder.releaseOutputBuffer(o, false)
                            if (encInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) { encoderEnded = true; break }
                        } else {
                            break
                        }
                    }
                    if (encoderEnded) break
                }
                if (muxing && written > 0) {
                    muxer.stop()
                    ok = true
                }
            } catch (t: Throwable) {
                XposedBridge.log("$TAG conversion failed: ${t.javaClass.simpleName}")
            } finally {
                runCatching { decoder?.stop(); decoder?.release() }
                runCatching { encoder?.stop(); encoder?.release() }
                runCatching { muxer?.release() }
                runCatching { extractor.release() }
            }
            if (!ok || !output.isFile || output.length() == 0L) {
                output.delete()
                return null
            }
            return output
        }

        private fun toMono(buf: ByteBuffer, channels: Int, float: Boolean): ShortArray {
            val ch = maxOf(1, channels)
            if (float) {
                val frames = buf.remaining() / 4 / ch
                return ShortArray(frames) {
                    var sum = 0f
                    repeat(ch) { sum += buf.getFloat() }
                    (sum / ch * 32767f).toInt().coerceIn(-32768, 32767).toShort()
                }
            }
            val frames = buf.remaining() / 2 / ch
            return ShortArray(frames) {
                var sum = 0
                repeat(ch) { sum += buf.getShort() }
                (sum / ch).toShort()
            }
        }

        /** Linear resampling that carries its position across chunks, so nothing drifts. */
        private class Resampler {
            private var pos = 0.0
            private var last: Short = 0
            fun run(input: ShortArray, from: Int, to: Int): ShortArray {
                if (input.isEmpty()) return input
                if (from == to) return input
                val step = from.toDouble() / to
                val out = ArrayList<Short>(((input.size + 1) / step).toInt() + 2)
                // pos is measured with -1 meaning the last sample of the previous chunk.
                while (pos < input.size - 1) {
                    val j = Math.floor(pos).toInt()
                    val f = pos - j
                    val a = if (j < 0) last.toInt() else input[j].toInt()
                    val b = input[j + 1].toInt()
                    out.add(Math.round(a + (b - a) * f).toInt().coerceIn(-32768, 32767).toShort())
                    pos += step
                }
                pos -= input.size
                last = input[input.size - 1]
                return out.toShortArray()
            }
        }

        private class ShortQueue {
            private var data = ShortArray(RATE)
            private var start = 0
            var size = 0
                private set

            fun add(samples: ShortArray) {
                if (size + samples.size > data.size) {
                    val grown = ShortArray(maxOf(data.size * 2, size + samples.size))
                    for (i in 0 until size) grown[i] = data[(start + i) % data.size]
                    data = grown
                    start = 0
                }
                for (s in samples) {
                    data[(start + size) % data.size] = s
                    size++
                }
            }

            fun poll(): Short {
                val v = data[start]
                start = (start + 1) % data.size
                size--
                return v
            }
        }
    }

    companion object {
        private const val TAG = "[WAEX][AudioAsVoice]"
        const val PREF = "audio_as_voice"
        private const val AUDIO = 2
        private const val VOICE = 1
        /** Longer files take too long to convert while WhatsApp waits; they go as audio files. */
        private const val MAX_INPUT_BYTES = 60L * 1024 * 1024
    }
}
