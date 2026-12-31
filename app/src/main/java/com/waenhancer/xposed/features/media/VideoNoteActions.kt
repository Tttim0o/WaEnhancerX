package com.waenhancer.xposed.features.media

import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import com.waenhancer.app.R
import com.waenhancer.utils.UiText
import kotlin.math.roundToInt

/** One controller per recycled row. Keep the native camera in its original parent. */
internal class VideoNoteActions(private val row: ViewGroup) {
    private var camera: View? = null
    private var download: ImageButton? = null
    private var boundHold = false
    private var wasLongClickable = false
    private var save: (() -> Unit)? = null
    private val bounds = Rect()
    private val gap = (4 * row.resources.displayMetrics.density).roundToInt()

    fun clear() {
        save = null
        if (boundHold) {
            camera?.setOnLongClickListener(null)
            camera?.isLongClickable = wasLongClickable
            boundHold = false
        }
        camera = null
        download?.visibility = View.GONE
    }

    fun bind(anchor: View, hold: Boolean, showButton: Boolean, onSave: () -> Unit) {
        if (camera !== anchor || hold != boundHold) clear()
        camera = anchor
        save = onSave
        if (hold) {
            if (!boundHold) wasLongClickable = anchor.isLongClickable
            anchor.setOnLongClickListener {
                save?.invoke()
                true
            }
            boundHold = true
        }
        if (!showButton) {
            download?.visibility = View.GONE
            return
        }
        val button = download ?: createButton(anchor).also { download = it }
        button.visibility = View.VISIBLE
        position()
    }

    private fun createButton(anchor: View): ImageButton {
        val size = (32 * row.resources.displayMetrics.density).roundToInt()
        val button = ImageButton(row.context).apply {
            contentDescription = UiText.get(R.string.video_note_save_action, "Save video note")
            background = anchor.background?.constantState?.newDrawable(resources, context.theme)?.mutate()
                ?: GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(0x66000000)
                }
            backgroundTintList = anchor.backgroundTintList
            elevation = anchor.elevation
            setImageResource(android.R.drawable.stat_sys_download_done)
            imageTintList = (anchor as? ImageView)?.imageTintList
                ?: android.content.res.ColorStateList.valueOf(Color.WHITE)
            scaleType = ImageView.ScaleType.FIT_CENTER
            val inset = size / 5
            setPadding(inset, inset, inset, inset)
            setOnClickListener { save?.invoke() }
        }
        row.addView(button, ViewGroup.MarginLayoutParams(size, size))
        row.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> position() }
        return button
    }

    private fun position() {
        val button = download ?: return
        val anchor = camera ?: return
        if (button.visibility == View.GONE) return
        if (anchor.width == 0 || anchor.height == 0 || anchor.visibility != View.VISIBLE ||
            row.width == 0 || row.child("action_button") !== anchor) {
            button.visibility = View.INVISIBLE
            return
        }
        anchor.getDrawingRect(bounds)
        row.offsetDescendantRectToMyCoords(anchor, bounds)
        // Place the icon on the side away from the video, including mirrored layouts.
        val size = minOf(bounds.width(), bounds.height())
        val left = if (bounds.centerX() < row.width / 2) bounds.left - gap - size
            else bounds.right + gap
        val top = bounds.centerY() - size / 2
        button.visibility = View.VISIBLE
        val x = left.coerceIn(0, (row.width - size).coerceAtLeast(0))
        button.layout(x, top, x + size, top + size)
    }
}
