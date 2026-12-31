package com.waenhancer.xposed.features.media

import android.content.Context
import android.content.SharedPreferences
import com.waenhancer.xposed.core.BaseFeature
import de.robv.android.xposed.XC_MethodHook
import android.app.AlertDialog
import android.view.View
import android.widget.SeekBar
import android.widget.TextView
import com.waenhancer.xposed.core.devkit.DexSearchEngine
import org.luckypray.dexkit.query.FindMethod
import org.luckypray.dexkit.query.matchers.MethodMatcher
import org.luckypray.dexkit.query.enums.StringMatchType

class VoiceSpeedHook(ctx: Context, loader: ClassLoader, settings: SharedPreferences) :
    BaseFeature(ctx, loader, settings) {
    override val name = "Voice note speed"
    @Volatile private var speed: Float? = null

    override fun hook() {
        if (!isEnabled("audio_speed_control")) return
        val engine = DexSearchEngine.getInstance()
        val setter = requireNotNull(engine.findMethodWithCache(context, classLoader, "audio.speed.v1") { dex, cl ->
            val hero = dex.findMethod(FindMethod.create().matcher(MethodMatcher.create()
                .addUsingString("FbHeroAudioPlayer/setPlaybackSpeed", StringMatchType.Contains)))
            (hero + hero.flatMap { it.invokes }.filter { "setPlaybackSpeed" in it.usingStrings })
                .firstOrNull { it.isMethod && it.paramTypeNames.lastOrNull() == "float" }?.getMethodInstance(cl)
        })
        val update = requireNotNull(engine.findMethodWithCache(context, classLoader, "audio.avatar.v1") { dex, cl ->
            dex.findMethod(FindMethod.create().matcher(MethodMatcher.create()
                .declaredClass("VoiceNoteProfileAvatarView", StringMatchType.EndsWith)
                .paramCount(4).returnType("void"))).lastOrNull { it.isMethod && it.paramTypeNames.first() == "int" }
                ?.getMethodInstance(cl)
        })
        XposedBridge.hookMethod(setter, object : XC_MethodHook() {
            override fun beforeHookedMethod(p: MethodHookParam) {
                speed?.let { p.args[p.args.lastIndex] = it }
            }
        })
        XposedBridge.hookMethod(update, object : XC_MethodHook() {
            override fun afterHookedMethod(p: MethodHookParam) {
                val label = (p.thisObject as? View)?.child("fast_playback_overlay") as? TextView ?: return
                speed?.let { label.text = "$it×" }
                label.setOnLongClickListener {
                    val slider = SeekBar(label.context).apply {
                        max = 25
                        progress = ((speed ?: 1f) * 10).toInt() - 5
                    }
                    val dialog = AlertDialog.Builder(label.context).setTitle("Voice speed")
                        .setView(slider).setPositiveButton("Apply") { _, _ ->
                            speed = (slider.progress + 5) / 10f
                            label.performClick()
                            label.text = "$speed×"
                        }.setNeutralButton("Use WhatsApp speed") { _, _ ->
                            speed = null
                            label.performClick()
                        }.setNegativeButton(android.R.string.cancel, null).show()
                    slider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                        override fun onProgressChanged(bar: SeekBar, n: Int, user: Boolean) {
                            dialog.setTitle("Voice speed " + (n + 5) / 10f + "×")
                        }
                        override fun onStartTrackingTouch(bar: SeekBar) {}
                        override fun onStopTrackingTouch(bar: SeekBar) {}
                    })
                    true
                }
            }
        })
    }
}
