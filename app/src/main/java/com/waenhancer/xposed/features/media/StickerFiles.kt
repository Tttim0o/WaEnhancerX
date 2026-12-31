package com.waenhancer.xposed.features.media

import android.content.Context
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Environment
import android.system.Os
import android.util.Base64
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipFile

internal data class SavedSticker(
    val source: File,
    val hash: String,
    val lottie: Boolean,
    val width: Int,
    val height: Int
)

internal object StickerFiles {
    private val encodedName = Regex("[A-Za-z0-9+-]{43}=")

    @Suppress("DEPRECATION")
    private fun folders(context: Context, account: File): List<File> {
        val folders = mutableListOf(File(account, "files/Stickers"))
        val app = if (context.packageName == "com.whatsapp.w4b") "WhatsApp Business" else "WhatsApp"
        val roots = context.externalMediaDirs.filterNotNull().toMutableList()
        if (Build.VERSION.SDK_INT < 30) roots.add(Environment.getExternalStorageDirectory())
        for (base in roots) {
            val root = File(base, app)
            val owner = if (account.parentFile?.name == "accounts")
                File(root, "accounts/" + account.name) else root
            val media = File(owner, "Media")
            for (name in listOf("$app Stickers", "$app Backup Excluded Stickers")) {
                val folder = File(media, name)
                folders.add(folder)
                folders.add(File(folder, "Sent"))
            }
        }
        return folders.distinct()
    }

    fun scan(context: Context, account: File, known: Set<String>): List<SavedSticker> {
        val seen = known.toMutableSet()
        val result = mutableListOf<SavedSticker>()
        for (folder in folders(context, account)) {
            if (!folder.exists()) continue
            val files = requireNotNull(folder.listFiles()) { "Sticker folder unavailable" }
            for (file in files) {
                if (file.extension.lowercase() !in setOf("webp", "was")) continue
                if (!file.isFile || file.length() == 0L || file.canonicalFile != file.absoluteFile) continue
                // Pack files can be rewritten by WhatsApp. Their filename remains the pack ID.
                val id = file.nameWithoutExtension.takeIf { encodedName.matches(it) }?.replace('-', '/')
                if (id in seen) continue
                val sticker = runCatching { inspect(file, id) }.getOrNull() ?: continue
                if (seen.add(sticker.hash)) result.add(sticker)
            }
        }
        return result.sortedByDescending { it.source.lastModified() }
    }

    private fun inspect(file: File, id: String?): SavedSticker? {
        val header = ByteArray(12)
        file.inputStream().use { if (it.read(header) != header.size) return null }
        val magic = String(header, Charsets.ISO_8859_1)
        val lottie = magic.startsWith("PK")
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        if (lottie) {
            ZipFile(file).use { if (it.getEntry("animation/animation.json") == null) return null }
        } else {
            if (!magic.startsWith("RIFF") || !magic.endsWith("WEBP")) return null
            BitmapFactory.decodeFile(file.path, options)
            if (options.outWidth <= 0 || options.outHeight <= 0) return null
        }
        return SavedSticker(file, id ?: digest(file), lottie,
            if (lottie) 512 else options.outWidth, if (lottie) 512 else options.outHeight)
    }

    private fun digest(file: File): String {
        val hash = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { stream ->
            val buffer = ByteArray(32768)
            while (true) {
                val n = stream.read(buffer)
                if (n < 0) break
                hash.update(buffer, 0, n)
            }
        }
        return Base64.encodeToString(hash.digest(), Base64.NO_WRAP)
    }

    // Publish a complete private file without replacing any existing WhatsApp file.
    fun materialize(account: File, item: SavedSticker): File {
        val folder = File(account, "files/Stickers")
        check(folder.isDirectory || folder.mkdirs())
        val suffix = if (item.lottie) ".was" else ".webp"
        val target = File(folder, item.hash.replace('/', '-') + suffix)
        val source = item.source
        check(source.isFile && source.canonicalFile == source.absoluteFile && source.length() > 0)
        if (target == source) return target
        if (target.exists()) {
            check(target.canonicalFile == target.absoluteFile && digest(target) == digest(source))
            return target
        }
        val tmp = File.createTempFile("restore", ".tmp", folder)
        try {
            source.inputStream().use { input -> tmp.outputStream().use { output -> input.copyTo(output) } }
            check(tmp.length() > 0 && tmp.length() == source.length())
            if (!encodedName.matches(source.nameWithoutExtension)) check(digest(tmp) == item.hash)
            Os.link(tmp.path, target.path)
        } finally {
            tmp.delete()
        }
        return target
    }
}
