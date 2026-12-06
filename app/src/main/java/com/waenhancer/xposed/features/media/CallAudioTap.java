package com.waenhancer.xposed.features.media;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.os.Build;

import androidx.annotation.NonNull;
import androidx.annotation.RequiresApi;

import java.io.FileDescriptor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

/**
 * Records both sides of a WhatsApp call from inside WhatsApp itself.
 *
 * A microphone recording only hears the phone's own speaker, and the call's echo cancelling
 * removes exactly that, so the other person is lost (issue #84). Here the audio WhatsApp plays
 * (the other person) is copied from its {@link AudioTrack} writes and the audio it captures
 * (this phone's person) from its {@link AudioRecord} reads. Both are turned into mono 16-bit at
 * one rate, mixed on a 20 ms clock and encoded (AAC in MP4, or Opus in Ogg).
 *
 * The hooks only copy samples while a recording runs and never change what WhatsApp hears or
 * sends. When a WhatsApp version plays call audio natively instead, nothing arrives here and
 * the caller falls back to the microphone recorder ({@link #hasAudio()} stays false).
 */
final class CallAudioTap {
    private static final String TAG = "[WAEX][CallAudioTap]";
    private static volatile CallAudioTap active;
    private static boolean hooked;
    /** AudioTrack's attributes before Android 13 added a getter; null when not readable. */
    private static volatile Field trackAttributes;
    /**
     * write() and read() overloads call each other; only the outermost call is copied.
     * (ThreadLocal.withInitial needs Android 8, this module still runs on Android 7.)
     */
    private static final ThreadLocal<int[]> depth = new ThreadLocal<int[]>() {
        @Override
        protected int[] initialValue() {
            return new int[1];
        }
    };

    /**
     * Counts nesting on every call, recording or not, so the count stays balanced when a
     * recording starts or stops in the middle of a call. No MethodHookParam extras: they
     * allocate a Bundle on WhatsApp's realtime audio threads for every write.
     */
    private abstract static class Outermost extends XC_MethodHook {
        @Override
        protected void beforeHookedMethod(MethodHookParam param) {
            depth.get()[0]++;
        }

        @Override
        protected void afterHookedMethod(MethodHookParam param) {
            int[] d = depth.get();
            if (d[0] > 0) d[0]--;
            if (d[0] != 0) return;
            CallAudioTap tap = active;
            if (tap == null || param.hasThrowable()) return;
            try {
                copy(tap, param);
            } catch (Throwable ignored) {
                // Never disturb the call's audio.
            }
        }

        abstract void copy(CallAudioTap tap, MethodHookParam param);
    }

    // ─── Hooks ───────────────────────────────────────────────────────────

    static synchronized void install() {
        if (hooked) return;
        hooked = true;
        if (Build.VERSION.SDK_INT < 33) trackAttributes = findAttributesField();
        try {
            for (Method m : AudioTrack.class.getDeclaredMethods()) {
                if (m.getName().equals("write") && m.getParameterTypes().length >= 2) {
                    XposedBridge.hookMethod(m, new Outermost() {
                        @Override
                        void copy(CallAudioTap tap, MethodHookParam param) {
                            tap.fromTrack((AudioTrack) param.thisObject, param.args, param.getResult());
                        }
                    });
                }
            }
            for (Method m : AudioRecord.class.getDeclaredMethods()) {
                if (m.getName().equals("read") && m.getParameterTypes().length >= 2) {
                    XposedBridge.hookMethod(m, new Outermost() {
                        @Override
                        void copy(CallAudioTap tap, MethodHookParam param) {
                            tap.fromRecord((AudioRecord) param.thisObject, param.args, param.getResult());
                        }
                    });
                }
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + " hooks unavailable: " + t.getClass().getSimpleName());
        }
    }

