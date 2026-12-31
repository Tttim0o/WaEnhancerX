package com.waenhancer.xposed.features.media

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase

/** Upload details are optional for locally recovered favorites. */
internal object FavoriteStickerRow {
    fun values(item: SavedSticker, file: java.io.File, messages: SQLiteDatabase?): ContentValues {
        val row = ContentValues(15).apply {
            put("plaintext_hash", item.hash)
            put("mimetype", if (item.lottie) "application/was" else "image/webp")
            put("is_lottie", item.lottie)
            put("width", item.width)
            put("height", item.height)
            put("file_size", file.length())
            put("timestamp", file.lastModified())
            for (flag in listOf("premium", "is_avatar", "is_first_party", "is_fun_sticker")) put(flag, 0)
            for (field in listOf("url", "direct_path", "media_key", "enc_hash")) putNull(field)
        }
        if (messages == null) return row
        try {
            messages.query("message_media", arrayOf("media_key", "direct_path", "enc_file_hash"),
                "file_hash = ? AND media_key IS NOT NULL AND direct_path IS NOT NULL",
                arrayOf(item.hash), null, null, null, "1").use { result ->
                if (result.moveToNext()) {
                    row.put("media_key", result.getString(0))
                    row.put("direct_path", result.getString(1))
                    row.put("enc_hash", result.getString(2))
                }
            }
        } catch (_: android.database.sqlite.SQLiteException) {
            // Older stores can lack these columns. The on-device file is sufficient.
        }
        return row
    }
}
