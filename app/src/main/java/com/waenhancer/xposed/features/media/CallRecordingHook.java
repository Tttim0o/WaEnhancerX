package com.waenhancer.xposed.features.media;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;

import androidx.annotation.NonNull;

import com.waenhancer.xposed.bridge.client.HookProviderIpc;
import com.waenhancer.xposed.core.BaseFeature;
import com.waenhancer.xposed.core.devkit.DexSearchEngine;
import com.waenhancer.utils.ContactNameResolver;
import com.waenhancer.calls.CallRecordingRules;
import com.waenhancer.calls.RecordingOutputFiles;
import com.waenhancer.xposed.utils.HookErrors;

import org.luckypray.dexkit.query.FindClass;
import org.luckypray.dexkit.query.enums.StringMatchType;
import org.luckypray.dexkit.query.matchers.ClassMatcher;
import org.luckypray.dexkit.result.ClassData;

import java.io.FileDescriptor;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/** Tries the selected platform audio sources while an identified WhatsApp call is active. */
public final class CallRecordingHook extends BaseFeature {
    private static final String TAG = "[WAEX][CallRecording]";
    private static final String ENABLED = "call_recording_enabled";
    /** Start recording by itself when a call connects (the original behavior). */
    private static final String AUTO_START = "call_recording_auto_start";
    /** Show a record/stop button on the call screen. */
    private static final String BUTTON = "call_recording_button";
    private static final String START_DELAY = "call_recording_start_delay";
    private static final String DIRECTION = "call_recording_direction";
    private static final String MIN_SECONDS = "call_recording_min_seconds";
    private static final String QUALITY = "call_recording_quality";
    private static final String SAVED_TOAST = "call_recording_saved_toast";
    /** Record from WhatsApp's own call audio (both sides) before falling back to the microphone. */
    private static final String WHATSAPP_AUDIO = "call_recording_whatsapp_audio";