    /** "mAttributes" lives in AudioTrack (Android 7) or its PlayerBase parent (Android 8+). */
    private static Field findAttributesField() {
        for (Class<?> c = AudioTrack.class; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField("mAttributes");
                if (!AudioAttributes.class.isAssignableFrom(f.getType())) continue;
                f.setAccessible(true);
                return f;
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    // ─── One recording ───────────────────────────────────────────────────

    private final int rate;
    private final int bitRate;
    private final boolean opus;
    private final FileDescriptor output;
    private final Pcm downlink;
    private final Pcm uplink;
    private final Object codecLock = new Object();
    private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
    private MediaCodec codec;
    private MediaMuxer muxer;
    private int track = -1;
    private boolean muxing;
    private long samplesOut;
    private long samplesWritten;
    private volatile boolean started;
    private volatile int peak;
    private volatile ScheduledFuture<?> clock;

    private CallAudioTap(FileDescriptor output, int rate, int bitRate, boolean opus) {
        this.output = output;
        this.rate = rate;
        this.bitRate = bitRate;
        this.opus = opus;
        this.downlink = new Pcm(rate);
        this.uplink = new Pcm(rate);
    }

    /** True where this works at all: MediaMuxer writing to a descriptor needs Android 8, Ogg 10. */
    static boolean supported(boolean opus) {
        return Build.VERSION.SDK_INT >= (opus ? Build.VERSION_CODES.Q : Build.VERSION_CODES.O);
    }

    /** Starts listening. The output is only written once WhatsApp's audio actually arrives. */
    static CallAudioTap start(@NonNull FileDescriptor output, int rate, int bitRate, boolean opus,
                              @NonNull ScheduledExecutorService worker) {
        install();
        CallAudioTap tap = new CallAudioTap(output, rate, bitRate, opus);
        active = tap;
        tap.clock = worker.scheduleAtFixedRate(tap::tick, 20, 20, TimeUnit.MILLISECONDS);
        return tap;
    }

    /** True once the encoder runs, i.e. WhatsApp's audio arrived. Nothing is written before. */
    boolean hasAudio() {
        return started;
    }

    int peakLevel() {
        return peak;
    }

    private void stopListening() {
        if (active == this) active = null;
        ScheduledFuture<?> running = clock;
        if (running != null) running.cancel(false);
    }

    /** Stops listening without writing anything; for when the fallback recorder takes over. */
    void abandon() {
        stopListening();
        synchronized (codecLock) {
            releaseCodec();
        }
    }

    /** Finishes the file. False when nothing usable was written. */
    boolean finish() {
        stopListening();
        synchronized (codecLock) {
            try {
                if (codec == null) return false;
                endOfStream();
                // MediaMuxer.stop() throws when no sample was written.
                if (!muxing || samplesWritten == 0) return false;
                muxer.stop();
                return true;
            } catch (Throwable t) {
                XposedBridge.log(TAG + " finish failed: " + t.getClass().getSimpleName());
                return false;
            } finally {
                releaseCodec();
            }
        }
    }

    /**
     * Flushes the encoder. Bounded in time: without a free input buffer the end-of-stream flag
     * never gets queued and waiting for it would hang the recorder thread.
     */
    private void endOfStream() {
        long deadline = System.nanoTime() + 2_000_000_000L;
        boolean queued = false;
        try {
            while (System.nanoTime() < deadline) {
                if (!queued) {
                    int index = codec.dequeueInputBuffer(10_000);
                    if (index >= 0) {
                        codec.queueInputBuffer(index, 0, 0, presentationUs(), MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        queued = true;
                    }
                }
                if (drain(queued ? 10_000 : 0)) return;
            }
            XposedBridge.log(TAG + " encoder did not finish in time, keeping what was written");
        } catch (Throwable t) {
            // An encoder that failed mid-call still leaves the audio written so far.
            XposedBridge.log(TAG + " end of stream failed: " + t.getClass().getSimpleName());
        }
    }

    // ─── Taps (WhatsApp's audio threads: copy and return) ───────────────

    private void fromTrack(AudioTrack track, Object[] args, Object result) {
        if (!(result instanceof Integer) || (Integer) result <= 0) return;
        if (!isCallTrack(track)) return;
        add(downlink, track, args, (Integer) result, track.getAudioFormat(), track.getChannelCount(), track.getSampleRate(), true);
    }

    private void fromRecord(AudioRecord record, Object[] args, Object result) {
        if (!(result instanceof Integer) || (Integer) result <= 0) return;
        add(uplink, record, args, (Integer) result, record.getAudioFormat(), record.getChannelCount(), record.getSampleRate(), false);
    }

    private static boolean isCallTrack(AudioTrack track) {
        AudioAttributes attributes = null;
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                attributes = track.getAudioAttributes();
            } else {
                Field field = trackAttributes;
                if (field != null) attributes = (AudioAttributes) field.get(track);
            }
        } catch (Throwable ignored) {
        }
        if (attributes != null) return attributes.getUsage() == AudioAttributes.USAGE_VOICE_COMMUNICATION;
        // Attributes unreadable: a track built from AudioAttributes reports STREAM_DEFAULT (-1)
        // here, so that counts too. Ringing and message tones are not played while a call runs.
        int stream = track.getStreamType();
        return stream == AudioManager.STREAM_VOICE_CALL || stream == AudioManager.STREAM_MUSIC || stream == -1;
    }

    /**
     * Copies the [count] units WhatsApp just wrote or read (bytes for byte[] and ByteBuffer,
     * samples of all channels for short[] and float[]). [written]: for a ByteBuffer write the
     * data ends at the buffer's new position (write() advances it); a ByteBuffer read stores at
     * the start of the buffer and leaves the position alone.
     */
    private static void add(Pcm into, Object source, Object[] args, int count, int encoding,
                            int channels, int sourceRate, boolean written) {
        channels = Math.max(1, channels);
        Object data = args[0];
        short[] mono;
        if (data instanceof byte[]) {
            byte[] bytes = (byte[]) data;
            int offset = (Integer) args[1];
            if (offset < 0 || offset + count > bytes.length) return;
            mono = toMono16(ByteBuffer.wrap(bytes, offset, count).order(ByteOrder.LITTLE_ENDIAN), count, encoding, channels);
        } else if (data instanceof short[]) {
            short[] in = (short[]) data;
            int offset = (Integer) args[1];
            if (offset < 0 || offset + count > in.length) return;
            int frames = count / channels;
            mono = new short[frames];
            for (int i = 0; i < frames; i++) {
                int sum = 0;
                for (int c = 0; c < channels; c++) sum += in[offset + i * channels + c];
                mono[i] = (short) (sum / channels);
            }
        } else if (data instanceof float[]) {
            float[] in = (float[]) data;
            int offset = (Integer) args[1];
            if (offset < 0 || offset + count > in.length) return;
            int frames = count / channels;
            mono = new short[frames];
            for (int i = 0; i < frames; i++) {
                float sum = 0;
                for (int c = 0; c < channels; c++) sum += in[offset + i * channels + c];
                mono[i] = clip(Math.round(sum / channels * 32767f));
            }
        } else if (data instanceof ByteBuffer) {
            ByteBuffer buffer = ((ByteBuffer) data).duplicate().order(ByteOrder.LITTLE_ENDIAN);
            if (written) {
                int end = buffer.position();
                if (end < count) return;
                buffer.position(end - count);
                buffer.limit(end);
            } else {
                if (count > buffer.capacity()) return;
                buffer.limit(count);
                buffer.position(0);
            }
            mono = toMono16(buffer, count, encoding, channels);
        } else {
            return;
        }
        into.add(source, mono, sourceRate);
    }

    private static short[] toMono16(ByteBuffer in, int bytes, int encoding, int channels) {
        if (encoding == AudioFormat.ENCODING_PCM_FLOAT) {
            int frames = bytes / 4 / channels;
            short[] out = new short[frames];
            for (int i = 0; i < frames && in.remaining() >= 4 * channels; i++) {
                float sum = 0;
                for (int c = 0; c < channels; c++) sum += in.getFloat();
                out[i] = clip(Math.round(sum / channels * 32767f));
            }
            return out;
        }
        if (encoding == AudioFormat.ENCODING_PCM_8BIT) {
            int frames = bytes / channels;
            short[] out = new short[frames];
            for (int i = 0; i < frames && in.remaining() >= channels; i++) {
                int sum = 0;
                for (int c = 0; c < channels; c++) sum += ((in.get() & 0xff) - 128) << 8;
                out[i] = (short) (sum / channels);
            }
            return out;
        }
        if (encoding != AudioFormat.ENCODING_PCM_16BIT && encoding != AudioFormat.ENCODING_DEFAULT) {
            return new short[0]; // 24/32-bit or compressed: not what a call uses
        }
        int frames = bytes / 2 / channels;
        short[] out = new short[frames];
        for (int i = 0; i < frames && in.remaining() >= 2 * channels; i++) {
            int sum = 0;
            for (int c = 0; c < channels; c++) sum += in.getShort();
            out[i] = (short) (sum / channels);
        }
        return out;
    }

    private static short clip(int v) {
        return (short) Math.max(-32768, Math.min(32767, v));
    }

    // ─── Mixing and encoding (recorder thread) ──────────────────────────

    private void tick() {
        try {
            int frame = rate / 50;
            if (!started) {
                // Wait for the call's audio before writing anything at all.
                if (downlink.available() == 0 && uplink.available() == 0) return;
                synchronized (codecLock) {
                    if (active != this) return;
                    startCodec();
                }
                started = true;
            }
            short[] a = downlink.take(frame);
            short[] b = uplink.take(frame);
            short[] mixed = new short[frame];
            int loudest = peak;
            for (int i = 0; i < frame; i++) {
                int v = clip(a[i] + b[i]);
                mixed[i] = (short) v;
                if (Math.abs(v) > loudest) loudest = Math.min(32767, Math.abs(v));
            }
            peak = loudest;
            synchronized (codecLock) {
                if (codec == null) return;
                encode(mixed);
            }
        } catch (Throwable t) {
            // finish() still closes the file with what was written so far.
            XposedBridge.log(TAG + " mixing stopped: " + t.getClass().getSimpleName());
            ScheduledFuture<?> running = clock;
            if (running != null) running.cancel(false);
        }
    }

    @android.annotation.SuppressLint("NewApi") // only started where supported() said yes
    private void startCodec() throws Exception {
        String mime = opus ? MediaFormat.MIMETYPE_AUDIO_OPUS : MediaFormat.MIMETYPE_AUDIO_AAC;
        MediaFormat format = MediaFormat.createAudioFormat(mime, rate, 1);
        format.setInteger(MediaFormat.KEY_BIT_RATE, bitRate);
        if (!opus) format.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16 * 1024);
        codec = MediaCodec.createEncoderByType(mime);
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        codec.start();
        // Only seeks the descriptor; nothing is written before muxer.start().
        muxer = newMuxer();
    }

