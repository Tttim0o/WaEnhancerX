package com.waenhancer.xposed.features.media

import android.content.Context
import android.content.SharedPreferences
import com.waenhancer.xposed.core.BaseFeature
import de.robv.android.xposed.XC_MethodHook
import android.view.View
import android.view.ViewGroup
import android.widget.*
import com.waenhancer.xposed.core.db.MessageStore
import com.waenhancer.xposed.core.wa.WaJid
import com.waenhancer.xposed.core.wa.WaMessage
import com.waenhancer.xposed.utils.ActivityTracker
import com.waenhancer.xposed.utils.HookErrors
import java.lang.reflect.Field
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.*

internal fun View.child(key: String): View? {
    val id = resources.getIdentifier(key, "id", context.packageName)
    return if (id == 0) null else findViewById(id)
}

internal fun Context.mediaTask(work: () -> String) {
    val app = applicationContext
    CoroutineScope(Dispatchers.IO).launch {
        val result = runCatching(work).getOrElse { "Could not complete media action" }
        withContext(Dispatchers.Main) { Toast.makeText(app, result, Toast.LENGTH_LONG).show() }
    }
}

class MessageToolsHook(ctx: Context, loader: ClassLoader, settings: SharedPreferences) :
    BaseFeature(ctx, loader, settings) {
    override val name = "Message receipts and video notes"
    private val wrapperField = ConcurrentHashMap<Class<*>, Field>()
    private val wrapperMisses = ConcurrentHashMap.newKeySet<Class<*>>()
    private val hookedAdapterClasses = ConcurrentHashMap.newKeySet<Class<*>>()
    private val ticks get() = isEnabled("tick_receipt_info", false)
    private val notes get() = isEnabled("download_video_note", false)

    override fun hook() {
        if (!ticks && !notes) return
        WaMessage.init(context, classLoader)
        hookConversationAdapter()
    }

    private fun bindRow(row: ViewGroup, message: Any?) {
        val key = WaMessage.id(message)
        if (ticks) (row.child("status") as? ImageView)?.let { icon ->
            if (key != null && WaMessage.isFromMe(message) == true) {
                val isGroup = WaJid.isGroup(WaMessage.remoteJid(message))
                icon.setOnClickListener { context.mediaTask { receipts(key, isGroup) } }
                icon.setOnLongClickListener { row.performLongClick() }
            } else {
                icon.setOnClickListener(null)
                icon.isClickable = false
                icon.setOnLongClickListener(null)
                icon.isLongClickable = false
            }
        }
        val existing = row.getTag(NOTE_ACTIONS) as? VideoNoteActions
        if (!notes || key == null || message == null || WaMessage.mediaType(message) != 81) {
            existing?.clear()
            return
        }
        val camera = row.child("action_button")
        if (camera == null) {
            existing?.clear()
            return
        }
        val actions = existing ?: VideoNoteActions(row).also { row.setTag(NOTE_ACTIONS, it) }
        val showButton = isEnabled("download_video_note_button")
        val hold = !showButton || isEnabled("download_video_note_long_press", true)
        actions.bind(camera, hold, showButton) {
            context.mediaTask {
                val file = MediaFileLocator.find(message, 2, MediaFileLocator.Mode.SHALLOW) {
                    it.extension.equals("mp4", true)
                } ?: return@mediaTask "Download the video note first"
                GalleryMediaExporter.export(context, file)
                "Saved video note"
            }
        }
    }

    private companion object {
        const val NOTE_ACTIONS = 0x57414E41
    }

    private fun receipts(key: String, isGroup: Boolean): String {
        val store = MessageStore.getInstance(context)
        val db = store.database ?: return "Delivery info unavailable"
        val times = Array(3) { mutableListOf<Long>() }
        db.rawQuery("SELECT receipt_timestamp, read_timestamp, played_timestamp " +
            "FROM receipt_user WHERE message_row_id=?", arrayOf(store.getIdFromKey(key).toString())).use { c ->
            while (c.moveToNext()) for (i in times.indices) {
                c.getLong(i).takeIf { it > 0 }?.let { times[i].add(it) }
            }
        }
        val fmt = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
        return listOf("Delivered", "Read", "Played").mapIndexedNotNull { i, label ->
            times[i].maxOrNull()?.let { timestamp ->
                val count = if (isGroup) " (${times[i].size})" else ""
                "$label$count ${fmt.format(Date(timestamp))}"
            }
        }.joinToString("\n").ifEmpty { "No delivery info yet" }
    }

    private fun hookConversationAdapter() {
        XposedHelpers.findAndHookMethod(
            ListView::class.java, "setAdapter", ListAdapter::class.java,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (!ticks && !notes) return
                    val activity = ActivityTracker.getCurrentActivity() ?: return
                    if (!activity.javaClass.simpleName.contains("Conversation")) return

                    var adapter = param.args[0] as? ListAdapter ?: return
                    if (adapter is HeaderViewListAdapter) adapter = adapter.wrappedAdapter ?: return
                    if (!hookedAdapterClasses.add(adapter.javaClass)) return

                    val getView = findConcreteGetView(adapter.javaClass) ?: return
                    XposedBridge.hookMethod(getView, object : XC_MethodHook() {
                        override fun afterHookedMethod(p: MethodHookParam) {
                            val activeAdapter = p.thisObject as? ListAdapter ?: return
                            val row = p.result as? ViewGroup ?: return
                            val item = try {
                                activeAdapter.getItem(p.args[0] as Int)
                            } catch (t: Throwable) {
                                HookErrors.swallowed("MessageTools", t); null
                            }
                            val message = unwrapMessage(item)
                            bindRow(row, message)
                        }
                    })
                }
            }
        )
    }

    private fun unwrapMessage(item: Any?): Any? {
        if (item == null) return null
        if (WaMessage.isMessage(item)) return item
        val type = item.javaClass
        if (wrapperMisses.contains(type)) return null
        val cached = wrapperField[type]
        if (cached != null) {
            return try {
                cached.get(item)
            } catch (t: Throwable) {
                HookErrors.swallowed("MessageTools", t); null
            }
        }
        val messageClass = WaMessage.messageClass() ?: return null
        var current: Class<*>? = type
        while (current != null && current != Any::class.java) {
            for (field in current.declaredFields) {
                if (Modifier.isStatic(field.modifiers)) continue
                if (!messageClass.isAssignableFrom(field.type)) continue
                return try {
                    field.isAccessible = true
                    wrapperField[type] = field
                    field.get(item)
                } catch (t: Throwable) {
                    HookErrors.swallowed("MessageTools", t); null
                }
            }
            current = current.superclass
        }
        wrapperMisses.add(type)
        return null
    }

    private fun findConcreteGetView(adapterClass: Class<*>): java.lang.reflect.Method? {
        var current: Class<*>? = adapterClass
        while (current != null && current != Any::class.java) {
            try {
                val method = current.getDeclaredMethod(
                    "getView", Int::class.javaPrimitiveType, View::class.java, ViewGroup::class.java
                )
                if (!Modifier.isAbstract(method.modifiers)) {
                    method.isAccessible = true
                    return method
                }
            } catch (ignored: NoSuchMethodException) {
                // Inherited from an obfuscated base; keep walking up.
            }
            current = current.superclass
        }
        return null
    }


}
