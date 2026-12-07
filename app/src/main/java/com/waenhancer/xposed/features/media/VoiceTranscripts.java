package com.waenhancer.xposed.features.media;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.File;

/**
 * Public entry to the voice-note transcription bridge for code outside this package (WAEX Web).
 * Blocking: never call on WhatsApp's UI thread.
 */
public final class VoiceTranscripts {

    /** Exactly one of {@code text} and {@code error} is set; an empty text means no speech. */
    public static final class Result {
        @Nullable public final String text;
        @Nullable public final String error;

        Result(@Nullable String text, @Nullable String error) {
            this.text = text;
            this.error = error;
        }
    }

    private VoiceTranscripts() {}

    /** Sends the audio file to the WAEX transcription provider (cached per file, ~700 KB limit). */
    @NonNull
    public static Result transcribe(@NonNull Context context, @NonNull File audio) {
        try {
            VoiceTranscriptionBridge.attach(context);
            VoiceTranscriptionBridge.Result result = VoiceTranscriptionBridge.transcribe(context, audio);
            if (result.text != null) return new Result(result.text, null);
            return new Result(null, result.error == null ? "Unknown error" : result.error);
        } catch (Throwable t) {
            return new Result(null, "Transcription failed (" + t.getClass().getSimpleName() + ")");
        }
    }
}
