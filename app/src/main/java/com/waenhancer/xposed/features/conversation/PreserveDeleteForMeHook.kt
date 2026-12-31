package com.waenhancer.xposed.features.conversation

import android.content.Context
import android.content.DialogInterface
import android.widget.CheckBox
import android.content.SharedPreferences
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import com.waenhancer.xposed.bridge.client.HookProviderIpc
import android.os.Bundle
import android.os.SystemClock
import com.waenhancer.xposed.core.BaseFeature
import com.waenhancer.xposed.core.devkit.DexSearchEngine
import com.waenhancer.xposed.utils.HookErrors
import com.waenhancer.xposed.utils.HostFields
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import org.luckypray.dexkit.query.FindMethod
import org.luckypray.dexkit.query.enums.StringMatchType
import org.luckypray.dexkit.query.matchers.MethodMatcher
import java.io.File
import java.lang.reflect.Method
import java.lang.reflect.Field
import java.util.Collections
import java.util.IdentityHashMap
import com.waenhancer.xposed.core.db.MessageStore
import com.waenhancer.licensing.features.vault.VaultMedia
import com.waenhancer.xposed.core.wa.WaMessage
import java.lang.reflect.Modifier
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import org.luckypray.dexkit.DexKitBridge

/**
 * Feature: Preserve "Delete For Me" Messages.
 *
 * Intercepts message deletion requests when the user clicks "Delete For Me".
 * Resolves contact display names, sender names, & group subjects from WhatsApp's wa.db & msgstore.db,
 * copies the message to the Manager App vault, then allows WhatsApp to delete its own row.
 */
