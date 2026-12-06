package com.waenhancer.xposed.features.homescreen

import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.ClipboardManager
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.MediaController
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import com.waenhancer.app.R
import com.waenhancer.utils.ContactNameResolver
import com.waenhancer.utils.UiText
import com.waenhancer.xposed.core.db.MessageStore
import de.robv.android.xposed.XposedBridge
import java.io.File
import java.text.DateFormat
import java.util.Date

/**
 * Two actions for WhatsApp's home menu:
 *  - "Chat with a number": open a chat with any number without saving it as a contact;
 *  - "Sent view once": see the view-once photos and videos this phone sent, while WhatsApp
 *    still keeps the file. WhatsApp itself never opens your own view-once messages.
 * Nothing here changes what is sent: a view-once message stays view once for the receiver.
 */
object WaexExtraActions {
    private const val TAG = "[WAEX][ExtraActions]"
    private val main = Handler(Looper.getMainLooper())

    // ─── Chat with a number ─────────────────────────────────────────────

    /** Digits with the country code, or null when the input cannot be a phone number. */
    @JvmStatic
    fun normalizeNumber(input: String): String? {
        var digits = input.trim()
        val plus = digits.startsWith("+")
        digits = digits.filter(Char::isDigit)
        if (!plus && digits.startsWith("00")) digits = digits.drop(2)
        else if (!plus && digits.startsWith("0")) return null // a national number: the country code is missing
        return digits.takeIf { it.length in 7..15 }
    }

