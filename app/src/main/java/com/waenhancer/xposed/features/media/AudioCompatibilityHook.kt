package com.waenhancer.xposed.features.media

import android.content.Context
import android.content.SharedPreferences
import com.waenhancer.xposed.core.BaseFeature
import de.robv.android.xposed.XC_MethodHook
import android.media.MediaExtractor
import android.media.MediaFormat
import com.waenhancer.xposed.core.devkit.DexSearchEngine
import org.luckypray.dexkit.query.FindClass
import org.luckypray.dexkit.query.matchers.ClassMatcher
import java.io.File

class AudioCompatibilityHook(ctx: Context, loader: ClassLoader, settings: SharedPreferences) :
    BaseFeature(ctx, loader, settings) {
    override val name = "Video audio compatibility"

    override fun hook() {
        if (!isEnabled("transcode_unsupported_aac")) return
        val engine = DexSearchEngine.getInstance()
        engine.initialize(context)
        val bridge = requireNotNull(engine.bridge)
        val type = requireNotNull(engine.findClassWithCache(context, classLoader, "video.audio.params.v1") { dex, cl ->
            dex.findClass(FindClass.create().matcher(ClassMatcher.create()
                .addUsingString("shouldTranscodeAudio").addUsingString("isSkipAudioTrack")))
                .singleOrNull()?.getInstance(cl)
        })
        val info = requireNotNull(bridge.getMethodData(type.getDeclaredMethod("toString")))
        val names = info.usingStrings.filterNot { it == "enableAVSynchronizedTranscoding" || it == "sonicFactory" }
        val fields = names.zip(info.usingFields).associate { (label, access) ->
            label to access.field.getFieldInstance(classLoader).apply { isAccessible = true }
        }
        val input = fields.getValue("inputFile")
        val skip = fields.getValue("isSkipAudioTrack")
        val convert = fields.getValue("shouldTranscodeAudio")
        require(input.type == File::class.java && skip.type == Boolean::class.javaPrimitiveType &&
            convert.type == Boolean::class.javaPrimitiveType && skip != convert)
        XposedBridge.hookAllConstructors(type, object : XC_MethodHook() {
            override fun afterHookedMethod(p: MethodHookParam) {
                if (p.hasThrowable() || skip.getBoolean(p.thisObject) || convert.getBoolean(p.thisObject)) return
                val file = input.get(p.thisObject) as? File ?: return
                if (runCatching { needsConversion(file) }.getOrDefault(false)) convert.setBoolean(p.thisObject, true)
            }
        })
    }

    private fun needsConversion(file: File): Boolean {
        if (!file.isFile || file.length() <= 0) return false
        val source = MediaExtractor()
        return try {
            source.setDataSource(file.path)
            val audio = (0 until source.trackCount).asSequence()
                .map(source::getTrackFormat)
                .firstOrNull { it.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true }
                ?: return false
            if (audio.getString(MediaFormat.KEY_MIME) != MediaFormat.MIMETYPE_AUDIO_AAC) return false
            val declared = if (audio.containsKey(MediaFormat.KEY_AAC_PROFILE))
                audio.getInteger(MediaFormat.KEY_AAC_PROFILE) else null
            AacUploadPolicy.requiresConversion(audio.getByteBuffer("csd-0"), declared)
        } finally {
            source.release()
        }
    }
}
