package com.waenhancer.xposed.features.conversation

import com.waenhancer.app.R
import com.waenhancer.utils.UiText

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import android.os.SystemClock
import android.view.Menu
import android.view.MenuItem
import android.widget.Toast
import com.waenhancer.xposed.core.BaseFeature
import com.waenhancer.xposed.utils.ActivityTracker
import com.waenhancer.xposed.utils.HookErrors
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.io.File
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.Executors
import java.util.regex.Pattern

/**
 * Feature: Jump to First Message in Chat.
 *
 * Injects a menu option into WhatsApp's conversation 3-dot overflow menu.
 * When triggered, queries WhatsApp's SQLite msgstore database for the chat's earliest recorded
 * message index (sort_id & row_id) and relaunches Conversation navigation directly centered at the top.
 */
class JumpFirstMessageHook(
    context: Context,
    classLoader: ClassLoader,
    prefs: SharedPreferences
) : BaseFeature(context, classLoader, prefs) {

    override val name: String
        get() = "JumpToFirstMessage"

    companion object {
        private const val TAG = "[WAEX:JumpFirstMessage]"
        private const val PREF_KEY = "jump_to_first_message"
        private const val MENU_ITEM_ID = 0x57414559 // 'WAEY'
        private const val MENU_LABEL = "Jump to First Message"
        private val bgExecutor = Executors.newSingleThreadExecutor()
    }

    private data class FirstMessageInfo(
        val rowId: Long,
        val sortId: Long,
        val chatRowId: Long
    )

    override fun hook() {
        try {
            val conversationClass = resolveConversationClass()
            if (conversationClass != null) {
                hookConversationMenuMethods(conversationClass)
            } else {
                XposedHelpers.findAndHookMethod(
                    Activity::class.java,
                    "onCreateOptionsMenu",
                    Menu::class.java,
                    object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            val activity = param.thisObject as? Activity ?: return
                            if (!isConversationActivity(activity)) return
                            val menu = param.args[0] as? Menu ?: return
                            injectJumpMenuItem(activity, menu)
                        }
                    }
                )
            }
        } catch (t: Throwable) {
            XposedBridge.log("$TAG Installation error: ${t.message}")
        }
    }

    private fun resolveConversationClass(): Class<*>? {
        return try {
            classLoader.loadClass("com.whatsapp.Conversation")
        } catch (ignored: Throwable) {
            null
        }
    }

    private fun hookConversationMenuMethods(conversationClass: Class<*>) {
        var hooked = false
        for (m in conversationClass.declaredMethods) {
            val parameterTypes = m.parameterTypes
            if (parameterTypes.size == 1 && parameterTypes[0] == Menu::class.java) {
                try {
                    XposedBridge.hookMethod(m, object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            val activity = param.thisObject as? Activity ?: return
                            val menu = param.args[0] as? Menu ?: return
                            injectJumpMenuItem(activity, menu)
                        }
                    })
                    hooked = true
                } catch (ignored: Throwable) { HookErrors.swallowed("JumpFirstMessageHook", ignored) }
            }
        }

        if (!hooked) {
            XposedHelpers.findAndHookMethod(
                conversationClass,
                "onCreateOptionsMenu",
                Menu::class.java,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val activity = param.thisObject as? Activity ?: return
                        val menu = param.args[0] as? Menu ?: return
                        injectJumpMenuItem(activity, menu)
                    }
                }
            )
        }
    }

    private fun injectJumpMenuItem(activity: Activity, menu: Menu) {
        if (!isEnabled(PREF_KEY, false)) return

        if (menu.findItem(MENU_ITEM_ID) != null) return

        val menuItem = menu.add(Menu.NONE, MENU_ITEM_ID, Menu.NONE, UiText.get(R.string.feat_jump_to_first_message_title, MENU_LABEL))
        menuItem.setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER)
        menuItem.setOnMenuItemClickListener {
            val chatJid = extractChatJidFromActivity(activity)
            if (chatJid.isNullOrEmpty()) {
                Toast.makeText(activity, UiText.get(R.string.waex_ui_unable_to_determine_chat_jid, "Unable to determine chat JID"), Toast.LENGTH_SHORT).show()
                return@setOnMenuItemClickListener true
            }

            bgExecutor.execute {
                val firstMsg = queryFirstMessage(activity, chatJid)
                if (firstMsg == null) {
                    activity.runOnUiThread {
                        Toast.makeText(activity, UiText.get(R.string.waex_ui_no_message_history_found, "No message history found"), Toast.LENGTH_SHORT).show()
                    }
                    return@execute
                }

                activity.runOnUiThread {
                    navigateToFirstMessage(activity, chatJid, firstMsg)
                }
            }
            true
        }
    }

    private fun navigateToFirstMessage(activity: Activity, chatJid: String, msgInfo: FirstMessageInfo) {
        val target = Intent().setComponent(activity.componentName)
        target.flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NO_ANIMATION or Intent.FLAG_ACTIVITY_NEW_TASK
        target.putExtras(android.os.Bundle().apply {
            putLong("sort_id", msgInfo.sortId)
            putLong("row_id", msgInfo.rowId)
            putString("jid", chatJid)
            putInt("mat_entry_point", 64)
            putLong("start_t", SystemClock.uptimeMillis())
        })
        runCatching {
            val options = android.app.ActivityOptions.makeCustomAnimation(activity, 0, 0)
            activity.startActivity(target, options.toBundle())
        }.onFailure { HookErrors.swallowed("JumpFirstMessageHook", it) }
    }

    private fun queryFirstMessage(ctx: Context, rawJid: String): FirstMessageInfo? {
        val file = File(ctx.filesDir.parentFile, "databases/msgstore.db")
        if (!file.isFile) return null
        return runCatching {
            SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                val ids = linkedSetOf<String>()
                db.query("jid", arrayOf("_id"), "raw_string = ? OR user = ?", arrayOf(rawJid, rawJid),
                    null, null, null).use { matches ->
                    while (matches.moveToNext()) ids.add(matches.getString(0))
                }
                if (ids.isEmpty()) return null
                // Older databases have no alias table. A direct match is sufficient in that case.
                val direct = ids.toTypedArray()
                val args = direct.joinToString { "?" }
                try {
                    db.query("jid_map", arrayOf("jid_row_id", "lid_row_id"),
                        "jid_row_id IN ($args) OR lid_row_id IN ($args)", direct + direct,
                        null, null, null).use { aliases ->
                        while (aliases.moveToNext()) {
                            aliases.getString(0)?.let(ids::add)
                            aliases.getString(1)?.let(ids::add)
                        }
                    }
                } catch (_: android.database.sqlite.SQLiteException) {
                    // Use the IDs already resolved above.
                }
                val chats = "SELECT _id FROM chat WHERE jid_row_id IN (${ids.joinToString { "?" }})"
                db.query("message", arrayOf("_id", "sort_id", "chat_row_id"),
                    "chat_row_id IN ($chats)", ids.toTypedArray(), null, null, "sort_id, _id", "1")
                    .use { row ->
                        if (row.moveToNext()) FirstMessageInfo(row.getLong(0), row.getLong(1), row.getLong(2))
                        else null
                    }
            }
        }.onFailure { HookErrors.swallowed("JumpFirstMessageHook", it) }.getOrNull()
    }

    private fun extractChatJidFromActivity(activity: Activity): String? {
        // 1. Intent string extras
        activity.intent?.getStringExtra("jid")?.let { if (it.isNotEmpty()) return it }
        activity.intent?.getStringExtra("chat_jid")?.let { if (it.isNotEmpty()) return it }

        // 2. Intent parcelable extra
        activity.intent?.extras?.let { bundle ->
            for (key in bundle.keySet()) {
                val value = bundle.get(key)
                if (value != null) {
                    val s = value.toString()
                    if (s.contains("@s.whatsapp.net") || s.contains("@g.us") || s.contains("@lid")) {
                        return s.substringAfter("rawString=").substringBefore(")").substringBefore(" ")
                    }
                }
            }
        }

        // 3. Activity fields
        try {
            var curr: Class<*>? = activity.javaClass
            while (curr != null && curr != Any::class.java) {
                for (f in curr.declaredFields) {
                    f.isAccessible = true
                    val obj = f.get(activity) ?: continue
                    val str = obj.toString()
                    if (str.endsWith("@s.whatsapp.net") || str.endsWith("@g.us") || str.endsWith("@lid")) {
                        return str
                    }
                    if (str.contains("@s.whatsapp.net") || str.contains("@g.us") || str.contains("@lid")) {
                        val matcher = Pattern.compile("([a-zA-Z0-9._-]+@(s\\.whatsapp\\.net|g\\.us|lid))").matcher(str)
                        if (matcher.find()) {
                            return matcher.group(1)
                        }
                    }
                }
                curr = curr.superclass
            }
        } catch (ignored: Throwable) { HookErrors.swallowed("JumpFirstMessageHook", ignored) }

        return null
    }

    private fun isConversationActivity(activity: Activity): Boolean {
        val name = activity.javaClass.name
        return name.contains("Conversation") || name.contains("ChatActivity")
    }

}
