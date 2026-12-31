package com.waenhancer.xposed.features.media

import android.content.Context
import android.content.SharedPreferences
import com.waenhancer.xposed.core.BaseFeature
import de.robv.android.xposed.XC_MethodHook
import android.app.Activity
import android.graphics.BitmapFactory
import android.view.View
import android.widget.*
import com.waenhancer.xposed.core.components.WaexBottomSheet
import com.waenhancer.xposed.utils.HookErrors
import java.util.concurrent.atomic.AtomicBoolean
import android.database.sqlite.SQLiteDatabase
import android.view.Menu
import com.waenhancer.xposed.core.db.MessageStore
import com.waenhancer.xposed.utils.ActivityTracker
import java.io.File
import java.lang.ref.WeakReference
import kotlinx.coroutines.*

class StickerRestoreHook(ctx: Context, loader: ClassLoader, settings: SharedPreferences) :
    BaseFeature(ctx, loader, settings) {
    override val name = "Restore favorite stickers"

    override fun hook() {
        if (!isEnabled("restore_stickers")) return
        val home = listOf("com.whatsapp.home.ui.HomeActivity", "com.whatsapp.HomeActivity")
            .firstNotNullOf { XposedHelpers.findClassIfExists(it, classLoader) }
        val callback = object : XC_MethodHook() {
            override fun afterHookedMethod(p: MethodHookParam) {
                val activity = p.thisObject as? Activity ?: return
                if (!home.isInstance(activity)) return
                val menu = p.args[0] as? Menu ?: return
                val id = 0x57415354
                if (menu.findItem(id) == null) menu.add(0, id, 0, "Restore stickers")
                    .setOnMenuItemClickListener {
                        preview(WeakReference(activity))
                        true
                    }
            }
        }
        XposedBridge.hookMethod(home.getMethod("onCreateOptionsMenu", Menu::class.java), callback)
    }

    private val busy = AtomicBoolean()

    private fun SQLiteDatabase.hashes(query: String) = buildSet<String> {
        rawQuery(query, null).use { c -> while (c.moveToNext()) c.getString(0)?.let(::add) }
    }

    private fun preview(owner: WeakReference<Activity>) {
        if (!busy.compareAndSet(false, true)) return
        Toast.makeText(context, "Checking saved stickers…", Toast.LENGTH_SHORT).show()
        CoroutineScope(Dispatchers.IO).launch {
            val dir = MessageStore.findAccountDataDir(context)
            val scan = runCatching {
                val (packs, favorites) = open(dir, SQLiteDatabase.OPEN_READONLY).use { db ->
                    db.hashes("SELECT plain_file_hash FROM stickers") to
                        db.hashes("SELECT plaintext_hash FROM starred_stickers")
                }
                favorites.size to StickerFiles.scan(context, dir, packs + favorites)
            }.onFailure { HookErrors.swallowed("StickerRestore", it) }.getOrNull()
            withContext(Dispatchers.Main) {
                busy.set(false)
                val activity = owner.get() ?: return@withContext
                if (activity.isDestroyed || activity.isFinishing || ActivityTracker.getCurrentActivity() !== activity)
                    return@withContext
                val sheet = WaexBottomSheet(activity).setTitle("Restore stickers")
                    .setNegativeButton(activity.getString(android.R.string.cancel), null)
                when {
                    scan == null -> sheet.setMessage("Could not read stickers for the current account.").show()
                    scan.second.isEmpty() -> sheet.setMessage("Already in Favorites: " + scan.first +
                        "\nNo new stickers found in private or shared storage.").show()
                    else -> showChoices(activity, sheet, dir, scan.first, scan.second)
                }
            }
        }
    }

    private fun showChoices(activity: Activity, sheet: WaexBottomSheet, dir: File,
                            favorites: Int, items: List<SavedSticker>) {
        val selected = items.toMutableSet()
        val panel = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val all = CheckBox(activity).apply { isChecked = true }
        panel.addView(all)
        val grid = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        panel.addView(grid)
        val pager = LinearLayout(activity)
        val previous = Button(activity).apply { text = "Previous" }
        val next = Button(activity).apply { text = "Next" }
        pager.addView(previous, LinearLayout.LayoutParams(0, -2, 1f))
        pager.addView(next, LinearLayout.LayoutParams(0, -2, 1f))
        if (items.size > 12) panel.addView(pager)
        var start = 0
        var previews = MainScope()
        fun updateCount() {
            all.isChecked = selected.size == items.size
            all.text = "Select all (" + selected.size + " of " + items.size + " selected)"
        }
        fun render() {
            previews.cancel()
            previews = MainScope()
            grid.removeAllViews()
            previous.isEnabled = start > 0
            next.isEnabled = start + 12 < items.size
            updateCount()
            val side = (84 * activity.resources.displayMetrics.density).toInt()
            items.subList(start, minOf(start + 12, items.size)).chunked(4).forEachIndexed { index, group ->
                val line = LinearLayout(activity).apply { weightSum = 4f }
                grid.addView(line)
                group.forEachIndexed { column, item ->
                    val box = FrameLayout(activity)
                    val check = CheckBox(activity).apply {
                        isChecked = item in selected
                        isClickable = false
                        isFocusable = false
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    }
                    val image = ImageView(activity).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
                    box.addView(image, FrameLayout.LayoutParams(-1, -1))
                    box.addView(check, FrameLayout.LayoutParams(-2, -2, android.view.Gravity.END))
                    line.addView(box, LinearLayout.LayoutParams(0, side, 1f))
                    val number = start + index * 4 + column + 1
                    fun describe() {
                        box.contentDescription = "Sticker $number, " + if (check.isChecked) "selected" else "not selected"
                        image.alpha = if (check.isChecked) 1f else 0.4f
                    }
                    describe()
                    box.setOnClickListener {
                        if (!selected.add(item)) selected.remove(item)
                        check.isChecked = item in selected
                        describe()
                        updateCount()
                    }
                    if (item.lottie) {
                        box.addView(TextView(activity).apply {
                            text = "Animated\n#$number"
                            gravity = android.view.Gravity.CENTER
                        }, FrameLayout.LayoutParams(-1, -1))
                    } else previews.launch {
                        val bitmap = withContext(Dispatchers.IO) {
                            BitmapFactory.decodeFile(item.source.path, BitmapFactory.Options().apply {
                                inSampleSize = Integer.highestOneBit((maxOf(item.width, item.height) / side).coerceAtLeast(1))
                            })
                        }
                        image.setImageBitmap(bitmap)
                    }
                }
            }
        }
        all.setOnClickListener {
            if (all.isChecked) selected.addAll(items) else selected.clear()
            render()
        }
        previous.setOnClickListener { start -= 12; render() }
        next.setOnClickListener { start += 12; render() }
        render()
        sheet.setMessage("Already in Favorites: $favorites · Available: " + items.size +
            "\nChoose stickers to add to this account. You can remove them individually in WhatsApp.")
            .setView(panel)
            .setPositiveButton("Add to Favorites") { _, _ ->
                val chosen = selected.toList()
                if (chosen.isEmpty()) {
                    Toast.makeText(activity, "No stickers selected", Toast.LENGTH_SHORT).show()
                } else if (busy.compareAndSet(false, true)) {
                    context.mediaTask {
                        try { restore(dir, chosen) } finally { busy.set(false) }
                    }
                }
            }.show()?.setOnDismissListener { previews.cancel() }
    }

    private fun open(dir: File, flags: Int): SQLiteDatabase {
        check(dir == MessageStore.findAccountDataDir(context))
        return SQLiteDatabase.openDatabase(File(dir, "databases/stickers.db").path, null,
            flags or SQLiteDatabase.NO_LOCALIZED_COLLATORS)
    }

    private fun restore(dir: File, files: List<SavedSticker>): String {
        check(dir == MessageStore.findAccountDataDir(context))
        val metadata = MessageStore.getInstance(context).database
        val prepared = files.map { it to StickerFiles.materialize(dir, it) }
        var count = 0
        open(dir, SQLiteDatabase.OPEN_READWRITE).use { db ->
            db.beginTransaction()
            try {
                val known = db.hashes("SELECT plain_file_hash FROM stickers UNION SELECT plaintext_hash FROM starred_stickers")
                    .toMutableSet()
                for ((item, file) in prepared) {
                    if (!known.add(item.hash)) continue
                    val values = FavoriteStickerRow.values(item, file, metadata)
                    val row = db.insertWithOnConflict("starred_stickers", null, values, SQLiteDatabase.CONFLICT_IGNORE)
                    if (row != -1L) count++
                }
                check(dir == MessageStore.findAccountDataDir(context))
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
        return "Added $count stickers. Reopen WhatsApp to refresh Favorites."
    }
}