    @RequiresApi(api = Build.VERSION_CODES.O)
    private MediaMuxer newMuxer() throws Exception {
        int container = opus && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                ? MediaMuxer.OutputFormat.MUXER_OUTPUT_OGG : MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4;
        return new MediaMuxer(output, container);
    }

    private long presentationUs() {
        return samplesOut * 1_000_000L / rate;
    }

    private void encode(short[] pcm) {
        int index = codec.dequeueInputBuffer(5_000);
        if (index >= 0) {
            ByteBuffer input = codec.getInputBuffer(index);
            int n = 0;
            if (input != null) {
                input.clear();
                input.order(ByteOrder.LITTLE_ENDIAN);
                n = Math.min(pcm.length, input.remaining() / 2);
                for (int i = 0; i < n; i++) input.putShort(pcm[i]);
            }
            // Always hand the buffer back, even empty, or the encoder runs out of them.
            codec.queueInputBuffer(index, 0, n * 2, presentationUs(), 0);
            samplesOut += n;
        }
        drain(0);
    }

    /** Moves finished output into the file. True once the end of the stream came out. */
    private boolean drain(long timeoutUs) {
        while (true) {
            int index = codec.dequeueOutputBuffer(info, timeoutUs);
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                // A second format change cannot be followed: the muxer already started.
                if (!muxing) {
                    track = muxer.addTrack(codec.getOutputFormat());
                    muxer.start();
                    muxing = true;
                }
            } else if (index >= 0) {
                ByteBuffer out = codec.getOutputBuffer(index);
                boolean config = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                if (out != null && muxing && !config && info.size > 0) {
                    out.position(info.offset);
                    out.limit(info.offset + info.size);
                    muxer.writeSampleData(track, out, info);
                    samplesWritten++;
                }
                codec.releaseOutputBuffer(index, false);
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return true;
            } else if (index == MediaCodec.INFO_TRY_AGAIN_LATER) {
                return false;
            }
            // INFO_OUTPUT_BUFFERS_CHANGED: nothing to do with getOutputBuffer().
        }
    }

    private void releaseCodec() {
        try { if (codec != null) codec.stop(); } catch (Throwable ignored) {}
        try { if (codec != null) codec.release(); } catch (Throwable ignored) {}
        try { if (muxer != null) muxer.release(); } catch (Throwable ignored) {}
        codec = null;
        muxer = null;
        muxing = false;
    }

    /**
     * Mono 16-bit samples at one rate, at most two seconds; older samples make way for new ones.
     * Fed by one AudioTrack (or AudioRecord) at a time: two players written into one ring would
     * be played one after the other at double speed instead of together.
     */
    private static final class Pcm {
        private static final long TAKEOVER_NANOS = 250_000_000L;
        private final int rate;
        private final short[] ring;
        private int start;
        private int size;
        private Object source;
        private int sourceRate;
        private long lastNanos;
        /** Resampling position in source samples relative to the next chunk; -1 is [last]. */
        private double phase;
        private int last;

        Pcm(int rate) {
            this.rate = rate;
            this.ring = new short[rate * 2];
        }

        synchronized int available() {
            return size;
        }

        synchronized void add(Object from, short[] samples, int fromRate) {
            int count = samples.length;
            if (count == 0 || fromRate <= 0) return;
            long now = System.nanoTime();
            if (from != source || fromRate != sourceRate) {
                // Another player takes over only once the current one went quiet.
                if (source != null && from != source && now - lastNanos < TAKEOVER_NANOS) return;
                source = from;
                sourceRate = fromRate;
                phase = 0;
                last = samples[0];
            }
            lastNanos = now;
            // Linear resampling is plenty for speech. The position carries over between chunks,
            // so chunk sizes that do not divide evenly neither drop samples nor click.
            double step = (double) fromRate / rate;
            double pos = phase;
            while (pos < count - 1) {
                int j = (int) Math.floor(pos);
                double f = pos - j;
                int s0 = j < 0 ? last : samples[j];
                int s1 = samples[j + 1];
                put((short) Math.round(s0 + (s1 - s0) * f));
                pos += step;
            }
            phase = pos - count;
            last = samples[count - 1];
        }

        private void put(short v) {
            if (size == ring.length) {
                start = (start + 1) % ring.length;
                size--;
            }
            ring[(start + size) % ring.length] = v;
            size++;
        }

        /** [n] samples, padded with silence when fewer have arrived. */
        synchronized short[] take(int n) {
            short[] out = new short[n];
            int k = Math.min(n, size);
            for (int i = 0; i < k; i++) out[i] = ring[(start + i) % ring.length];
            start = (start + k) % ring.length;
            size -= k;
            return out;
        }
    }
}