class PreserveDeleteForMeHook(
    context: Context,
    classLoader: ClassLoader,
    prefs: SharedPreferences
) : BaseFeature(context, classLoader, prefs) {

    override val name: String
        get() = "PreserveDeleteForMe"

    companion object {
        private const val TAG = "[WAEX:PreserveDeleteForMe]"
        private const val PREF_KEY = "preserve_delete_for_me"

        // A nested method invocation must not clear its caller's Delete-for-me scope.
        // Track qualifying invocations by identity: Xposed calls afterHookedMethod even
        // when that invocation's beforeHookedMethod decided not to enter the scope.
        private val deleteForMeScope = ThreadLocal<MutableSet<XC_MethodHook.MethodHookParam>>()
        private val queuedIds = ThreadLocal<MutableSet<String>>()
        private val preservationWarningLock = Any()
        private var lastPreservationWarningAtElapsed = -1L
        private const val PRESERVATION_WARNING_INTERVAL_MS = 30_000L
        private val preservationExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "WAEX-PreserveDeleteForMe").apply { isDaemon = true }
        }

        /** Lets other database hooks distinguish a local Delete-for-me from a remote revoke. */
        @JvmStatic
        fun isDeleteForMeInProgress(): Boolean = deleteForMeScope.get()?.isNotEmpty() == true

        private fun enterDeleteForMeScope(param: XC_MethodHook.MethodHookParam) {
            val active = deleteForMeScope.get() ?: Collections.newSetFromMap(
                IdentityHashMap<XC_MethodHook.MethodHookParam, Boolean>()
            ).also(deleteForMeScope::set)
            active.add(param)
            if (queuedIds.get() == null) queuedIds.set(mutableSetOf())
        }

        private fun leaveDeleteForMeScope(param: XC_MethodHook.MethodHookParam) {
            val active = deleteForMeScope.get() ?: return
            if (active.remove(param) && active.isEmpty()) {
                deleteForMeScope.remove()
                queuedIds.remove()
            }
        }
    }

    private val failures = AtomicInteger()

    private fun reportFailure(stage: String) {
        val count = failures.incrementAndGet()
        if (count == 1 || count % 50 == 0) XposedBridge.log("$TAG $stage (failures=$count)")
    }

    override fun hook() {
        runCatching { WaMessage.init(context, classLoader) }.onFailure { reportFailure("message contract unavailable") }
        val primary = resolveDeleteForMeMethod()
        val methods = listOfNotNull(primary, resolveStoreDelete()).distinct()
        val selectionAction = primary?.takeIf { it.name == "run" || it.name == "onClick" }
        val installed = methods.filter { method ->
            runCatching {
                XposedBridge.hookMethod(method, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (!isEnabled(PREF_KEY, false)) return
                        // A selection callback only qualifies when its selection matches actual rows.
                        if (method == selectionAction) {
                            val outer = isDeleteForMeInProgress()
                            if (!outer) queuedIds.set(mutableSetOf())
                            if (!captureRunnableMessages(param.thisObject)) {
                                if (!outer) queuedIds.remove()
                                return
                            }
                            enterDeleteForMeScope(param)
                        } else {
                            enterDeleteForMeScope(param)
                            val keys = param.args.flatMap { selection(it) }.distinctBy { it.id }
                            if (keys.isNotEmpty()) captureKeys(keys)
                        }
                    }

                    override fun afterHookedMethod(param: MethodHookParam) {
                        leaveDeleteForMeScope(param)
                    }
                })
            }.onFailure { reportFailure("delete callback registration failed") }.isSuccess
        }
        check(installed.isNotEmpty()) { "Delete for Me action not resolved on this WhatsApp build" }
        val sqlHooks = listOf("delete", "execSQL").count { operation ->
            runCatching { hookDatabaseDeleteForMe(operation) }.getOrDefault(false)
        }
        check(sqlHooks > 0 || selectionAction in installed) { "Delete for Me SQL hooks unavailable" }
        XposedBridge.log("$TAG installed actions=${installed.size} sql=$sqlHooks")
    }

    // Only a confirmed local action may open this scope. Never archive unrelated cleanup,
    // expiry, remote revokes or whole-table clears simply because they use the same database.
    private val deleteSql = Regex(
        """(?is)^\s*DELETE\s+FROM\s+(?:main\.)?(?:message|\x60message\x60|"message"|\[message])\s+WHERE\s+([^;]+);?\s*$"""
    )

    private fun hookDatabaseDeleteForMe(operation: String): Boolean =
        XposedBridge.hookAllMethods(SQLiteDatabase::class.java, operation, object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                if (!isDeleteForMeInProgress() || !isEnabled(PREF_KEY, false)) return
                val db = param.thisObject as? SQLiteDatabase ?: return
                val first = param.args.firstOrNull() as? String ?: return
                val where = if (operation == "delete") {
                    if (!first.equals("message", true)) return
                    param.args.getOrNull(1) as? String ?: return
                } else deleteSql.matchEntire(first)?.groupValues?.get(1) ?: return
                if (where.isBlank()) return
                val bindings = param.args.getOrNull(if (operation == "delete") 2 else 1) as? Array<*>
                val args = bindings?.map {
                    if (it !is String && it !is Number) return
                    it.toString()
                }?.toTypedArray() ?: emptyArray()
                try {
                    if (File(db.path).canonicalFile != activeDatabase()?.canonicalFile) return
                    db.rawQuery("SELECT ${projection(db)} FROM message WHERE $where", args).use { rows ->
                        while (rows.moveToNext()) captureRow(db, rows, null)
                    }
                } catch (_: Throwable) { reportFailure("SQL capture failed") }
            }
        }).isNotEmpty()

    private fun activeDatabase(): File? {
        val account = MessageStore.findAccountDataDir(context)
        // Never fall back from a secondary account to another account's msgstore.
        if (account.parentFile?.name == "accounts") {
            return File(account, "databases/msgstore.db").takeIf { it.isFile && it.canRead() }
        }
        return MessageStore.findMsgstoreDbFile(context)
    }

    private fun projection(db: SQLiteDatabase): String {
        val columns = mutableSetOf<String>()
        db.rawQuery("PRAGMA table_info(message)", null).use { c ->
            while (c.moveToNext()) columns.add(c.getString(1))
        }
        val text = if ("text_data" in columns) "text_data" else "NULL"
        val sender = if ("sender_jid_row_id" in columns) "sender_jid_row_id" else "0"
        return "_id,key_id,chat_row_id,from_me,message_type,$text,timestamp,$sender"
    }

    private fun captureRow(db: SQLiteDatabase, cursor: Cursor, key: SelectedMessageKey?): Boolean {
        val id = cursor.getString(1)?.takeIf { it.isNotBlank() } ?: return false
        if (cursor.getInt(4) == 15) return false
        if (queuedIds.get()?.contains(id) == true) return true
        val chatRowId = cursor.getLong(2)
        val fromMe = cursor.getInt(3) == 1
        val raw = resolveChatJid(db, chatRowId)
        val jid = raw.takeIf { '@' in it } ?: key?.chatJid?.takeIf { '@' in it } ?: raw
        if (jid == "status@broadcast") return false
        val group = jid.endsWith("@g.us")
        val chat = resolveChatDisplayName(context, db, chatRowId, jid)
        val sender = when {
            fromMe -> "You"
            group -> resolveSenderDisplayName(context, db, cursor.getLong(7), chat)
            else -> chat
        }
        val originalText = cursor.getString(5).orEmpty()
        val text = originalText.ifBlank {
            when (cursor.getInt(4)) {
                1 -> "[Photo]"
                2 -> "[Audio]"
                3 -> "[Video]"
                9 -> "[Document]"
                13 -> "[GIF]"
                20 -> "[Sticker]"
                81 -> "[Video note]"
                else -> originalText
            }
        }
        val attachment = VaultMedia.capture(context, prefs, db, cursor.getLong(0), cursor.getInt(4))
        val queued = if (attachment == null) {
            dispatchToManagerApp(jid, chat, sender, id, text, cursor.getLong(6), fromMe, group)
        } else {
            dispatchToManagerApp(jid, chat, sender, id, text, cursor.getLong(6), fromMe, group, attachment)
        }
        if (queued) {
            queuedIds.get()?.add(id)
        } else warnPreservationUnconfirmed()
        return true
    }

    private fun resolveChatJid(db: SQLiteDatabase, chatRowId: Long): String {
        if (chatRowId <= 0) return "Unknown"
        try {
            val sql = "SELECT raw_string FROM jid WHERE _id = (SELECT jid_row_id FROM chat WHERE _id = ?)"
            db.rawQuery(sql, arrayOf(chatRowId.toString())).use { cursor ->
                if (cursor != null && cursor.moveToFirst()) {
                    val raw = cursor.getString(0)
                    if (!raw.isNullOrEmpty()) return raw
                }
            }
        } catch (ignored: Throwable) { HookErrors.swallowed("PreserveDeleteForMeHook", ignored) }
        return "chat_$chatRowId"
    }

    private fun resolveSenderDisplayName(
        ctx: Context,
        msgstoreDb: SQLiteDatabase,
        senderJidRowId: Long,
        fallback: String
    ): String {
        if (senderJidRowId <= 0) return fallback
        try {
            var rawJid = ""
            var userPart = ""
            msgstoreDb.rawQuery("SELECT raw_string, user FROM jid WHERE _id = ?", arrayOf(senderJidRowId.toString())).use { cursor ->
                if (cursor != null && cursor.moveToFirst()) {
                    rawJid = cursor.getString(0) ?: ""
                    userPart = cursor.getString(1) ?: ""
                }
            }
            if (rawJid.isNotBlank()) {
                val resolved = resolveUserDisplayName(ctx, msgstoreDb, rawJid, userPart)
                if (resolved.isNotBlank()) return resolved
            }
        } catch (ignored: Throwable) { HookErrors.swallowed("PreserveDeleteForMeHook", ignored) }
        return fallback
    }

    private fun resolveChatDisplayName(
        ctx: Context,
        msgstoreDb: SQLiteDatabase,
        chatRowId: Long,
        rawJid: String
    ): String {
        // 1. If group chat, get subject from chat table in msgstore.db
        try {
            msgstoreDb.rawQuery("SELECT subject FROM chat WHERE _id = ?", arrayOf(chatRowId.toString())).use { cursor ->
                if (cursor != null && cursor.moveToFirst()) {
                    val subject = cursor.getString(0)
                    if (!subject.isNullOrBlank()) return subject
                }
            }
        } catch (ignored: Throwable) { HookErrors.swallowed("PreserveDeleteForMeHook", ignored) }

        val userPart = rawJid.substringBefore("@")
        return resolveUserDisplayName(ctx, msgstoreDb, rawJid, userPart)
    }

    private fun resolveUserDisplayName(
        ctx: Context,
        msgstoreDb: SQLiteDatabase,
        rawJid: String,
        userPart: String
    ): String {
        var resolvedPhoneJid: String? = null
        var resolvedPhoneUser: String? = null
        val cleanJid = if (rawJid.contains("@")) rawJid else "$rawJid@lid"

        // 1. Check jid_map in msgstore.db (LID -> Phone JID)
        try {
            val resolvePhoneSql = """
                SELECT j2.raw_string, j2.user 
                FROM jid_map jm
                JOIN jid j1 ON jm.lid_row_id = j1._id
                JOIN jid j2 ON jm.jid_row_id = j2._id
                WHERE j1.raw_string = ? OR j1.user = ?
            """.trimIndent()
            msgstoreDb.rawQuery(resolvePhoneSql, arrayOf(cleanJid, userPart)).use { cursor ->
                if (cursor != null && cursor.moveToFirst()) {
                    resolvedPhoneJid = cursor.getString(0)
                    resolvedPhoneUser = cursor.getString(1)
                }
            }
        } catch (ignored: Throwable) { HookErrors.swallowed("PreserveDeleteForMeHook", ignored) }

        // 2. Query wa.db (wa_contacts table)
        try {
            val waDbFile = File(File(msgstoreDb.path).parentFile, "wa.db")
            if (waDbFile.exists()) {
                SQLiteDatabase.openDatabase(waDbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { waDb ->
                    val querySql = "SELECT display_name, wa_name, sort_name, number FROM wa_contacts WHERE jid = ? OR jid = ? OR number = ? OR number = ? OR number LIKE ?"
                    val params = arrayOf(
                        rawJid,
                        resolvedPhoneJid ?: "",
                        userPart,
                        resolvedPhoneUser ?: "",
                        "%${resolvedPhoneUser ?: userPart}%"
                    )
                    waDb.rawQuery(querySql, params).use { cursor ->
                        if (cursor != null && cursor.moveToFirst()) {
                            val displayName = cursor.getString(0)
                            val waName = cursor.getString(1)
                            val sortName = cursor.getString(2)
                            val number = cursor.getString(3)

                            if (!displayName.isNullOrBlank() && !displayName.all { it.isDigit() }) return displayName
                            if (!waName.isNullOrBlank() && !waName.all { it.isDigit() }) return waName
                            if (!sortName.isNullOrBlank() && !sortName.all { it.isDigit() }) return sortName
                            if (!displayName.isNullOrBlank()) return displayName
                            if (!number.isNullOrBlank()) return "+$number"
                        }
                    }
                }
            }
        } catch (ignored: Throwable) { HookErrors.swallowed("PreserveDeleteForMeHook", ignored) }

        // 3. Check verified business names in wa.db
        try {
            val waDbFile = File(File(msgstoreDb.path).parentFile, "wa.db")
            if (waDbFile.exists()) {
                SQLiteDatabase.openDatabase(waDbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { waDb ->
                    waDb.rawQuery("SELECT verified_name FROM wa_vnames WHERE jid = ? OR jid = ?", arrayOf(rawJid, resolvedPhoneJid ?: "")).use { cursor ->
                        if (cursor != null && cursor.moveToFirst()) {
                            val vname = cursor.getString(0)
                            if (!vname.isNullOrBlank()) return vname
                        }
                    }
                }
            }
        } catch (ignored: Throwable) { HookErrors.swallowed("PreserveDeleteForMeHook", ignored) }

        if (!resolvedPhoneUser.isNullOrBlank()) {
            return "+$resolvedPhoneUser"
        }

        return if (userPart.all { it.isDigit() } && userPart.length in 10..15) {
            "+$userPart"
        } else {
            userPart
        }
    }

    private fun warnPreservationUnconfirmed() {
        synchronized(preservationWarningLock) {
            val now = SystemClock.elapsedRealtime()
            val previous = lastPreservationWarningAtElapsed
            if (previous >= 0L && now >= previous &&
                now - previous < PRESERVATION_WARNING_INTERVAL_MS) return
            lastPreservationWarningAtElapsed = now
        }
        // An old provider may have saved the message but returned no receipt.
        // Do not claim loss, expose its payload, or flood the log for a batch.
        XposedBridge.log("$TAG Message preservation was not confirmed by the manager")
    }

    private fun dispatchToManagerApp(
        jid: String, chatName: String, senderName: String, msgId: String,
        text: String, timestamp: Long, fromMe: Boolean, isGroup: Boolean
    ): Boolean = dispatchToManagerApp(jid, chatName, senderName, msgId, text, timestamp, fromMe, isGroup, null)

    private fun dispatchToManagerApp(
        jid: String,
        chatName: String,
        senderName: String,
        msgId: String,
        text: String,
        timestamp: Long,
        fromMe: Boolean,
        isGroup: Boolean,
        attachment: VaultMedia.Pending?
    ): Boolean {
        return try {
            val bundle = Bundle().apply {
                putString("jid", jid)
                putString("name", chatName)
                putString("senderName", senderName)
                putString("msgId", msgId)
                putString("text", text)
                putLong("timestamp", timestamp)
                putBoolean("fromMe", fromMe)
                putBoolean("isGroup", isGroup)
                attachment?.attach(this)
            }
            // This runs inside WhatsApp's delete path. Do not wait for the manager process or its
            // SQLite write; all metadata needed for preservation is already in the bundle.
            preservationExecutor.execute {
                try {
                    for (attempt in 0..2) {
                        val response = try {
                            HookProviderIpc.call(context, "record_preserved_message", null, bundle)
                        } catch (_: HookProviderIpc.ProviderUnavailableException) {
                            if (attempt == 2) break
                            SystemClock.sleep(100L shl attempt)
                            continue
                        } catch (_: Throwable) { null }
                        if (response?.getBoolean("success", false) == true) {
                            if (attachment != null && !attachment.confirmed(response))
                                reportFailure("attachment not confirmed")
                            return@execute
                        }
                        // An ambiguous response may be a committed write from an older manager.
                        if (response?.containsKey("success") != true || attempt == 2) break
                        SystemClock.sleep(100L shl attempt)
                    }
                    warnPreservationUnconfirmed()
                } finally { attachment?.close() }
            }
            true
        } catch (_: Throwable) {
            attachment?.close()
            false
        }
    }

    private fun resolveDeleteForMeMethod(): Method? = runCatching {
        DexSearchEngine.getInstance().findMethodWithCache(context, classLoader,
            "waex_delete_for_me_method_v8") { bridge, loader ->
            runCatching { resolveCurrentDeleteForMeRunnable(bridge, loader) }
                .onFailure { reportFailure("delete worker lookup failed") }
                .getOrNull() ?: resolveLocalDeleteClick(bridge, loader)
        }
    }.getOrNull()

    // Some builds inline or wrap the worker. Both delete buttons write this preference,
    // but only the local listener captures the live checkbox alongside the selection.
    private fun resolveLocalDeleteClick(bridge: DexKitBridge, loader: ClassLoader): Method? =
        bridge.findMethod(FindMethod.create().matcher(
            MethodMatcher.create().addUsingString("pref_delete_media", StringMatchType.Equals)
        )).filter {
            it.name == "onClick" && it.paramTypeNames == listOf("android.content.DialogInterface", "int") &&
                it.returnTypeName == "void"
        }.mapNotNull { runCatching { it.getMethodInstance(loader) }.getOrNull() }
            .filter(::isLocalDeleteListener)
            .distinct().singleOrNull()

    private fun isLocalDeleteListener(method: Method): Boolean {
        val owner = method.declaringClass
        if (!DialogInterface.OnClickListener::class.java.isAssignableFrom(owner)) return false
        val fields = owner.declaredFields.filterNot { Modifier.isStatic(it.modifiers) }
        return fields.any { CheckBox::class.java.isAssignableFrom(it.type) } &&
            fields.count { Collection::class.java.isAssignableFrom(it.type) } == 1
    }

    // This entry point can be called on a different worker than the dialog Runnable.
    private fun resolveStoreDelete(): Method? = runCatching {
        DexSearchEngine.getInstance().findMethodWithCache(context, classLoader,
            "waex_local_store_delete_v1") { bridge, loader ->
            listOf("CoreMessageStore/deleteMessageForMe", "msgstore/delete-for-me").firstNotNullOfOrNull { anchor ->
                bridge.findMethod(FindMethod.create().matcher(
                    MethodMatcher.create().addUsingString(anchor, StringMatchType.Contains)
                )).filter { it.isMethod && it.name != "run" }.singleOrNull()?.getMethodInstance(loader)
            }
        }
    }.getOrNull()

    private fun resolveCurrentDeleteForMeRunnable(
        bridge: DexKitBridge,
        loader: ClassLoader
    ): Method? {
        val deleteDialogAnchors = bridge.findMethod(
            FindMethod.create().matcher(
                MethodMatcher.create().addUsingString(
                    "DeleteMessagesDialog/getSampleMessageForMediaType/multi chat jid delete",
                    StringMatchType.Equals
                )
            )
        )
        val listeners = deleteDialogAnchors.flatMap { it.declaredClass?.methods.orEmpty() }
            .filter { builder ->
                val types = builder.paramTypeNames
                types.any(::selectionType) && "boolean" in types && types.size >= 4
            }.flatMap { it.invokes }
            .filter { ctor ->
                ctor.isConstructor && ctor.paramTypeNames.any(::selectionType) &&
                    ctor.declaredClass?.interfaces?.any {
                        it.name == "android.content.DialogInterface\$OnClickListener"
                    } == true
            }
        // Some layouts omit the media checkbox. Accept only an unambiguous listener there.
        val confirmed = listeners.filter { "android.widget.CheckBox" in it.paramTypeNames }.ifEmpty {
            listeners.takeIf { list -> list.map { it.className }.distinct().size == 1 }.orEmpty()
        }
        val candidates = confirmed.flatMap { it.declaredClass?.methods.orEmpty() }
            .filter { it.name == "onClick" && it.paramTypeNames == listOf("android.content.DialogInterface", "int") }
            .flatMap { it.invokes }
            .filter { it.isConstructor && it.declaredClass?.interfaces?.any { iface ->
                iface.name == "java.lang.Runnable"
            } == true }
        val selected = candidates.filter { it.paramTypeNames.any(::selectionType) }.ifEmpty {
            if (confirmed.any { "android.widget.CheckBox" in it.paramTypeNames }) candidates else emptyList()
        }
        return selected.flatMap { it.declaredClass?.methods.orEmpty() }
            .filter { it.name == "run" && it.paramCount == 0 && it.returnTypeName == "void" }
            .mapNotNull { runCatching { it.getMethodInstance(loader) }.getOrNull() }
            .distinct().singleOrNull()
    }

    private fun selectionType(name: String) = name in setOf(
        "java.util.Set", "java.util.List", "java.util.Collection", "java.util.HashSet", "java.util.ArrayList"
    )

    private fun selection(value: Any?): List<SelectedMessageKey> = when (value) {
        is Collection<*> -> value.mapNotNull(::extractMessageKey)
        is Array<*> -> value.mapNotNull(::extractMessageKey)
        else -> listOfNotNull(value?.takeIf { WaMessage.key(it) != null }?.let(::extractMessageKey))
    }

    private fun captureRunnableMessages(instance: Any?): Boolean {
        if (instance == null) return false
        return try {
            val keys = allInstanceFields(instance.javaClass)
                .filterNot { Modifier.isStatic(it.modifiers) || it.type.isPrimitive }
                .mapNotNull { runCatching { it.get(instance) }.getOrNull() }
                .filter { it is Collection<*> || it is Array<*> }
                .flatMap { selection(it).asSequence() }
                .distinctBy { it.id }.toList()
            if (keys.isEmpty()) return false
            captureKeys(keys)
        } catch (_: Throwable) {
            reportFailure("selection unavailable")
            false
        }
    }

    private fun captureKeys(keys: List<SelectedMessageKey>): Boolean {
        var recognized = 0
        try {
            val file = activeDatabase() ?: run {
                reportFailure("active msgstore unavailable")
                return false
            }
            SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                val columns = projection(db)
                for (key in keys) {
                    try {
                        db.rawQuery("SELECT $columns FROM message WHERE key_id = ? LIMIT 1",
                            arrayOf(key.id)).use { c ->
                            if (c.moveToFirst() && captureRow(db, c, key)) recognized++
                        }
                    } catch (_: Throwable) { reportFailure("selected row unavailable") }
                }
            }
        } catch (_: Throwable) { reportFailure("selected message lookup failed") }
        if (recognized < keys.size) reportFailure("incomplete selection")
        return recognized > 0
    }

    private data class SelectedMessageKey(
        val id: String,
        val chatJid: String
    )

    private fun extractMessageKey(message: Any?): SelectedMessageKey? {
        if (message == null) return null
        return try {
            WaMessage.id(message)?.takeIf { it.isNotBlank() }?.let {
                return SelectedMessageKey(it, WaMessage.remoteJid(message).orEmpty())
            }
            val key = if (looksLikeMessageKey(message)) message else allInstanceFields(message.javaClass)
                .filterNot { Modifier.isStatic(it.modifiers) || it.type.isPrimitive || it.type == String::class.java }
                .mapNotNull { field -> runCatching { field.get(message) }.getOrNull() }
                .firstOrNull(::looksLikeMessageKey) ?: return null
            val fields = HostFields.declared(key.javaClass).filterNot { Modifier.isStatic(it.modifiers) }
            val id = fields.singleOrNull { it.type == String::class.java }
                ?.get(key) as? String ?: return null
            val jid = fields.firstOrNull {
                !it.type.isPrimitive && it.type != String::class.java
            }?.get(key)?.toString().orEmpty()
            SelectedMessageKey(id, jid)
        } catch (_: Throwable) {
            null
        }
    }

    private fun allInstanceFields(type: Class<*>): Sequence<Field> = sequence {
        var current: Class<*>? = type
        while (current != null && current != Any::class.java) {
            yieldAll(HostFields.declared(current).asSequence())
            current = current.superclass
        }
    }

    private fun looksLikeMessageKey(candidate: Any): Boolean {
        val fields = HostFields.declared(candidate.javaClass).filterNot { Modifier.isStatic(it.modifiers) }
        return fields.count { it.type == String::class.java } == 1 &&
            fields.count { it.type == Boolean::class.javaPrimitiveType } == 1 &&
            fields.any { !it.type.isPrimitive && it.type != String::class.java }
    }
}
