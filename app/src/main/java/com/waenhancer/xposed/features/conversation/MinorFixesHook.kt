package com.waenhancer.xposed.features.conversation

import android.app.Activity
import android.content.ComponentName
import android.content.ContentProvider
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ProviderInfo
import android.os.Bundle
import com.waenhancer.xposed.core.BaseFeature
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers

/**
 * Minor Fixes & Stability Initializer for WhatsApp internals.
 *
 * Ensures critical internal providers such as ML Kit (MlKitInitProvider)
 * are properly initialized before DocumentPickerActivity or related sub-activities instantiate, preventing
 * crashes during document and media selection in WhatsApp.
 */
class MinorFixesHook(
    context: Context,
    classLoader: ClassLoader,
    prefs: SharedPreferences
) : BaseFeature(context, classLoader, prefs) {

    override val name: String
        get() = "MinorFixes"

    companion object {
        private const val TAG = "[WAEX:MinorFixes]"
        private const val DOCUMENT_PICKER_ACTIVITY = "com.whatsapp.documentpicker.DocumentPickerActivity"
        private const val ML_KIT_INIT_PROVIDER = "com.google.mlkit.common.internal.MlKitInitProvider"
        private val mlKitInitLock = Any()
        @Volatile
        private var isMlKitInitialized = false
    }

    override fun hook() {
        try {
            XposedHelpers.findAndHookMethod(
                Activity::class.java,
                "onCreate",
                Bundle::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val activity = param.thisObject as? Activity ?: return
                        if (activity.javaClass.name == DOCUMENT_PICKER_ACTIVITY) {
                            ensureMlKitInitialized(activity)
                        }
                    }
                }
            )
        } catch (t: Throwable) {
            XposedBridge.log("$TAG Error installing MinorFixes hook: ${t.message}")
        }
    }

    private fun ensureMlKitInitialized(activity: Activity) {
        if (isMlKitInitialized) return
        val app = activity.applicationContext
        synchronized(mlKitInitLock) {
            if (isMlKitInitialized) return
            val failure = runCatching {
                val descriptor = descriptorFor(app)
                val provider = activity.classLoader.loadClass(ML_KIT_INIT_PROVIDER)
                    .asSubclass(ContentProvider::class.java).getDeclaredConstructor().newInstance()
                provider.attachInfo(app, descriptor)
            }.exceptionOrNull()
            isMlKitInitialized = failure == null || initializedElsewhere(failure)
            if (!isMlKitInitialized) XposedBridge.log("$TAG Provider unavailable: ${failure?.javaClass?.simpleName}")
        }
    }

    private fun descriptorFor(app: Context): ProviderInfo {
        val component = ComponentName(app, ML_KIT_INIT_PROVIDER)
        return runCatching {
            app.packageManager.getProviderInfo(component, PackageManager.GET_META_DATA)
        }.getOrNull() ?: ProviderInfo().also { entry ->
            entry.applicationInfo = app.applicationInfo
            entry.name = component.className
            entry.packageName = component.packageName
            entry.authority = component.packageName + ".mlkitinitprovider"
        }
    }

    private tailrec fun initializedElsewhere(error: Throwable): Boolean {
        if (error is IllegalStateException && error.message.orEmpty().contains("MlKitContext is already initialized"))
            return true
        return initializedElsewhere(error.cause ?: return false)
    }
}
