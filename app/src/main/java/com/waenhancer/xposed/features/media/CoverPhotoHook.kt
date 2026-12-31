package com.waenhancer.xposed.features.media

import android.content.Context
import android.content.SharedPreferences
import com.waenhancer.xposed.core.BaseFeature
import com.waenhancer.app.R
import com.waenhancer.utils.UiText
import com.waenhancer.xposed.core.components.WaexBottomSheet
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.widget.ImageView
import com.waenhancer.xposed.utils.ActivityTracker
import java.io.File
import android.database.sqlite.SQLiteDatabase
import com.waenhancer.xposed.core.db.MessageStore
import com.waenhancer.xposed.core.wa.WaJid
import java.net.URL
import javax.net.ssl.HttpsURLConnection

class CoverPhotoHook(ctx: Context, loader: ClassLoader, settings: SharedPreferences) :
    BaseFeature(ctx, loader, settings) {
    override val name = "Cover photo download"

    private fun saveOriginal(jid: String, tmp: File) {
        val db = File(MessageStore.findAccountDataDir(context), "databases/wa.db")
        val aliases = WaJid.aliases(context, jid)
        val url = SQLiteDatabase.openDatabase(db.path, null, SQLiteDatabase.OPEN_READONLY).use {
            val params = aliases.joinToString(",") { "?" }
            it.rawQuery("SELECT cover_photo_url FROM wa_biz_profiles WHERE jid IN ($params) " +
                "AND cover_photo_url != '' LIMIT 1", aliases.toTypedArray()).use { cursor ->
                check(cursor.moveToFirst())
                URL(cursor.getString(0))
            }
        }
        require(url.protocol == "https" && listOf(".whatsapp.net", ".fbcdn.net", ".whatsapp.com")
            .any { url.host.endsWith(it, ignoreCase = true) })
        val connection = url.openConnection() as HttpsURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 8000
            connection.readTimeout = 8000
            check(connection.responseCode == 200 && connection.contentType?.startsWith("image/") == true)
            connection.inputStream.use { input ->
                tmp.outputStream().use { out ->
                    val buffer = ByteArray(16384)
                    var bytes = 0
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        bytes += n
                        check(bytes <= 16 * 1024 * 1024)
                        out.write(buffer, 0, n)
                    }
                }
            }
        } finally {
            connection.disconnect()
        }
        GalleryMediaExporter.export(context, tmp)
    }

    override fun hook() {
        if (!isEnabled("download_cover_photo")) return
        ActivityTracker.addListener { activity ->
            if (activity.javaClass.simpleName !in setOf("ContactInfoActivity", "ViewCoverPhotoActivity"))
                return@addListener
            val image = activity.window.decorView.child("picture") as? ImageView ?: return@addListener
            image.setOnLongClickListener {
                val bitmap = (image.drawable as? BitmapDrawable)?.bitmap ?: return@setOnLongClickListener false
                val jid = runCatching {
                    val getter = activity.javaClass.declaredMethods.firstOrNull {
                        it.parameterTypes.isEmpty() && it.returnType.name.endsWith(".jid.UserJid")
                    } ?: return@runCatching null
                    getter.isAccessible = true
                    WaJid.raw(getter.invoke(activity))
                }.getOrNull()
                WaexBottomSheet(activity)
                    .setTitle(UiText.get(R.string.cover_photo_save_title, "Save cover photo?"))
                    .setMessage(UiText.get(R.string.cover_photo_save_message,
                        "If the original is unavailable, the displayed image will be saved to your gallery."))
                    .setView(ImageView(activity).apply {
                        adjustViewBounds = true
                        maxHeight = (160 * resources.displayMetrics.density).toInt()
                        scaleType = ImageView.ScaleType.FIT_CENTER
                        setImageBitmap(bitmap)
                    })
                    .setNegativeButton(UiText.get(R.string.action_cancel, "Cancel"), null)
                    .setPositiveButton(UiText.get(R.string.action_save, "Save")) { _, _ ->
                        context.mediaTask {
                            val tmp = File.createTempFile("cover", ".jpg", context.cacheDir)
                            try {
                                if (jid != null && runCatching { saveOriginal(jid, tmp) }.isSuccess)
                                    return@mediaTask "Original cover photo saved"
                                tmp.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 96, it)) }
                                GalleryMediaExporter.export(context, tmp)
                                "Cover photo saved"
                            } finally {
                                tmp.delete()
                            }
                        }
                    }.show()
                true
            }
        }
    }
}