    private final AtomicBoolean recording = new AtomicBoolean(false);
    private final ScheduledThreadPoolExecutor worker = createWorker();
    /** Log lines go through IPC on their own thread so the recorder never waits for it. */
    private final java.util.concurrent.ExecutorService logger = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "WAEX-CallRecorderLog");
        thread.setDaemon(true);
        return thread;
    });
    private volatile long recordingSince;
    /** Loudest sample so far; 0 at the end means the source delivered only silence. */
    private volatile int peakAmplitude;
    private volatile ScheduledFuture<?> amplitudeSampler;
    private final Object installationLock = new Object();
    private boolean installed;
    // Host callbacks never wait for MediaRecorder.prepare/start/stop or storage IPC.
    private final Object sessionLock = new Object();
    private Session session;
    private boolean stopQueued;
    private final SharedPreferences.OnSharedPreferenceChangeListener enabledListener = (preferences, key) -> {
        if (key != null && !ENABLED.equals(key)) return;
        synchronized (sessionLock) {
            if (!isEnabled(ENABLED, false) && session != null) finishSession();
        }
    };
    private volatile ScheduledFuture<?> pendingStart;
    private volatile MediaRecorder recorder;
    /** Both sides of the call, copied from WhatsApp's own audio; null when the microphone is used. */
    private volatile CallAudioTap tap;
    private volatile ScheduledFuture<?> tapCheck;
    private volatile ParcelFileDescriptor destination;
    private volatile String outputPath;
    private volatile String outputName;
    private final android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());
    private volatile WeakReference<CallRecordButton> button;
    private boolean activityListenerAdded;
    private volatile String outputCallId;

    public CallRecordingHook(@NonNull Context context, @NonNull ClassLoader classLoader,
                             @NonNull SharedPreferences prefs) {
        super(context, classLoader, prefs);
    }

    @NonNull
    @Override
    public String getName() {
        return "CallRecording";
    }

    @Override
    public void hook() {
        synchronized (installationLock) {
            if (installed) return;
            installHooks();
            installed = true;
        }
    }

    private void installHooks() {
        Class<?> callbackClass = resolveCallbackClass();
        if (callbackClass == null) {
            diag("Not available: call events (VoiceServiceEventCallback) not found in this WhatsApp version");
            throw new IllegalStateException("VoiceServiceEventCallback not found");
        }
        final CallRecordingEventContract contract;
        try {
            contract = CallRecordingEventContract.resolve(callbackClass);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            diag("Not available: unsupported call events in " + callbackClass.getName() + ": " + describe(failure));
            throw new IllegalStateException("Unsupported call recording event contract", failure);
        }
        AtomicBoolean ready = new AtomicBoolean(false);
        List<XC_MethodHook.Unhook> registered = new ArrayList<>(3);
        try {
            registered.add(XposedBridge.hookMethod(contract.stateChanged, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    if (!ready.get() || param.hasThrowable()) return;
                    try {
                        // The first argument is the OLD state; the new state belongs to CallInfo.
                        applySnapshot(param.thisObject, contract.read(param.args[1]));
                    } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
                        XposedBridge.log(TAG + " state callback failed: " + failure.getClass().getSimpleName());
                    }
                }
            }));
            registered.add(XposedBridge.hookMethod(contract.soundPortCreated,
                    new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam param) {
                            if (!ready.get() || param.hasThrowable()) return;
                            try {
                                applySnapshot(param.thisObject, contract.current(param.thisObject));
                            } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
                                XposedBridge.log(TAG + " audio callback failed: " + failure.getClass().getSimpleName());
                            }
                        }
                    }));
            registered.add(XposedBridge.hookMethod(contract.callEnding, new XC_MethodHook() {
                private final String snapshotKey = "waex.recording.callEnding.snapshot";

                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    if (!ready.get()) return;
                    try {
                        // The host still exposes the ending call here; it may be absent after return.
                        param.setObjectExtra(snapshotKey, contract.current(param.thisObject));
                    } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
                        XposedBridge.log(TAG + " ending snapshot failed: " + failure.getClass().getSimpleName());
                    }
                }

                @Override protected void afterHookedMethod(MethodHookParam param) {
                    if (!ready.get() || param.hasThrowable()) return;
                    Object value = param.getObjectExtra(snapshotKey);
                    if (!(value instanceof CallRecordingEventContract.Snapshot)) return;
                    CallRecordingEventContract.Snapshot ended = (CallRecordingEventContract.Snapshot) value;
                    synchronized (sessionLock) {
                        if (session != null && session.matches(param.thisObject, ended.callId)) finishSession();
                    }
                }
            }));
            prefs.registerOnSharedPreferenceChangeListener(enabledListener);
            installButtonListener();
            ready.set(true);
            diag("Ready (" + callbackClass.getName() + ")");
        } catch (RuntimeException | LinkageError failure) {
            // A failed attempt never becomes active, even if removing a callback fails.
            for (int index = registered.size() - 1; index >= 0; index--) {
                try {
                    registered.get(index).unhook();
                } catch (RuntimeException | LinkageError cleanupFailure) {
                    XposedBridge.log(TAG + " unhook failed: " + cleanupFailure.getClass().getSimpleName());
                }
            }
            try {
                prefs.unregisterOnSharedPreferenceChangeListener(enabledListener);
            } catch (RuntimeException | LinkageError cleanupFailure) {
                XposedBridge.log(TAG + " listener cleanup failed: " + cleanupFailure.getClass().getSimpleName());
            }
            diag("Not available: hooking call events failed: " + describe(failure));
            throw new IllegalStateException("Call recording hook installation failed", failure);
        }
    }

    private static ScheduledThreadPoolExecutor createWorker() {
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1, r -> {
            Thread thread = new Thread(r, "WAEX-CallRecorder");
            thread.setDaemon(true);
            return thread;
        });
        executor.setRemoveOnCancelPolicy(true);
        return executor;
    }

    private Class<?> resolveCallbackClass() {
        String[] knownNames = {
                "com.whatsapp.voipcalling.VoiceServiceEventCallback",
                "com.whatsapp.calling.service.VoiceServiceEventCallback"
        };
        for (String name : knownNames) {
            Class<?> found = XposedHelpers.findClassIfExists(name, classLoader);
            if (found != null) return found;
        }
        return DexSearchEngine.getInstance().findClassWithCache(context, classLoader,
                "call_recording_callback_class", (bridge, loader) -> {
                    ClassData data = bridge.findClass(FindClass.create().matcher(
                            ClassMatcher.create().className(
                                    "VoiceServiceEventCallback", StringMatchType.EndsWith)))
                            .firstOrNull();
                    return data == null ? null : data.getInstance(loader);
                });
    }

    private void applySnapshot(Object callback, CallRecordingEventContract.Snapshot snapshot) {
        if (snapshot == null) return;
        synchronized (sessionLock) {
            if (snapshot.ended) {
                if (session != null && session.matches(callback, snapshot.callId)) finishSession();
                return;
            }
            if (!snapshot.active) return;
            if (!isEnabled(ENABLED, false)) {
                if (session != null && session.matches(callback, snapshot.callId)) finishSession();
                return;
            }
            if (session != null && !session.matches(callback, snapshot.callId)) finishSession();
            boolean newSession = session == null;
            if (newSession) {
                session = new Session(callback, snapshot.callId, snapshot.peerJid,
                        snapshot.direction, System.currentTimeMillis());
                main.post(this::showButtonOnCallScreen);
                Session created = session;
                if (ruleFor(created, false) == null) {
                    // A LID peer needs msgstore.db: look it up on the worker, never under
                    // sessionLock on WhatsApp's callback thread, then decide auto-start there.
                    worker.execute(() -> {
                        ruleFor(created, true);
                        synchronized (sessionLock) {
                            if (session != created) return;
                            logCallActive(created);
                            scheduleAutoStart(created, true);
                        }
                    });
                    return;
                }
                logCallActive(created);
            }
            // Still being decided on the worker, which schedules the start itself.
            if (session.rule == null) return;
            scheduleAutoStart(session, newSession);
        }
    }

    /** Caller holds sessionLock and session.rule is decided. */
    private void logCallActive(Session current) {
        boolean auto = autoStartFor(current);
        CallRecordingRules.Rule rule = current.rule;
        String why = rule == CallRecordingRules.Rule.ALWAYS ? " (contact rule: always)"
                : rule == CallRecordingRules.Rule.NEVER ? " (contact rule: never)" : "";
        diag("Call active (" + current.direction + "); " + (auto
                ? "recording starts in " + startDelaySeconds() + " s" : "no auto-start, use the button") + why);
    }

    /** Caller holds sessionLock and current is the session whose rule is decided. */
    private void scheduleAutoStart(Session current, boolean newSession) {
        if (!autoStartFor(current) || current.stoppedByUser) return;
        if ((!newSession && recording.get()) || pendingStart != null) return;
        Session expected = current;
        pendingStart = worker.schedule(() -> {
            synchronized (sessionLock) {
                if (session != expected) return;
                pendingStart = null;
            }
            if (!canRecord(expected)) return;
            startRecorder(expected);
            if (!canRecord(expected)) stopRecorder("call no longer active");
            main.post(() -> {
                CallRecordButton shown = button == null ? null : button.get();
                if (shown != null) shown.setRecording(recording.get());
            });
        }, startDelaySeconds(), TimeUnit.SECONDS);
    }

    /**
     * Per-contact rules first (NEVER wins; ALWAYS records even with auto-start off or another
     * direction), then auto-start is on and this call's direction is one the user wants.
     */
    private boolean autoStartFor(Session current) {
        CallRecordingRules.Rule rule = current.rule;
        if (rule == CallRecordingRules.Rule.NEVER) return false;
        if (rule == CallRecordingRules.Rule.ALWAYS) return true;
        if (!isEnabled(AUTO_START, true)) return false;
        String wanted = prefs.getString(DIRECTION, "both");
        if ("incoming".equals(wanted)) return "incoming".equals(current.direction);
        if ("outgoing".equals(wanted)) return "outgoing".equals(current.direction);
        return true;
    }

    /**
     * Decided once per call. A LID peer needs the msgstore.db lookup: without
     * {@code allowLookup} this then returns null and decides nothing (the caller retries on the
     * worker); with it, it must not run under sessionLock.
     */
    private CallRecordingRules.Rule ruleFor(Session current, boolean allowLookup) {
        CallRecordingRules.Rule cached = current.rule;
        if (cached != null) return cached;
        CallRecordingRules.Rule rule = CallRecordingRules.Rule.DEFAULT;
        try {
            String always = prefs.getString(CallRecordingRules.PREF_ALWAYS, "");
            String never = prefs.getString(CallRecordingRules.PREF_NEVER, "");
            boolean anyRule = (always != null && !always.trim().isEmpty())
                    || (never != null && !never.trim().isEmpty());
            if (anyRule && current.peerJid != null) {
                List<String> candidates = new ArrayList<>(2);
                String entry = CallRecordingRules.entryFor(current.peerJid);
                candidates.add(entry);
                if (entry != null && entry.endsWith("@lid")) {
                    if (!allowLookup) return null;
                    try {
                        String phone = ContactNameResolver.INSTANCE.resolveLidToPhone(context, entry);
                        if (phone != null && !phone.isEmpty()) candidates.add(phone);
                    } catch (Throwable ignored) {
                        // The rule then only matches the LID entry itself.
                    }
                }
                rule = CallRecordingRules.decide(always, never, candidates);
            }
        } catch (Throwable failure) {
            diag("Contact rules unavailable: " + failure.getClass().getSimpleName());
            rule = CallRecordingRules.Rule.DEFAULT;
        }
        current.rule = rule;
        return rule;
    }

    private int startDelaySeconds() {
        return parseInt(prefs.getString(START_DELAY, "2"), 2, 0, 30);
    }

    private static int parseInt(String value, int fallback, int min, int max) {
        try {
            return Math.max(min, Math.min(max, Integer.parseInt(value.trim())));
        } catch (RuntimeException ignored) {
            return fallback;
        }
    }

    /** Caller holds sessionLock; stopping the recorder happens only on the worker. */
    private void finishSession() {
        if (session != null) diag("Call ended");
        session = null;
        main.post(() -> {
            CallRecordButton.detach(button);
            button = null;
        });
        if (pendingStart != null) pendingStart.cancel(false);
        pendingStart = null;
        if (recording.get() && !stopQueued) {
            stopQueued = true;
            worker.execute(() -> {
                try {
                    stopRecorder("call ended");
                } finally {
                    synchronized (sessionLock) { stopQueued = false; }
                }
            });
        }
    }

    private boolean canRecord(Session expected) {
        synchronized (sessionLock) {
            return session == expected && expected.owner.get() != null && isEnabled(ENABLED, false);
        }
    }

    private synchronized void startRecorder(Session expected) {
        if (!canRecord(expected)) return;
        if (!recording.compareAndSet(false, true)) return;
        try {
            RecordingFormat format = RecordingFormat.from(prefs.getString("call_recording_format", "m4a"),
                    prefs.getString(QUALITY, "normal"));
            Bundle request = new Bundle();
            outputName = RecordingOutputFiles.newName(format.extension);
            request.putString("name", outputName);
            outputCallId = expected.callId;
            request.putString("call_id", expected.callId);
            request.putString("contact_jid", expected.peerJid);
            request.putString("contact_name", expected.peerJid == null ? "Unknown contact"
                    : ContactNameResolver.INSTANCE.resolveName(context, expected.peerJid, null, null));
            request.putString("direction", expected.direction);
            request.putString("target_package", context.getPackageName());
            request.putLong("started_at", expected.startedAt);
            Bundle response = HookProviderIpc.call(context,
                    "create_call_recording", null, request);
            if (response == null) throw new IllegalStateException("WAEX storage bridge unavailable (is the WAEX app installed and allowed to start?)");
            destination = Build.VERSION.SDK_INT >= 33
                    ? response.getParcelable("descriptor", ParcelFileDescriptor.class)
                    : response.getParcelable("descriptor");
            outputPath = response.getString("path");
            if (destination == null) throw new IllegalStateException("Could not open output file");

            if (startTap(expected, format)) return;
            startMicrophone(expected, format);
        } catch (Throwable failure) {
            if (!(failure instanceof RecordingCancelledException)) {
                diag("Start failed: " + describe(failure));
            }
            recording.set(false);
            closeDestination(true);
        }
    }

    /**
     * Records WhatsApp's own call audio (both sides). False when switched off or unavailable, so
     * the microphone is used; a failure here never loses the recording.
     */
    private boolean startTap(Session expected, RecordingFormat format) {
        // The preference is read first so a user who turned this off never loads the tap at all.
        if (!prefs.getBoolean(WHATSAPP_AUDIO, true)) return false;
        boolean opus = ".opus".equals(format.extension);
        try {
            if (!CallAudioTap.supported(opus)) return false;
            CallAudioTap started = CallAudioTap.start(destination.getFileDescriptor(),
                    format.sampleRate, format.bitRate, opus, worker);
            tap = started;
            recordingSince = android.os.SystemClock.elapsedRealtime();
            peakAmplitude = 0;
            diag("Recording: WhatsApp's own call audio (both sides), " + format.extension.substring(1));
            // Some WhatsApp versions play calls natively; then nothing arrives and the microphone takes over.
            tapCheck = worker.schedule(() -> useMicrophoneIfTapSilent(expected, started, format), 3, TimeUnit.SECONDS);
            return true;
        } catch (Throwable failure) {
            CallAudioTap started = tap;
            tap = null;
            if (started != null) started.abandon();
            diag("WhatsApp's call audio unavailable (" + describe(failure) + "), using the microphone");
            return false;
        }
    }

    /** Records with MediaRecorder; on its own this hears only this phone's side (issue #84). */
    private void startMicrophone(Session expected, RecordingFormat format) throws Throwable {
        boolean preferCallAudio = prefs.getBoolean("call_recording_use_root", false);
        int[] sources = preferCallAudio
                ? new int[]{MediaRecorder.AudioSource.VOICE_CALL,
                MediaRecorder.AudioSource.VOICE_COMMUNICATION, MediaRecorder.AudioSource.MIC}
                : new int[]{MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                MediaRecorder.AudioSource.MIC, MediaRecorder.AudioSource.VOICE_CALL};
        Throwable lastError = null;
        for (int source : sources) {
            if (!canRecord(expected)) throw new RecordingCancelledException();
            try {
                recorder = createRecorder(source, destination.getFileDescriptor(), format, expected);
                recordingSince = android.os.SystemClock.elapsedRealtime();
                peakAmplitude = 0;
                MediaRecorder sampled = recorder;
                amplitudeSampler = worker.scheduleWithFixedDelay(() -> {
                    try {
                        if (recorder == sampled) peakAmplitude = Math.max(peakAmplitude, sampled.getMaxAmplitude());
                    } catch (Throwable ignored) {}
                }, 1, 1, TimeUnit.SECONDS);
                diag("Recording: source " + sourceName(source) + ", " + format.extension.substring(1)
                        + (preferCallAudio ? ", call audio preferred" : ""));
                return;
            } catch (RecordingCancelledException cancelled) {
                throw cancelled;
            } catch (Throwable failure) {
                lastError = failure;
                diag("Source " + sourceName(source) + " failed: " + describe(failure));
                releaseRecorder(false);
            }
        }
        throw new IllegalStateException("No supported audio source", lastError);
    }

    private synchronized void useMicrophoneIfTapSilent(Session expected, CallAudioTap candidate, RecordingFormat format) {
        if (tap != candidate || !recording.get()) return;
        if (candidate.hasAudio()) {
            diag("WhatsApp's call audio arrives: both sides are recorded");
            return;
        }
        candidate.abandon();
        tap = null;
        diag("No call audio reached WAEX on this WhatsApp version, using the microphone instead");
        try {
            if (destination == null) throw new IllegalStateException("output closed");
            startMicrophone(expected, format);
        } catch (Throwable failure) {
            if (!(failure instanceof RecordingCancelledException)) diag("Start failed: " + describe(failure));
            recording.set(false);
            closeDestination(true);
        }
    }

    private MediaRecorder createRecorder(int source, FileDescriptor output,
                                         RecordingFormat format, Session expected) throws Exception {
        MediaRecorder candidate = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                ? new MediaRecorder(context) : new MediaRecorder();
        try {
            candidate.setAudioSource(source);
            candidate.setOutputFormat(format.outputFormat);
            candidate.setAudioEncoder(format.encoder);
            candidate.setAudioSamplingRate(format.sampleRate);
            candidate.setAudioEncodingBitRate(format.bitRate);
            candidate.setOutputFile(output);
            candidate.prepare();
            if (!canRecord(expected)) throw new RecordingCancelledException();
            candidate.start();
            return candidate;
        } catch (Throwable error) {
            try { candidate.release(); } catch (Throwable ignored) { HookErrors.swallowed("CallRecordingHook", ignored); }
            throw error;
        }
    }

    private synchronized void stopRecorder(String reason) {
        if (!recording.getAndSet(false)) return;
        if (tapCheck != null) tapCheck.cancel(false);
        tapCheck = null;
        CallAudioTap tapped = tap;
        tap = null;
        MediaRecorder active = recorder;
        recorder = null;
        if (amplitudeSampler != null) amplitudeSampler.cancel(false);
        amplitudeSampler = null;
        try { if (active != null) peakAmplitude = Math.max(peakAmplitude, active.getMaxAmplitude()); } catch (Throwable ignored) {}
        boolean valid = false;
        long seconds = (android.os.SystemClock.elapsedRealtime() - recordingSince) / 1000;
        try {
            if (tapped != null) {
                valid = tapped.finish();
                peakAmplitude = Math.max(peakAmplitude, tapped.peakLevel());
                if (!valid) diag("No call audio arrived, nothing to keep");
            } else if (active != null) {
                active.stop();
                valid = true;
            }
        } catch (Throwable failure) {
            diag("Stop failed, recording discarded: " + describe(failure));
        } finally {
            int minimum = parseInt(prefs.getString(MIN_SECONDS, "0"), 0, 0, 600);
            if (valid && seconds < minimum) {
                valid = false;
                diag("Discarded: " + seconds + " s is shorter than the minimum of " + minimum + " s");
            }
            if (valid) {
                long size = -1;
                try { if (destination != null) size = destination.getStatSize(); } catch (Throwable ignored) {}
                diag("Saved (" + reason + "): " + seconds
                        + " s, " + (size < 0 ? "?" : size / 1024) + " KB, peak level " + peakAmplitude + "/32767"
                        + (peakAmplitude == 0 ? " (silent: this source got no audio)" : ""));
                if (isEnabled(SAVED_TOAST, true)) showSavedToast(seconds);
            }
            try {
                if (active != null) active.release();
            } catch (Throwable failure) {
                XposedBridge.log(TAG + " release failed: " + failure.getClass().getSimpleName());
            } finally {
                closeDestination(!valid);
            }
        }
    }

    private void showSavedToast(long seconds) {
        String language = java.util.Locale.getDefault().getLanguage();
        boolean slovak = "sk".equals(language) || "cs".equals(language);
        String time = String.format(java.util.Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60);
        String text = (slovak ? "Nahrávka hovoru uložená (" : "Call recording saved (") + time + ")";
        main.post(() -> {
            try {
                android.widget.Toast.makeText(context, text, android.widget.Toast.LENGTH_SHORT).show();
            } catch (Throwable ignored) {}
        });
    }

    private void releaseRecorder(boolean stopFirst) {
        MediaRecorder active = recorder;
        recorder = null;
        if (active == null) return;
        if (stopFirst) try { active.stop(); } catch (Throwable ignored) { HookErrors.swallowed("CallRecordingHook", ignored); }
        try { active.reset(); } catch (Throwable ignored) { HookErrors.swallowed("CallRecordingHook", ignored); }
        try { active.release(); } catch (Throwable ignored) { HookErrors.swallowed("CallRecordingHook", ignored); }
    }

    private void closeDestination(boolean deleteInvalid) {
        ParcelFileDescriptor active = destination;
        destination = null;
        try { if (active != null) active.close(); } catch (Throwable ignored) { HookErrors.swallowed("CallRecordingHook", ignored); }
        if (deleteInvalid && outputPath != null) {
            try {
                Bundle request = new Bundle();
                request.putString("name", outputName);
                HookProviderIpc.call(context,
                        "delete_call_recording", null, request);
            } catch (Throwable ignored) { HookErrors.swallowed("CallRecordingHook", ignored); }
        }
        if (outputCallId != null) {
            try {
                Bundle request = new Bundle();
                request.putString("call_id", outputCallId);
                request.putLong("ended_at", System.currentTimeMillis());
                request.putBoolean("successful", !deleteInvalid);
                HookProviderIpc.call(context,
                        "finish_call_recording", null, request);
            } catch (Throwable ignored) { HookErrors.swallowed("CallRecordingHook", ignored); }
        }
        outputPath = null;
        outputName = null;
        outputCallId = null;
    }

    private static final class RecordingFormat {
        final String extension;
        final int outputFormat;
        final int encoder;
        final int sampleRate;
        final int bitRate;

        private RecordingFormat(String extension, int outputFormat, int encoder,
                                int sampleRate, int bitRate) {
            this.extension = extension;
            this.outputFormat = outputFormat;
            this.encoder = encoder;
            this.sampleRate = sampleRate;
            this.bitRate = bitRate;
        }

        /** quality: "low" (small files, speech only), "normal", "high". */
        static RecordingFormat from(String requested, String quality) {
            boolean low = "low".equals(quality), high = "high".equals(quality);
            if ("opus".equals(requested) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                return new RecordingFormat(".opus", MediaRecorder.OutputFormat.OGG,
                        MediaRecorder.AudioEncoder.OPUS, low ? 16000 : 48000, low ? 24000 : high ? 96000 : 64000);
            }
            return new RecordingFormat(".m4a", MediaRecorder.OutputFormat.MPEG_4,
                    MediaRecorder.AudioEncoder.AAC, low ? 16000 : high ? 48000 : 44100, low ? 32000 : high ? 128000 : 96000);
        }
    }

    // ─── Record button on the call screen ───────────────────────────────

    /** Re-adds the button when the call screen comes back (e.g. after leaving it mid-call). */
    private void installButtonListener() {
        if (activityListenerAdded) return;
        activityListenerAdded = true;
        com.waenhancer.xposed.utils.ActivityTracker.addListener(activity -> {
            boolean inCall;
            synchronized (sessionLock) {
                inCall = session != null;
            }
            if (inCall) showButtonOnCallScreen();
        });
    }

    /** UI thread. Never lets a button problem affect the call. */
    private void showButtonOnCallScreen() {
        try {
            if (!isEnabled(ENABLED, false) || !isEnabled(BUTTON, true)) return;
            android.app.Activity activity = com.waenhancer.xposed.utils.ActivityTracker.getCurrentActivity();
            if (activity == null || activity.isFinishing()) return;
            if (!isCallScreen(activity)) {
                // Shows which screen a call uses on this WhatsApp version if the button is missing.
                diag("No button: in call, but the screen is " + activity.getClass().getName());
                return;
            }
            CallRecordButton shown = CallRecordButton.attach(activity, buttonConfig(), this::toggleFromButton);
            if (shown == null) return;
            if (button == null || button.get() != shown) diag("Button shown on " + activity.getClass().getSimpleName());
            shown.setRecording(recording.get());
            button = new WeakReference<>(shown);
        } catch (Throwable t) {
            diag("Button unavailable: " + describe(t));
        }
    }

    private CallRecordButton.Config buttonConfig() {
        CallRecordButton.Config config = new CallRecordButton.Config();
        config.style = prefs.getString("call_recording_button_style", "native");
        config.position = prefs.getString("call_recording_button_position", "top_end");
        String size = prefs.getString("call_recording_button_size", "normal");
        config.scale = "small".equals(size) ? 0.8f : "large".equals(size) ? 1.25f : 1f;
        config.alpha = parseInt(prefs.getString("call_recording_button_opacity", "100"), 100, 30, 100) / 100f;
        config.draggable = isEnabled("call_recording_button_drag", true);
        config.haptics = isEnabled("call_recording_haptics", true);
        config.holdToStop = isEnabled("call_recording_hold_to_stop", false);
        config.showTimer = isEnabled("call_recording_show_timer", true);
        String reset = prefs.getString("call_recording_button_reset", "");
        config.resetToken = reset == null ? "" : reset;
        if (config.style == null) config.style = "native";
        if (config.position == null) config.position = "top_end";
        return config;
    }

    /**
     * Activity names are kept in WhatsApp's manifest, so the call screen is recognised by name
     * (e.g. VoipActivityV2, CallActivity, call screen variants), never the call list.
     */
    static boolean isCallScreen(android.app.Activity activity) {
        return CallRecordButton.isCallScreenName(activity.getClass().getSimpleName());
    }

    private void toggleFromButton() {
        worker.execute(() -> {
            try {
                Session current;
                synchronized (sessionLock) {
                    current = session;
                    if (pendingStart != null) {
                        pendingStart.cancel(false);
                        pendingStart = null;
                    }
                }
                if (current == null) return;
                if (recording.get()) {
                    current.stoppedByUser = true; // Auto-start must not undo a manual stop.
                    stopRecorder("stopped from the call screen");
                } else {
                    current.stoppedByUser = false;
                    startRecorder(current);
                }
            } catch (Throwable t) {
                diag("Button toggle failed: " + describe(t));
            } finally {
                main.post(() -> {
                    CallRecordButton shown = button == null ? null : button.get();
                    if (shown != null) shown.setRecording(recording.get());
                });
            }
        });
    }

    /** LSPosed log plus the "Call recording log" in WAEX; never phone numbers or call ids. */
    private void diag(String message) {
        XposedBridge.log(TAG + " " + message);
        try {
            logger.execute(() -> {
                try {
                    Bundle extras = new Bundle();
                    extras.putString("message", message);
                    extras.putString("source", "calls");
                    HookProviderIpc.call(context, "transcription_log", null, extras);
                } catch (Throwable ignored) {
                    // Logging must never affect the call.
                }
            });
        } catch (Throwable ignored) {}
    }

    private static String describe(Throwable t) {
        StringBuilder out = new StringBuilder();
        for (Throwable cause = t; cause != null && out.length() < 240; cause = cause.getCause()) {
            if (out.length() > 0) out.append(" <- ");
            out.append(cause.getClass().getSimpleName());
            if (cause.getMessage() != null) out.append(": ").append(cause.getMessage());
            if (cause.getCause() == cause) break;
        }
        return out.toString();
    }

    private static String sourceName(int source) {
        switch (source) {
            case MediaRecorder.AudioSource.VOICE_CALL: return "VOICE_CALL";
            case MediaRecorder.AudioSource.VOICE_COMMUNICATION: return "VOICE_COMMUNICATION";
            case MediaRecorder.AudioSource.MIC: return "MIC";
            default: return String.valueOf(source);
        }
    }

    private static final class Session {
        final WeakReference<Object> owner;
        final String callId;
        /** Set when the user stopped recording with the button during this call. */
        volatile boolean stoppedByUser;
        /** Per-contact recording rule, decided on first use and kept for the whole call. */
        volatile CallRecordingRules.Rule rule;
        final String peerJid;
        final String direction;
        final long startedAt;

        Session(Object owner, String callId, String peerJid, String direction, long startedAt) {
            this.owner = new WeakReference<>(owner);
            this.callId = callId;
            this.peerJid = peerJid;
            this.direction = direction;
            this.startedAt = startedAt;
        }

        boolean matches(Object callback, String id) {
            return owner.get() == callback && callId.equals(id);
        }
    }

    private static final class RecordingCancelledException extends Exception {}
}