    @JvmStatic
    fun openNumberDialog(activity: Activity) {
        val density = activity.resources.displayMetrics.density
        val input = EditText(activity).apply {
            inputType = InputType.TYPE_CLASS_PHONE
            hint = "+421 900 123 456"
            setSingleLine()
        }
        // A number just copied from somewhere else is the usual case.
        try {
            val clip = activity.getSystemService(ClipboardManager::class.java)?.primaryClip
            val text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(activity)?.toString().orEmpty()
            if (normalizeNumber(text) != null) input.setText(text.trim())
        } catch (_: Throwable) {}
        val note = TextView(activity).apply {
            text = UiText.get(R.string.waex_ui_number_chat_note,
                "Write the number with the country code. To call, open the chat and tap the call button.")
            textSize = 12f
            alpha = 0.7f
        }
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (20 * density).toInt()
            setPadding(pad, (8 * density).toInt(), pad, 0)
            addView(input)
            addView(note)
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle(UiText.get(R.string.waex_ui_number_chat_title, "Chat with a number"))
            .setView(box)
            .setPositiveButton(UiText.get(R.string.waex_ui_number_chat_open, "Open chat"), null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                val number = normalizeNumber(input.text.toString())
                if (number == null) {
                    input.error = UiText.get(R.string.waex_ui_number_chat_invalid, "Add the country code, for example +421…")
                    return@setOnClickListener
                }
                try {
                    activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://api.whatsapp.com/send?phone=$number"))
                        .setPackage(activity.packageName))
                    dialog.dismiss()
                } catch (t: Throwable) {
                    XposedBridge.log("$TAG open chat failed: ${t.javaClass.simpleName}")
                    Toast.makeText(activity, UiText.get(R.string.waex_ui_number_chat_failed, "WhatsApp could not open this chat."), Toast.LENGTH_SHORT).show()
                }
            }
        }
        dialog.show()
    }

    // ─── Sent view once ─────────────────────────────────────────────────

    private class Sent(val jid: String, val time: Long, val video: Boolean, val file: File?)

    @JvmStatic
    fun showSentViewOnce(activity: Activity) {
        Thread({
            val items = try { loadSent(activity) } catch (t: Throwable) {
                XposedBridge.log("$TAG sent view once: ${t.javaClass.simpleName}")
                emptyList()
            }
            // One lookup per chat: the same person usually shows up many times.
            val names = HashMap<String, String>()
            val labels = items.map { s ->
                val who = names.getOrPut(s.jid) {
                    val name = try { ContactNameResolver.resolveName(activity, s.jid, null, null) } catch (_: Throwable) { null }
                    name?.takeIf { it.isNotBlank() && it != "Unknown" }
                        ?: if (s.jid.endsWith("@s.whatsapp.net")) "+" + ContactNameResolver.cleanUserPart(s.jid)
                        else ContactNameResolver.cleanUserPart(s.jid)
                }
                val what = if (s.video) UiText.get(R.string.waex_ui_video, "Video") else UiText.get(R.string.waex_ui_photo, "Photo")
                val gone = if (s.file == null) " · " + UiText.get(R.string.waex_ui_view_once_sent_gone, "no longer on this phone") else ""
                "$who\n$what · ${DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(s.time))}$gone"
            }
            main.post {
                if (activity.isFinishing || activity.isDestroyed) return@post
                val title = UiText.get(R.string.waex_ui_view_once_sent_title, "Sent view once")
                if (items.isEmpty()) {
                    AlertDialog.Builder(activity).setTitle(title)
                        .setMessage(UiText.get(R.string.waex_ui_view_once_sent_empty, "No view once photos or videos sent from this phone."))
                        .setPositiveButton(android.R.string.ok, null).show()
                    return@post
                }
                AlertDialog.Builder(activity).setTitle(title)
                    .setItems(labels.toTypedArray()) { _, which ->
                        val item = items[which]
                        val file = item.file
                        if (file == null) {
                            Toast.makeText(activity, UiText.get(R.string.waex_ui_view_once_sent_gone_long,
                                "WhatsApp no longer keeps this file on the phone."), Toast.LENGTH_SHORT).show()
                        } else {
                            showMedia(activity, file, item.video)
                        }
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
        }, "waex-sent-view-once").apply { isDaemon = true }.start()
    }

    private fun loadSent(context: Context): List<Sent> {
        val dbFile = MessageStore.findMsgstoreDbFile(context) ?: return emptyList()
        val result = ArrayList<Sent>()
        val roots = mediaRoots(context)
        SQLiteDatabase.openDatabase(dbFile.absolutePath, null,
            SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS).use { db ->
            db.rawQuery("""
                SELECT j.raw_string, m.timestamp, mm.mime_type, mm.file_path, m.message_type
                FROM message m
                JOIN message_media mm ON mm.message_row_id = m._id
                JOIN chat c ON c._id = m.chat_row_id
                JOIN jid j ON j._id = c.jid_row_id
                WHERE m.from_me = 1 AND m.message_type IN (42, 43)
                ORDER BY m.timestamp DESC LIMIT 200
            """.trimIndent(), null).use { c ->
                while (c.moveToNext()) {
                    val mime = c.getString(2).orEmpty()
                    val file = c.getString(3)?.let { fileOf(roots, it) }
                    // 43 is a view-once video; the mime type is only a fallback for odd rows.
                    val video = c.getInt(4) == 43 || mime.startsWith("video/")
                    result.add(Sent(c.getString(0) ?: continue, c.getLong(1), video, file))
                }
            }
        }
        return result
    }

    private fun mediaRoots(context: Context): List<File> {
        @Suppress("DEPRECATION")
        val storage = Environment.getExternalStorageDirectory()
        return listOf(
            File(storage, "Android/media/${context.packageName}/WhatsApp"),
            // WhatsApp Business keeps its media under its own folder name.
            File(storage, "Android/media/${context.packageName}/WhatsApp Business"),
            File(storage, "WhatsApp"),
            File(storage, "WhatsApp Business"),
            context.filesDir,
            context.cacheDir,
            MessageStore.findAccountDataDir(context)
        )
    }

    private fun fileOf(roots: List<File>, path: String): File? {
        val file = if (path.startsWith("/")) File(path) else roots.map { File(it, path) }.firstOrNull { it.exists() }
        return file?.takeIf { it.isFile && it.canRead() && it.length() > 0 }
    }

    /** A plain full-screen viewer inside WhatsApp; the file never leaves WhatsApp's folders. */
    private fun showMedia(activity: Activity, file: File, video: Boolean) {
        if (activity.isFinishing || activity.isDestroyed) return
        val dialog = Dialog(activity, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        val frame = FrameLayout(activity).apply { setBackgroundColor(Color.BLACK) }
        val match = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER)
        if (video) {
            val player = VideoView(activity)
            frame.addView(player, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
            player.setMediaController(MediaController(activity).also { it.setAnchorView(player) })
            player.setVideoPath(file.absolutePath)
            player.setOnPreparedListener { player.start() }
            dialog.setOnDismissListener { try { player.stopPlayback() } catch (_: Throwable) {} }
        } else {
            val metrics = activity.resources.displayMetrics
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            var sample = 1
            while (bounds.outWidth / (sample * 2) >= metrics.widthPixels || bounds.outHeight / (sample * 2) >= metrics.heightPixels) sample *= 2
            val bitmap = BitmapFactory.decodeFile(file.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample })
            if (bitmap == null) {
                Toast.makeText(activity, UiText.get(R.string.waex_ui_view_once_sent_gone_long,
                    "WhatsApp no longer keeps this file on the phone."), Toast.LENGTH_SHORT).show()
                return
            }
            frame.addView(ImageView(activity).apply {
                setImageBitmap(bitmap)
                scaleType = ImageView.ScaleType.FIT_CENTER
                setOnClickListener { dialog.dismiss() }
            }, match)
        }
        dialog.setContentView(frame)
        dialog.show()
    }
}
