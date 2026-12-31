package com.waenhancer.xposed.features.media

import android.content.Context
import android.content.SharedPreferences
import com.waenhancer.xposed.core.BaseFeature
import de.robv.android.xposed.XC_MethodHook
import android.view.View
import android.widget.TextView
import android.text.SpannableStringBuilder
import com.waenhancer.xposed.core.devkit.DexSearchEngine
import org.luckypray.dexkit.query.FindMethod
import org.luckypray.dexkit.query.matchers.MethodMatcher
import org.luckypray.dexkit.query.enums.StringMatchType
import java.lang.reflect.Modifier

class StatusExpiryHook(ctx: Context, loader: ClassLoader, settings: SharedPreferences) :
    BaseFeature(ctx, loader, settings) {
    override val name = "Status expiry"

    override fun hook() {
        if (!isEnabled("status_expiration_time")) return
        val engine = DexSearchEngine.getInstance()
        val fragment = classLoader.loadClass("com.whatsapp.status.playback.fragment.StatusPlaybackContactFragment")
        val render = requireNotNull(engine.findMethodWithCache(context, classLoader, "status.subtitle.v1") { dex, cl ->
            dex.findMethod(FindMethod.create().matcher(MethodMatcher.create()
                .addUsingString("playbackFragment/refreshCurrentPageSubTitle message is empty")))
                .flatMap { it.invokes }.filter { it.isMethod && it.className == fragment.name }
                .map { it.getMethodInstance(cl) }.firstOrNull {
                    Modifier.isStatic(it.modifiers) && it.parameterTypes.size > 1 && fragment in it.parameterTypes
                }
        })
        val item = render.parameterTypes.first()
        val timestamp = requireNotNull(engine.findMethodWithCache(context, classLoader, "status.posted.v1") { dex, cl ->
            val checks = dex.findMethod(FindMethod.create().matcher(MethodMatcher.create()
                .addUsingString("StatusInfoStore/isStatusExpired", StringMatchType.Contains)))
            (checks + checks.flatMap { it.callers }.filter { item.name in it.paramTypeNames })
                .flatMap { it.invokes }.firstOrNull {
                    it.isMethod && it.className == item.name && it.paramCount == 0 && it.returnTypeName == "long"
                }?.getMethodInstance(cl)
        }).apply { isAccessible = true }
        val root = fragment.getMethod("getView")
        XposedBridge.hookMethod(render, object : XC_MethodHook() {
            override fun afterHookedMethod(p: MethodHookParam) {
                val owner = p.args.firstOrNull { fragment.isInstance(it) } ?: return
                val view = root.invoke(owner) as? View ?: return
                val date = view.child("date") as? TextView ?: return
                val text = SpannableStringBuilder(date.text)
                val tag = "waex_expiry"
                val old = XposedHelpers.removeAdditionalInstanceField(date, tag) as? String
                if (old != null && text.endsWith(old)) text.delete(text.length - old.length, text.length)
                val posted = p.args.firstOrNull()?.let { timestamp.invoke(it) as? Long } ?: 0L
                val left = posted + 86400000L - System.currentTimeMillis()
                if (left in 1L..86400000L && text.isNotBlank()) {
                    val minutes = (left + 59999) / 60000
                    val suffix = " · Expires in " + minutes / 60 + "h " + minutes % 60 + "m"
                    XposedHelpers.setAdditionalInstanceField(date, tag, suffix)
                    text.append(suffix)
                    date.setSingleLine(false)
                    date.maxLines = 2
                }
                date.text = text
            }
        })
    }
}
