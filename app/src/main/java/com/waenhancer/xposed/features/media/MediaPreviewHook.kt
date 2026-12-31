package com.waenhancer.xposed.features.media


import com.waenhancer.app.R
import com.waenhancer.utils.UiText
import android.R as AndroidR

import android.annotation.SuppressLint
import android.app.Dialog
import android.content.Context
import android.content.SharedPreferences
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.media.MediaPlayer
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.HeaderViewListAdapter
import android.widget.ListAdapter
import android.widget.ListView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RelativeLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import androidx.core.graphics.drawable.DrawableCompat
import com.waenhancer.xposed.core.BaseFeature
import com.waenhancer.xposed.utils.HookErrors
import com.waenhancer.xposed.utils.HostClassNames
import com.waenhancer.xposed.utils.HostResourceIds
import com.waenhancer.xposed.core.db.MessageStore
import com.waenhancer.xposed.utils.ActivityTracker
import com.waenhancer.xposed.utils.HKDFv3
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Call
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.InterruptedIOException
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.IdentityHashMap
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import android.graphics.Path

/**
 * MediaPreviewHook provides inline media preview (images & videos) directly on WhatsApp chat bubbles,
 * with full zoomable images, video playback controls, audio mute/unmute, playback speed, and remote decrypted download.
 */
class MediaPreviewHook(
    context: Context,
    classLoader: ClassLoader,
    prefs: SharedPreferences
) : BaseFeature(context, classLoader, prefs) {

    override val name: String get() = "Media Preview"

    @Volatile
    private var activePreview: PreviewSession? = null

    private class PreviewSession(val executor: ThreadPoolExecutor) {
        @Volatile var cancelled = false
        var task: FutureTask<Unit>? = null
        var call: Call? = null
        var temporaryFile: File? = null
        var dialog: Dialog? = null
        var videoView: VideoView? = null
        var mediaPlayer: MediaPlayer? = null
        var lastProgressPostAt = 0L
        var progressTask: Runnable? = null
        var latestProgress = 0
        var latestSizeInfo = ""
        var pendingBitmap: Bitmap? = null
    }

    private fun isCurrent(session: PreviewSession): Boolean =
        activePreview === session && !session.cancelled

    private fun checkCurrent(session: PreviewSession) {
        if (!isCurrent(session) || Thread.currentThread().isInterrupted) {
            throw InterruptedIOException("Preview cancelled")
        }
    }

    private fun postPreview(session: PreviewSession, action: () -> Unit) {
        synchronized(session) {
            if (!isCurrent(session)) return
            // Cancellation cannot remove callbacks between this check and registration.
            mainHandler.postAtTime({ if (isCurrent(session)) action() }, session, SystemClock.uptimeMillis())
        }
    }

    private fun executePreview(session: PreviewSession, context: Context, action: () -> Unit) {
        val task = FutureTask<Unit> { if (isCurrent(session)) action() }
        try {
            synchronized(session) {
                if (!isCurrent(session)) return
                session.task = task
                // Register and enqueue together so cleanup cannot remove a task
                // before it has entered the bounded queue.
                session.executor.execute(task)
            }
        } catch (e: RejectedExecutionException) {
            handleError(e, session, context)
        }
    }

    private val hookedGetViews: MutableSet<java.lang.reflect.Method> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    override fun hook() {
        if (!isEnabled("media_preview", isEnabled("enable_media_preview", true))) return
        try {
            XposedHelpers.findAndHookMethod(
                ListView::class.java, "setAdapter", ListAdapter::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        try {
                            onSetAdapter(param.thisObject as ListView, param.args[0] as? ListAdapter)
                        } catch (t: Throwable) {
                            XposedBridge.log("[WAEX][MediaPreview] setAdapter hook error: ${t.javaClass.simpleName}")
                        }
                    }
                }
            )
        } catch (t: Throwable) {
            XposedBridge.log("[WAEX][MediaPreview] Error hooking ListView.setAdapter: ${t.javaClass.simpleName}")
        }
    }

    private fun onSetAdapter(list: ListView, adapterIn: ListAdapter?) {
        if (list.id != AndroidR.id.list) return
        val tracked = ActivityTracker.getCurrentActivity()
        val host = list.context
        val inConversation = (tracked != null && HostClassNames.simpleNameContains(tracked.javaClass, "Conversation")) ||
            (host is android.app.Activity && HostClassNames.simpleNameContains(host.javaClass, "Conversation"))
        if (!inConversation) return

        var adapter: ListAdapter? = adapterIn
        if (adapter is HeaderViewListAdapter) adapter = adapter.wrappedAdapter
        if (adapter == null) return

        val params = arrayOf<Class<*>>(Int::class.javaPrimitiveType!!, View::class.java, ViewGroup::class.java)
        val getView = XposedHelpers.findMethodExactIfExists(adapter.javaClass, "getView", *params)
            ?: runCatching { XposedHelpers.findMethodBestMatch(adapter.javaClass, "getView", *params) }.getOrNull()
            ?: return
        if (!hookedGetViews.add(getView)) return
        try {
            XposedBridge.hookMethod(getView, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    try {
                        val row = param.result as? ViewGroup ?: return
                        val rowAdapter = param.thisObject as? ListAdapter ?: return
                        val position = param.args[0] as? Int ?: return
                        decorateRow(row, rowAdapter, position)
                    } catch (t: Throwable) {
                        XposedBridge.log("[WAEX][MediaPreview] decorate error: ${t.javaClass.simpleName}")
                    }
                }
            })
        } catch (t: Throwable) {
            hookedGetViews.remove(getView)
            XposedBridge.log("[WAEX][MediaPreview] Error hooking getView: ${t.javaClass.simpleName}")
        }
    }

    /**
     * The preview button is a sibling of the message bubble, laid out in the free space beside it
     * (the same placement the voice-note transcription button uses). WhatsApp's own download/play
     * controls are never moved, resized or covered, so their tap targets stay exactly as shipped.
     */
    private fun rowKind(row: ViewGroup): Int {
        val id = row.id
        if (id == View.NO_ID) return KIND_NONE
        return rowKindCache.getOrPut(id) {
            val entry = runCatching { HostResourceIds.entryName(row, id) }.getOrNull().orEmpty()
            when {
                entry == "conversation_row_image" -> KIND_IMAGE
                entry == "conversation_row_video" || (entry.startsWith("conversation_row_") && entry.contains("video")) -> KIND_VIDEO
                else -> KIND_NONE
            }
        }
    }

    private fun decorateRow(row: ViewGroup, adapter: ListAdapter, position: Int) {
        val existing = row.getTag(TAG_SIDE_BTN) as? ImageButton
        val kind = rowKind(row)
        if (kind == KIND_NONE || !isEnabled("media_preview", isEnabled("enable_media_preview", true))) {
            existing?.let {
                it.setTag(TAG_SIDE_ITEM, null)
                it.visibility = View.GONE
            }
            return
        }
        val item = runCatching { adapter.getItem(position) }.getOrNull()
        if (item == null) {
            existing?.let {
                it.setTag(TAG_SIDE_ITEM, null)
                it.visibility = View.GONE
            }
            return
        }
        installSideButton(row, item, alwaysVisible = kind == KIND_VIDEO)
    }

    private fun installSideButton(row: ViewGroup, item: Any, alwaysVisible: Boolean) {
        try {
            val existing = row.getTag(TAG_SIDE_BTN) as? ImageButton
            if (existing != null && existing.parent === row) {
                bindSideButton(existing, item, alwaysVisible)
                positionSideButton(row, existing)
                return
            }

            val ctx = row.context
            val size = dipToPixels(ctx, SIDE_BTN_SIZE_DP)
            val btn = createSideButton(ctx, size)
            btn.setOnClickListener { v ->
                val message = v.getTag(TAG_SIDE_ITEM) ?: return@setOnClickListener
                startPreview(row, v.context, message)
            }
            bindSideButton(btn, item, alwaysVisible)
            row.addView(btn, ViewGroup.MarginLayoutParams(size, size))
            row.setTag(TAG_SIDE_BTN, btn)

            // Re-place after every row layout pass so recycling/resizing keeps it beside the bubble.
            row.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> positionSideButton(row, btn) }
            positionSideButton(row, btn)
        } catch (t: Throwable) {
            XposedBridge.log("[WAEX][MediaPreview] side button error: ${t.javaClass.simpleName}")
        }
    }

    private fun bindSideButton(btn: ImageButton, item: Any, alwaysVisible: Boolean) {
        btn.setTag(TAG_SIDE_ITEM, item)
        btn.setTag(TAG_SIDE_ALWAYS, alwaysVisible)
    }

    /** Image rows only offer a preview while WhatsApp itself shows its download control. */
    private fun isControlVisible(row: ViewGroup): Boolean {
        val ctx = row.context
        for (name in CONTROL_IDS) {
            val id = getWaexId(ctx, name)
            if (id <= 0) continue
            val control = row.findViewById<View>(id) ?: continue
            return control.isShown
        }
        return false
    }

    private fun positionSideButton(row: ViewGroup, btn: ImageButton) {
        val bound = btn.getTag(TAG_SIDE_ITEM) != null
        val always = btn.getTag(TAG_SIDE_ALWAYS) == true
        val show = bound && (always || isControlVisible(row))
        val wanted = if (show) View.VISIBLE else View.GONE
        if (btn.visibility != wanted) btn.visibility = wanted
        if (!show) return

        val rowWidth = row.width
        val rowHeight = row.height
        if (rowWidth <= 0 || rowHeight <= 0) return

        val ctx = row.context
        val size = dipToPixels(ctx, SIDE_BTN_SIZE_DP)
        val margin = dipToPixels(ctx, SIDE_BTN_MARGIN_DP)

        val mainId = getWaexId(ctx, "main_layout")
        val bubble = if (mainId > 0) row.findViewById<View>(mainId) else null

        var left = rowWidth - size - margin
        var top = (rowHeight - size) / 2
        if (bubble != null && bubble.width > 0 && bubble !== row) {
            val bLeft = rowRelativeLeft(row, bubble)
            val bTop = rowRelativeTop(row, bubble)
            val bRight = bLeft + bubble.width
            top = bTop + (bubble.height - size) / 2
            val outgoing = (rowWidth - bRight) < bLeft
            left = if (outgoing) {
                // Outgoing bubble hugs the right edge: button goes on its left.
                maxOf(margin, bLeft - size - margin)
            } else {
                // Incoming bubble hugs the left edge: button goes on its right.
                minOf(rowWidth - size - margin, bRight + margin)
            }
        }

        // Stack with WhatsApp's own forward button instead of covering it.
        val forwardId = getWaexId(ctx, "action_button")
        val forward = if (forwardId > 0) row.findViewById<View>(forwardId) else null
        if (forward != null && forward.isShown && forward.width > 0) {
            val fLeft = rowRelativeLeft(row, forward)
            val fTop = rowRelativeTop(row, forward)
            val gap = margin
            left = fLeft + (forward.width - size) / 2
            top = fTop + forward.height + gap
            if (top + size > rowHeight) top = fTop - size - gap
        }

        top = top.coerceIn(0, maxOf(0, rowHeight - size))
        left = left.coerceIn(0, maxOf(0, rowWidth - size))
        btn.layout(left, top, left + size, top + size)
    }

    private fun rowRelativeLeft(row: ViewGroup, view: View): Int {
        var x = 0
        var v: View = view
        while (v !== row) {
            x += v.left
            v = (v.parent as? View) ?: break
        }
        return x
    }

    private fun rowRelativeTop(row: ViewGroup, view: View): Int {
        var y = 0
        var v: View = view
        while (v !== row) {
            y += v.top
            v = (v.parent as? View) ?: break
        }
        return y
    }

    private fun createEyeDrawable(context: Context): Drawable {
        // Sized to match the glyph of WhatsApp's own forward button inside its 32dp circle.
        val size = dipToPixels(context, 20f)
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = dipToPixels(context, 2f).toFloat()
        }
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }

        val cx = size / 2f
        val cy = size / 2f
        val rx = size * 0.42f
        val ry = size * 0.26f

        // Draw outer eye path
        val path = Path().apply {
            moveTo(cx - rx, cy)
            quadTo(cx, cy - ry * 1.8f, cx + rx, cy)
            quadTo(cx, cy + ry * 1.8f, cx - rx, cy)
            close()
        }
        canvas.drawPath(path, paint)

        // Draw pupil circle
        canvas.drawCircle(cx, cy, size * 0.14f, fillPaint)

        return BitmapDrawable(context.resources, bitmap)
    }

    /** Dark translucent circle + white eye, matching WhatsApp's forward button and the CC button. */
    private fun createSideButton(context: Context, size: Int): ImageButton {
        val night = (context.resources.configuration.uiMode and
            android.content.res.Configuration.UI_MODE_NIGHT_MASK) == android.content.res.Configuration.UI_MODE_NIGHT_YES
        val circle = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(if (night) 0xFF0F181D.toInt() else 0x66000000)
        }
        val mask = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.WHITE)
        }
        val ripple = android.graphics.drawable.RippleDrawable(
            android.content.res.ColorStateList.valueOf(Color.argb(60, 255, 255, 255)), circle, mask
        )
        return ImageButton(context).apply {
            background = ripple
            setImageDrawable(createEyeDrawable(context))
            setPadding(0, 0, 0, 0)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            contentDescription = "Preview media"
            minimumWidth = size
            minimumHeight = size
        }
    }

    private fun startPreview(messageSource: View, context: Context, message: Any? = null) {
        try {
            val objMessage = message ?: resolveMessageDeep(messageSource)
                ?: resolveFMessageFromKeyTag(messageSource.tag)

            var rowId = extractRowId(objMessage)
            val keyId = extractKeyId(objMessage) ?: findKeyIdInViewHierarchy(messageSource)
            if (!keyId.isNullOrBlank()) {
                val canonicalRowId = MessageStore.getInstance(context).getIdFromKey(keyId)
                if (canonicalRowId > 0L) rowId = canonicalRowId
            }

            val inMemoryMedia = extractMediaInfo(objMessage)

            if (rowId <= 0L && !inMemoryMedia.isUsable()) {
                XposedBridge.log("[WAEX][MediaPreview] Unable to resolve message row/key or in-memory media")
                Toast.makeText(context, UiText.get(R.string.waex_ui_error_finding_message_info, "Error finding message info"), Toast.LENGTH_SHORT).show()
                return
            }

            val isNewsletter = isNewsletterSource(objMessage)
            startPlayer(rowId.takeIf { it > 0L }, context, isNewsletter, messageSource, inMemoryMedia)
        } catch (t: Throwable) {
            XposedBridge.log("[WAEX][MediaPreview] startPreview error: ${t.javaClass.simpleName}")
            Toast.makeText(context, UiText.get(R.string.waex_ui_error_launching_preview_1_s, "Error launching preview: %1\$s", t.message), Toast.LENGTH_SHORT).show()
        }
    }

    private fun startPlayer(
        id: Long?, context: Context, isNewsletter: Boolean, sourceView: View?,
        inMemoryMedia: MediaInfo
    ) {
        // Entry clicks and dialog callbacks are serialized on the main looper.
        val session = PreviewSession(getPreviewExecutor())
        val previous = activePreview
        activePreview = session
        previous?.let(::closePreview)
        executePreview(session, context) {
            try {
                checkCurrent(session)
                var media = inMemoryMedia
                if (id != null) {
                    try {
                        val query = "SELECT message_url, mime_type, media_key, direct_path, " +
                            "file_length, file_path FROM message_media WHERE message_row_id=?"
                        val db = MessageStore.getInstance(context).database
                        db?.rawQuery(query, arrayOf(id.toString()))?.use { cursor ->
                            if (cursor.moveToFirst()) {
                                media = MediaInfo(
                                    url = cursor.getString(0) ?: media.url,
                                    mimeType = cursor.getString(1) ?: media.mimeType,
                                    mediaKey = normalizeMediaKey(cursor.getBlob(2)) ?: media.mediaKey,
                                    directPath = cursor.getString(3) ?: media.directPath,
                                    fileLength = cursor.getLong(4).takeIf { it > 0L } ?: media.fileLength,
                                    localFile = cursor.getString(5)?.let(::File)?.takeIf { it.isFile && it.length() > 0L }
                                        ?: media.localFile
                                )
                            }
                        }
                    } catch (dbError: Throwable) {
                        XposedBridge.log("[WAEX][MediaPreview] Database media lookup failed: ${dbError.javaClass.simpleName}")
                    }
                }

                // Obfuscated row/key fields vary between WhatsApp releases. The CDN URL and
                // direct path are stable identifiers, so use either to recover the canonical
                // message_media row (and its key) when reflection selected no/wrong row.
                if (normalizeMediaKey(media.mediaKey) == null &&
                    (!inMemoryMedia.url.isNullOrBlank() || !inMemoryMedia.directPath.isNullOrBlank())) {
                    try {
                        val db = MessageStore.getInstance(context).database
                        val clauses = ArrayList<String>(2)
                        val args = ArrayList<String>(2)
                        inMemoryMedia.url?.takeIf { it.isNotBlank() }?.let {
                            clauses.add("message_url=?")
                            args.add(it)
                        }
                        inMemoryMedia.directPath?.takeIf { it.isNotBlank() }?.let {
                            clauses.add("direct_path=?")
                            args.add(it)
                        }
                        if (clauses.isNotEmpty()) {
                            val query = "SELECT message_url, mime_type, media_key, direct_path, " +
                                "file_length, file_path FROM message_media WHERE ${clauses.joinToString(" OR ")} " +
                                "ORDER BY message_row_id DESC LIMIT 1"
                            db?.rawQuery(query, args.toTypedArray())?.use { cursor ->
                                if (cursor.moveToFirst()) media = mergeMediaInfo(media, cursor)
                            }
                        }
                    } catch (dbError: Throwable) {
                        XposedBridge.log("[WAEX][MediaPreview] URL media lookup failed: ${dbError.javaClass.simpleName}")
                    }
                }

                checkCurrent(session)
                if (media.isUsable()) {
                    var url = media.url
                    val mimeType = media.mimeType ?: inferMimeType(media.localFile)
                    val mediaKey = normalizeMediaKey(media.mediaKey)
                    val directPath = media.directPath
                    val fileLength = media.fileLength
                    if (isNewsletter && !directPath.isNullOrBlank()) {
                        url = "https://mmg.whatsapp.net$directPath"
                    } else if (url.isNullOrBlank() && !directPath.isNullOrBlank()) {
                        url = if (directPath.startsWith("http")) directPath else "https://mmg.whatsapp.net$directPath"
                    }

                    val finalUrl = url
                    postPreview(session) {
                        try {
                            val dialog = Dialog(context, AndroidR.style.Theme_Black_NoTitleBar_Fullscreen).apply {
                                requestWindowFeature(Window.FEATURE_NO_TITLE)
                                setCancelable(true)
                                window?.let { w ->
                                    w.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
                                    w.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                                }
                            }
                            session.dialog = dialog

                            val mainContainer = RelativeLayout(context).apply {
                                layoutParams = ViewGroup.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.MATCH_PARENT
                                )
                                setBackgroundColor(Color.BLACK)
                            }

                            val header = createHeader(context, mimeType, session)
                            mainContainer.addView(header)

                            val contentContainer = FrameLayout(context).apply {
                                this.id = View.generateViewId()
                                layoutParams = RelativeLayout.LayoutParams(
                                    RelativeLayout.LayoutParams.MATCH_PARENT,
                                    RelativeLayout.LayoutParams.MATCH_PARENT
                                ).apply {
                                    addRule(RelativeLayout.BELOW, header.id)
                                }
                            }
                            mainContainer.addView(contentContainer)

                            val loadingUi = createLoadingView(context, session)
                            val loadingContainer = loadingUi.container
                            contentContainer.addView(loadingContainer)

                            val progressBar = loadingUi.progressBar
                            val progressText = loadingUi.statusText

                            dialog.setContentView(mainContainer)
                            dialog.setOnDismissListener { closePreview(session) }
                            dialog.window?.decorView?.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                                override fun onViewAttachedToWindow(view: View) {}
                                override fun onViewDetachedFromWindow(view: View) { closePreview(session) }
                            })
                            dialog.show()

                            val localFile = media.localFile
                            if (localFile != null) {
                                executePreview(session, context) {
                                    displayLocalMedia(session, localFile, mimeType, context, contentContainer, loadingContainer)
                                }
                            } else {
                                executePreview(session, context) {
                                    downloadAndDisplayMedia(
                                        session,
                                        finalUrl, mediaKey, mimeType, fileLength, isNewsletter, context,
                                        contentContainer, loadingContainer, progressBar, progressText
                                    )
                                }
                            }
                        } catch (e: Exception) {
                            handleError(e, session, context)
                        }
                    }
                } else {
                    postPreview(session) {
                        Toast.makeText(context, UiText.get(R.string.waex_ui_full_quality_media_info_is_unavailable, "Full-quality media info is unavailable"), Toast.LENGTH_LONG).show()
                        closePreview(session)
                    }
                }
            } catch (e: Exception) {
                handleError(e, session, context)
            }
        }
    }

    private fun createHeader(context: Context, mimeType: String?, session: PreviewSession): RelativeLayout {
        val header = RelativeLayout(context).apply {
            this.id = View.generateViewId()
            layoutParams = RelativeLayout.LayoutParams(
                RelativeLayout.LayoutParams.MATCH_PARENT,
                dipToPixels(context, 56f)
            ).apply {
                addRule(RelativeLayout.ALIGN_PARENT_TOP)
            }
            setBackgroundColor(Color.parseColor("#CC000000"))
            setPadding(dipToPixels(context, 16f), 0, dipToPixels(context, 16f), 0)
        }

        val closeBtn = ImageButton(context).apply {
            this.id = View.generateViewId()
            layoutParams = RelativeLayout.LayoutParams(
                dipToPixels(context, 40f),
                dipToPixels(context, 40f)
            ).apply {
                addRule(RelativeLayout.ALIGN_PARENT_START)
                addRule(RelativeLayout.CENTER_VERTICAL)
            }
            setBackgroundColor(Color.TRANSPARENT)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setColorFilter(Color.WHITE)
            setImageResource(AndroidR.drawable.ic_menu_close_clear_cancel)
            setOnClickListener {
                closePreview(session)
            }
        }
        header.addView(closeBtn)

        val title = TextView(context).apply {
            layoutParams = RelativeLayout.LayoutParams(
                RelativeLayout.LayoutParams.WRAP_CONTENT,
                RelativeLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                addRule(RelativeLayout.CENTER_IN_PARENT)
            }
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            text = if (mimeType != null && mimeType.startsWith("image")) UiText.get(R.string.waex_ui_image_preview, "Image Preview") else UiText.get(R.string.waex_ui_video_preview, "Video Preview")
        }
        header.addView(title)

        return header
    }

    private data class LoadingUi(
        val container: LinearLayout,
        val progressBar: ProgressBar,
        val statusText: TextView
    )

    private fun createLoadingView(context: Context, session: PreviewSession): LoadingUi {
        val loadingContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            setPadding(dipToPixels(context, 24f), dipToPixels(context, 24f),
                dipToPixels(context, 24f), dipToPixels(context, 24f))
        }

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dipToPixels(context, 24f), dipToPixels(context, 22f),
                dipToPixels(context, 24f), dipToPixels(context, 16f))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dipToPixels(context, 20f).toFloat()
                setColor(Color.parseColor("#E61F2C30"))
                setStroke(dipToPixels(context, 1f), Color.parseColor("#334A5A5F"))
            }
            elevation = dipToPixels(context, 10f).toFloat()
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                leftMargin = dipToPixels(context, 16f)
                rightMargin = dipToPixels(context, 16f)
            }
        }

        val title = TextView(context).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            text = UiText.get(R.string.waex_ui_preparing_preview, "Preparing preview")
        }
        card.addView(title)

        val progressBar = ProgressBar(context, null, AndroidR.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = false
            max = 100
            progress = 0
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dipToPixels(context, 6f)
            ).apply {
                topMargin = dipToPixels(context, 20f)
                gravity = Gravity.CENTER
            }
            progressDrawable?.let { drawable ->
                DrawableCompat.setTint(drawable, Color.parseColor("#25D366"))
            }
        }
        card.addView(progressBar)

        val progressText = TextView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dipToPixels(context, 12f)
                gravity = Gravity.CENTER
            }
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#D9E1E3"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            text = UiText.get(R.string.waex_ui_connecting_0, "Connecting… 0%")
        }
        card.addView(progressText)

        val cancel = TextView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dipToPixels(context, 44f)
            ).apply {
                topMargin = dipToPixels(context, 10f)
                gravity = Gravity.CENTER
            }
            gravity = Gravity.CENTER
            setPadding(dipToPixels(context, 18f), 0, dipToPixels(context, 18f), 0)
            setTextColor(Color.parseColor("#53BDEB"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            text = UiText.get(R.string.action_cancel, "Cancel")
            isClickable = true
            isFocusable = true
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dipToPixels(context, 22f).toFloat()
                setColor(Color.parseColor("#183B4A54"))
            }
            setOnClickListener {
                closePreview(session)
            }
        }
        card.addView(cancel)
        loadingContainer.addView(card)

        return LoadingUi(loadingContainer, progressBar, progressText)
    }

    private fun downloadAndDisplayMedia(
        session: PreviewSession,
        url: String?, mediaKey: String?, mimeType: String,
        expectedSize: Long, isNewsletter: Boolean, context: Context,
        contentContainer: FrameLayout, loadingContainer: LinearLayout,
        progressBar: ProgressBar, progressText: TextView
    ) {
        var ownedFile: File? = null
        var activeCall: Call? = null
        try {
            checkCurrent(session)
            if (url.isNullOrBlank()) {
                throw Exception("Media URL is unavailable")
            }

            val fileExtension = if (mimeType.startsWith("image")) ".jpg" else ".mp4"
            val file = File.createTempFile("mediapreview_", fileExtension, context.cacheDir)
            ownedFile = file
            synchronized(session) {
                checkCurrent(session)
                session.temporaryFile = file
            }
            session.lastProgressPostAt = 0L

            val client = OkHttpClient.Builder().build()
            val request = Request.Builder()
                .url(url)
                .addHeader("User-Agent", "Chrome/117.0.5938.150")
                .build()
            val call = client.newCall(request)
            activeCall = call
            synchronized(session) {
                if (!isCurrent(session)) {
                    call.cancel()
                    throw InterruptedIOException("Preview cancelled")
                }
                session.call = call
            }
            call.execute().use { response ->
                checkCurrent(session)
                if (!response.isSuccessful || response.body == null) {
                    throw Exception("Failed to download media: HTTP ${response.code}")
                }

                var contentLength = response.body!!.contentLength()
                if (contentLength <= 0L) contentLength = expectedSize

                response.body!!.byteStream().use { source ->
                    fun transfer(output: java.io.OutputStream) {
                        val chunk = ByteArray(DEFAULT_BUFFER_SIZE)
                        var received = 0L
                        while (true) {
                            checkCurrent(session)
                            val n = source.read(chunk)
                            if (n < 0) break
                            checkCurrent(session)
                            output.write(chunk, 0, n)
                            received += n
                            if (contentLength <= 0) continue
                            val percent = (100.0 * received / contentLength).toInt().coerceIn(0, 100)
                            val label = formatSize(received) + " / " + formatSize(contentLength)
                            postDownloadProgress(session, progressBar, progressText, percent, label)
                        }
                    }
                    if (isNewsletter) {
                        file.outputStream().use(::transfer)
                    } else {
                        val payload = ByteArrayOutputStream()
                        transfer(payload)
                        checkCurrent(session)
                        postPreview(session) { progressText.text = "Decrypting..." }
                        val decoded = decryptMedia(payload.toByteArray(), mediaKey, mimeType)
                        checkCurrent(session)
                        file.writeBytes(decoded)
                    }
                }

                checkCurrent(session)
                val bitmap = if (mimeType.startsWith("image")) {
                    BitmapFactory.decodeFile(file.absolutePath)
                } else null

                if (mimeType.startsWith("image")) {
                    postDecodedImage(session, bitmap, context, contentContainer, loadingContainer)
                } else postPreview(session) {
                    loadingContainer.visibility = View.GONE
                    displayVideo(session, context, contentContainer, file)
                }
            }
        } catch (e: Throwable) {
            handleError(e, session, context)
        } finally {
            synchronized(session) {
                if (session.call === activeCall) session.call = null
            }
            // Cancellation may race file creation/opening. The worker owns this
            // final cleanup even when the dialog already removed the pathname.
            if (!isCurrent(session)) ownedFile?.delete()
        }
    }

    private fun postDownloadProgress(
        session: PreviewSession,
        progressBar: ProgressBar, progressText: TextView,
        progress: Int, sizeInfo: String
    ) {
        synchronized(session) {
            if (!isCurrent(session)) return
            session.latestProgress = progress.coerceIn(0, 100)
            session.latestSizeInfo = sizeInfo
            if (session.progressTask != null) return
            val now = SystemClock.uptimeMillis()
            if (progress < 100 && now - session.lastProgressPostAt < 100L) return
            session.lastProgressPostAt = now
            val update = Runnable {
                val value: Int
                val size: String
                synchronized(session) {
                    session.progressTask = null
                    if (!isCurrent(session)) return@Runnable
                    value = session.latestProgress
                    size = session.latestSizeInfo
                }
                progressBar.progress = value
                progressText.text = UiText.get(R.string.waex_ui_downloading_1_s_2_s, "Downloading… %1\$s%%\n%2\$s", value, size)
            }
            session.progressTask = update
            mainHandler.postAtTime(update, session, now)
        }
    }

    /** Only bitmaps decoded by this preview enter this pending ownership slot. */
    private fun postDecodedImage(session: PreviewSession, bitmap: Bitmap?, context: Context,
                                 container: FrameLayout, loading: LinearLayout) {
        synchronized(session) {
            if (!isCurrent(session)) {
                bitmap?.recycle()
                return
            }
            session.pendingBitmap = bitmap
            postPreview(session) {
                synchronized(session) { session.pendingBitmap = null }
                loading.visibility = View.GONE
                if (bitmap != null) displayImage(context, container, bitmap)
                else Toast.makeText(context, UiText.get(R.string.waex_ui_the_full_quality_image_could_not_be_de,
                        "The full-quality image could not be decoded"), Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun displayImage(context: Context, container: FrameLayout, bitmap: Bitmap) {
        try {
            val preview = ZoomableImageView(context)
            preview.setImageBitmap(bitmap)
            container.addView(preview, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        } catch (e: Exception) {
            val text = UiText.get(R.string.waex_ui_error_displaying_image_1_s, "Error displaying image: %1\$s", e.message)
            Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
        }
    }

    private fun displayLocalMedia(
        session: PreviewSession,
        file: File, mimeType: String, context: Context,
        contentContainer: FrameLayout, loadingContainer: LinearLayout
    ) {
        try {
            checkCurrent(session)
            if (!file.isFile || file.length() <= 0L) throw Exception("Downloaded media file is unavailable")
            val bitmap = if (mimeType.startsWith("image")) BitmapFactory.decodeFile(file.absolutePath) else null
            if (mimeType.startsWith("image")) {
                postDecodedImage(session, bitmap, context, contentContainer, loadingContainer)
            } else postPreview(session) {
                loadingContainer.visibility = View.GONE
                displayVideo(session, context, contentContainer, file)
            }
        } catch (t: Throwable) {
            handleError(t, session, context)
        }
    }

    private fun displayVideo(session: PreviewSession, context: Context, container: FrameLayout, file: File) {
        try {
            val screen = VideoView(context)
            session.videoView = screen
            val panel = PlaybackPanel(session, screen)
            container.addView(screen, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
            container.addView(panel.root, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
            screen.setOnPreparedListener { player ->
                if (isCurrent(session)) {
                    session.mediaPlayer = player
                    panel.ready(player)
                } else runCatching { screen.stopPlayback() }
            }
            screen.setOnCompletionListener { if (isCurrent(session)) panel.rewind() }
            screen.setOnErrorListener { _, _, _ ->
                if (isCurrent(session)) {
                    val text = UiText.get(R.string.waex_ui_error_playing_video, "Error playing video")
                    Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
                }
                true
            }
            screen.setVideoURI(Uri.fromFile(file))
        } catch (e: Exception) {
            val text = UiText.get(R.string.waex_ui_error_displaying_video_1_s, "Error displaying video: %1\$s", e.message)
            Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
        }
    }

    /** View references belong to one preview. No child indexes or tag-based state. */
    private inner class PlaybackPanel(val owner: PreviewSession, val screen: VideoView) : Runnable {
        private val ctx = screen.context
        private val timeline = SeekBar(ctx)
        private val button = icon()
        private val sound = icon()
        private val clock = label()
        private val rate = label()
        private var dragging = false
        private var muted = prefs.getBoolean("video_preview_muted", false)
        private val rates = floatArrayOf(1f, 1.5f, 2f, .5f)
        private var rateIndex = 0
        private val side = dipToPixels(ctx, 48f)
        val root = LinearLayout(ctx)

        private fun icon() = ImageButton(ctx).also {
            it.setBackgroundColor(Color.TRANSPARENT)
            it.setColorFilter(Color.WHITE)
        }

        private fun label() = TextView(ctx).also {
            it.gravity = Gravity.CENTER
            it.setTextColor(Color.WHITE)
            it.textSize = 12f
        }

        init {
            root.orientation = LinearLayout.VERTICAL
            root.setBackgroundColor(0x99000000.toInt())
            root.setPadding(side / 4, side / 6, side / 4, side / 4)
            root.addView(timeline, -1, -2)
            val actions = LinearLayout(ctx)
            actions.gravity = Gravity.CENTER_VERTICAL
            actions.addView(button, side, side)
            actions.addView(clock, LinearLayout.LayoutParams(0, side, 1f))
            actions.addView(rate, side, side)
            actions.addView(sound, side, side)
            root.addView(actions, -1, side)
            rate.text = "1.0x"
            timeline.isEnabled = false
            render(false, 0)
            button.setOnClickListener {
                if (isCurrent(owner) && owner.mediaPlayer != null) {
                    val play = !screen.isPlaying
                    if (play) screen.start() else screen.pause()
                    render(play, screen.currentPosition)
                }
            }
            sound.setOnClickListener {
                if (isCurrent(owner)) {
                    muted = !muted
                    prefs.edit().putBoolean("video_preview_muted", muted).apply()
                    syncVolume()
                }
            }
            syncVolume()
            rate.setOnClickListener {
                val player = owner.mediaPlayer ?: return@setOnClickListener
                if (!isCurrent(owner)) return@setOnClickListener
                runCatching {
                    val next = (rateIndex + 1) % rates.size
                    val paused = !player.isPlaying
                    player.playbackParams = player.playbackParams.setSpeed(rates[next])
                    if (paused) screen.pause()
                    rateIndex = next
                    rate.text = "${rates[next]}x"
                }.onFailure { HookErrors.swallowed("MediaPreviewHook", it) }
            }
            timeline.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onStartTrackingTouch(bar: SeekBar) { dragging = true }
                override fun onStopTrackingTouch(bar: SeekBar) {
                    dragging = false
                    if (isCurrent(owner)) screen.seekTo(bar.progress)
                }
                override fun onProgressChanged(bar: SeekBar, ms: Int, user: Boolean) {
                    if (!user || !isCurrent(owner)) return
                    showTime(ms)
                    if (!dragging) screen.seekTo(ms)
                }
            })
        }

        private fun syncVolume() {
            sound.setImageResource(if (muted) AndroidR.drawable.ic_lock_silent_mode else AndroidR.drawable.ic_lock_silent_mode_off)
            val volume = if (muted) 0f else 1f
            runCatching { owner.mediaPlayer?.setVolume(volume, volume) }
                .onFailure { HookErrors.swallowed("MediaPreviewHook", it) }
        }

        fun ready(player: MediaPlayer) {
            player.isLooping = false
            timeline.max = player.duration.coerceAtLeast(0)
            timeline.isEnabled = timeline.max > 0
            syncVolume()
            screen.start()
            mainHandler.removeCallbacks(this)
            run()
        }

        fun rewind() {
            screen.seekTo(0)
            render(false, 0)
        }

        private fun showTime(position: Int) {
            fun stamp(ms: Int) = android.text.format.DateUtils.formatElapsedTime(ms.coerceAtLeast(0) / 1000L)
            clock.text = stamp(position) + " / " + stamp(timeline.max)
        }

        private fun render(playing: Boolean, position: Int) {
            button.setImageResource(if (playing) AndroidR.drawable.ic_media_pause else AndroidR.drawable.ic_media_play)
            if (!dragging) {
                timeline.progress = position
                showTime(position)
            }
        }

        override fun run() {
            if (!isCurrent(owner) || owner.dialog?.isShowing != true) return
            render(screen.isPlaying, screen.currentPosition)
            mainHandler.postAtTime(this, owner, SystemClock.uptimeMillis() + 500)
        }
    }

    private fun formatSize(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        val unit = if (bytes < 1048576) 1024 else 1048576
        val suffix = if (unit == 1024) "KB" else "MB"
        return "%.1f %s".format(Locale.getDefault(), bytes.toDouble() / unit, suffix)
    }

    private fun handleError(e: Throwable, session: PreviewSession, context: Context) {
        if (!isCurrent(session)) return
        val message = if (e is InvocationTargetException) e.cause?.message else e.message
        XposedBridge.log("[WAEX][MediaPreview] Error: ${e.javaClass.simpleName}")
        postPreview(session) {
            Toast.makeText(context, message ?: UiText.get(R.string.waex_ui_unknown_preview_error, "Unknown preview error"), Toast.LENGTH_LONG).show()
            closePreview(session)
        }
    }

    private fun closePreview(session: PreviewSession) {
        val call: Call?
        val task: FutureTask<Unit>?
        val file: File?
        val pendingBitmap: Bitmap?
        synchronized(session) {
            if (session.cancelled) return
            session.cancelled = true
            call = session.call
            task = session.task
            file = session.temporaryFile
            session.call = null
            session.task = null
            session.temporaryFile = null
            pendingBitmap = session.pendingBitmap
            session.pendingBitmap = null
            session.progressTask = null
        }
        if (activePreview === session) activePreview = null
        call?.cancel()
        task?.cancel(true)
        task?.let { session.executor.remove(it) }
        mainHandler.removeCallbacksAndMessages(session)
        pendingBitmap?.recycle()

        val releaseUi = {
            session.videoView?.let { video ->
                video.setOnPreparedListener(null)
                video.setOnCompletionListener(null)
                video.setOnErrorListener(null)
                // VideoView owns the MediaPlayer; stopPlayback releases it and
                // clears VideoView's internal reference instead of releasing it twice.
                runCatching { video.stopPlayback() }
            }
            session.videoView = null
            session.mediaPlayer = null
            val dialog = session.dialog
            session.dialog = null
            // Activity teardown can detach the window before its dialog sends
            // onDismiss. Cleanup remains safe when that window is already gone.
            runCatching { if (dialog?.isShowing == true) dialog.dismiss() }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) releaseUi()
        else mainHandler.post { releaseUi() }
        // Only a file created by this preview can be deleted; local host media
        // never enters temporaryFile. The worker also retries cleanup on cancel.
        file?.delete()
        // Keep the bounded executor alive for later previews in this process.
    }

    private fun decryptMedia(encryptedData: ByteArray, mediaKey: String?, mimeType: String): ByteArray {
        val encoded = requireNotNull(normalizeMediaKey(mediaKey)) { "Invalid media key." }
        val key = ByteArray(32) { index -> encoded.substring(index * 2, index * 2 + 2).toInt(16).toByte() }
        val label = when (mimeType.substringBefore('/')) {
            "image" -> "WhatsApp Image Keys".toByteArray(Charsets.UTF_8)
            "audio" -> "WhatsApp Audio Keys".toByteArray(Charsets.UTF_8)
            "video" -> "WhatsApp Video Keys".toByteArray(Charsets.UTF_8)
            else -> "WhatsApp Document Keys".toByteArray(Charsets.UTF_8)
        }
        val material = HKDFv3().deriveSecrets(key, info = label, outputLength = 112)
        return try {
            val decoder = Cipher.getInstance("AES/CBC/PKCS5Padding")
            val secret = SecretKeySpec(material, 16, 32, "AES")
            decoder.init(Cipher.DECRYPT_MODE, secret, IvParameterSpec(material, 0, 16))
            // The transport appends a ten-byte trailer after the ciphertext.
            decoder.doFinal(encryptedData, 0, encryptedData.size - 10)
        } finally {
            material.fill(0)
            key.fill(0)
        }
    }

    private fun resolveFMessageFromKeyTag(tag: Any?): Any? {
        if (tag == null) return null
        return try {
            val keyClass = tag.javaClass
            val field = keyClass.declaredFields.firstOrNull { it.type.name.contains("FMessage") }
            if (field != null) {
                field.isAccessible = true
                field.get(tag)
            } else null
        } catch (_: Throwable) {
            null
        }
    }

    private fun resolveMessageDeep(source: View): Any? {
        var current: View? = source
        repeat(16) {
            val view = current ?: return@repeat
            runCatching { XposedHelpers.callMethod(view, "getFMessage") }.getOrNull()?.let { return it }
            runCatching { XposedHelpers.callMethod(view, "getMessage") }.getOrNull()?.let { return it }
            val tag = view.tag
            if (tag != null && tag !is String) {
                resolveFMessageFromKeyTag(tag)?.let { return it }
                if (extractRowId(tag) > 0L || extractKeyId(tag) != null) return tag
            }
            current = view.parent as? View
        }
        return null
    }

    private fun findKeyIdInViewHierarchy(source: View): String? {
        var current: View? = source
        repeat(16) {
            val view = current ?: return@repeat
            extractKeyId(view.tag)?.let { return it }
            current = view.parent as? View
        }
        return null
    }

    private fun extractRowId(message: Any?): Long {
        if (message == null) return 0L
        val preferred = listOf("rowId", "_id", "sortId", "A0j", "A0k", "A0l", "A0m", "A0n", "A00", "A01")
        var type: Class<*>? = message.javaClass
        while (type != null && type != Any::class.java) {
            for (name in preferred) {
                try {
                    val field = type.getDeclaredField(name)
                    field.isAccessible = true
                    val value = field.get(message)
                    if (value is Long && value > 0L) return value
                    if (value is Int && value > 0) return value.toLong()
                } catch (ignored: Throwable) { HookErrors.swallowed("MediaPreviewHook", ignored) }
            }
            type = type.superclass
        }
        return 0L
    }

    private fun extractKeyId(message: Any?): String? {
        if (message == null) return null
        extractMessageIdFromKey(message)?.let { direct ->
            if (looksLikeMessageKey(message.javaClass)) return direct
        }
        var type: Class<*>? = message.javaClass
        while (type != null && type != Any::class.java) {
            for (field in type.declaredFields) {
                if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive || field.type == String::class.java) continue
                try {
                    field.isAccessible = true
                    val candidate = field.get(message) ?: continue
                    val representation = candidate.toString()
                    if (candidate.javaClass.name.contains("Key", true) ||
                        representation.startsWith("Key(") || looksLikeMessageKey(candidate.javaClass)) {
                        extractMessageIdFromKey(candidate)?.let { return it }
                        KEY_ID_REGEX.find(representation)?.groupValues?.getOrNull(1)?.let { return it }
                    }
                } catch (ignored: Throwable) { HookErrors.swallowed("MediaPreviewHook", ignored) }
            }
            type = type.superclass
        }
        KEY_ID_REGEX.find(message.toString())?.groupValues?.getOrNull(1)?.let { return it }
        return null
    }

    private fun looksLikeMessageKey(type: Class<*>): Boolean {
        var hasString = false
        var hasBoolean = false
        var current: Class<*>? = type
        while (current != null && current != Any::class.java) {
            current.declaredFields.forEach { field ->
                if (!Modifier.isStatic(field.modifiers)) {
                    if (field.type == String::class.java) hasString = true
                    if (field.type == Boolean::class.javaPrimitiveType || field.type == Boolean::class.java) hasBoolean = true
                }
            }
            current = current.superclass
        }
        return hasString && hasBoolean
    }

    private fun extractMessageIdFromKey(key: Any): String? {
        var best: String? = null
        var current: Class<*>? = key.javaClass
        while (current != null && current != Any::class.java) {
            for (field in current.declaredFields) {
                if (Modifier.isStatic(field.modifiers) || field.type != String::class.java) continue
                runCatching {
                    field.isAccessible = true
                    field.get(key) as? String
                }.getOrNull()?.takeIf { it.length >= 6 && !it.contains('@') && !it.contains('/') }?.let {
                    if (it.length >= 12) return it
                    if (best == null) best = it
                }
            }
            current = current.superclass
        }
        return best
    }

    private fun isNewsletterSource(message: Any?): Boolean {
        if (message == null) return false
        val str = message.toString()
        return str.contains("newsletter", ignoreCase = true)
    }

    private data class MediaInfo(
        val url: String? = null,
        val mimeType: String? = null,
        val mediaKey: String? = null,
        val directPath: String? = null,
        val fileLength: Long = 0L,
        val localFile: File? = null
    ) {
        fun isUsable(): Boolean = localFile?.let { it.isFile && it.length() > 0L } == true ||
            !url.isNullOrBlank() || !directPath.isNullOrBlank()
    }

    private fun mergeMediaInfo(current: MediaInfo, cursor: Cursor): MediaInfo = MediaInfo(
        url = cursor.getString(0) ?: current.url,
        mimeType = cursor.getString(1) ?: current.mimeType,
        mediaKey = normalizeMediaKey(cursor.getBlob(2)) ?: current.mediaKey,
        directPath = cursor.getString(3) ?: current.directPath,
        fileLength = cursor.getLong(4).takeIf { it > 0L } ?: current.fileLength,
        localFile = cursor.getString(5)?.let(::File)?.takeIf { it.isFile && it.length() > 0L }
            ?: current.localFile
    )

    private fun extractMediaInfo(message: Any?): MediaInfo {
        if (message == null) return MediaInfo()
        var url: String? = null
        var mimeType: String? = null
        var mediaKey: String? = null
        var directPath: String? = null
        var fileLength = 0L
        var localFile: File? = null
        val visited = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())

        fun inspect(value: Any?, depth: Int) {
            if (value == null || depth > 3 || !visited.add(value)) return
            if (value is File) {
                if (value.isFile && value.length() > 0L && (localFile == null || value.length() > localFile!!.length())) {
                    localFile = value
                }
                return
            }
            val className = value.javaClass.name
            if (className.startsWith("android.") || className.startsWith("java.util.") ||
                (className.startsWith("java.lang.") && value !is String)) return

            var current: Class<*>? = value.javaClass
            while (current != null && current != Any::class.java) {
                for (field in current.declaredFields) {
                    if (Modifier.isStatic(field.modifiers)) continue
                    val fieldValue = runCatching {
                        field.isAccessible = true
                        field.get(value)
                    }.getOrNull() ?: continue
                    val name = field.name.lowercase(Locale.ROOT)
                    when (fieldValue) {
                        is File -> inspect(fieldValue, depth + 1)
                        is ByteArray -> if (mediaKey == null && fieldValue.size == 32 &&
                            (name.contains("key") || current.simpleName.contains("Media", true))) {
                            mediaKey = normalizeMediaKey(fieldValue)
                        }
                        is String -> when {
                            name.contains("key") && normalizeMediaKey(fieldValue) != null ->
                                if (mediaKey == null) mediaKey = normalizeMediaKey(fieldValue)
                            fieldValue.startsWith("http://") || fieldValue.startsWith("https://") ->
                                if (url == null) url = fieldValue
                            fieldValue.startsWith("/") && (name.contains("direct") || fieldValue.contains("/mms/")) ->
                                if (directPath == null) directPath = fieldValue
                            fieldValue.contains('/') && !fieldValue.contains(' ') &&
                                (name.contains("mime") || fieldValue.startsWith("image/") || fieldValue.startsWith("video/")) ->
                                if (mimeType == null) mimeType = fieldValue
                        }
                        is Long -> if (fieldValue > fileLength && (name.contains("length") || name.contains("size"))) fileLength = fieldValue
                        is Int -> if (fieldValue > fileLength && (name.contains("length") || name.contains("size"))) fileLength = fieldValue.toLong()
                        else -> if (!fieldValue.javaClass.isPrimitive &&
                            !fieldValue.javaClass.name.startsWith("java.") &&
                            (depth == 0 || name.contains("media") || fieldValue.javaClass.name.contains("Media", true))) {
                            inspect(fieldValue, depth + 1)
                        }
                    }
                }
                current = current.superclass
            }
        }

        inspect(message, 0)
        return MediaInfo(url, mimeType, mediaKey, directPath, fileLength, localFile)
    }

    private fun normalizeMediaKey(value: Any?): String? {
        val bytes = when (value) {
            is ByteArray -> if (value.size == 32) value
                else return normalizeMediaKey(value.toString(Charsets.UTF_8))
            is String -> {
                val cleaned = value.trim()
                if (cleaned.length == 64 && cleaned.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) {
                    return cleaned.uppercase(Locale.ROOT)
                }
                decodeMediaKeyString(cleaned)
            }
            else -> null
        } ?: return null
        if (bytes.size != 32) return null
        return bytes.joinToString("") { "%02X".format(Locale.ROOT, it.toInt() and 0xff) }
    }

    private fun decodeMediaKeyString(value: String): ByteArray? {
        if (value.isBlank()) return null
        for (flags in intArrayOf(Base64.DEFAULT, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)) {
            val decoded = runCatching { Base64.decode(value, flags) }.getOrNull()
            if (decoded?.size == 32) return decoded
        }
        return null
    }

    private fun inferMimeType(file: File?): String {
        val name = file?.name?.lowercase(Locale.ROOT).orEmpty()
        return if (name.endsWith(".mp4") || name.endsWith(".mkv") || name.endsWith(".3gp") ||
            name.endsWith(".webm") || name.endsWith(".mov")) "video/mp4" else "image/jpeg"
    }

    private fun extractBitmapFromView(view: View?): Bitmap? {
        if (view == null) return null
        if (view is ImageView) {
            val d = view.drawable
            if (d is BitmapDrawable && d.bitmap != null && !d.bitmap.isRecycled) {
                return d.bitmap
            }
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                val found = extractBitmapFromView(view.getChildAt(i))
                if (found != null) return found
            }
        }
        return null
    }

    private fun getWaexId(context: Context, name: String): Int {
        return HostResourceIds.id(context, name)
    }

    private fun dipToPixels(context: Context, dip: Float): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, dip, context.resources.displayMetrics
        ).toInt()
    }

    companion object {
        private const val TAG_SIDE_BTN = 0x7f0f7b21
        private const val TAG_SIDE_ITEM = 0x7f0f7b22
        private const val TAG_SIDE_ALWAYS = 0x7f0f7b23
        private const val KIND_NONE = 0
        private const val KIND_IMAGE = 1
        private const val KIND_VIDEO = 2
        private val rowKindCache = java.util.concurrent.ConcurrentHashMap<Int, Int>()
        private const val SIDE_BTN_SIZE_DP = 32f
        private const val SIDE_BTN_MARGIN_DP = 6f
        private val KEY_ID_REGEX = Regex("(?:messageId|messageID|keyId|id)=([A-Za-z0-9_-]{6,})")

        private val CONTROL_IDS = listOf(
            "invisible_press_surface", "video_control_frame_view", "control_frame_new",
            "control_frame", "control_frame_view", "mms_control_frame_new", "mms_control_frame"
        )

        private val mainHandler = Handler(Looper.getMainLooper())
        @Volatile
        private var previewExecutor: ThreadPoolExecutor = createPreviewExecutor()

        private fun createPreviewExecutor(): ThreadPoolExecutor =
            ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue(1), { runnable ->
                Thread(runnable, "WAEX-MediaPreview").apply { isDaemon = true }
            })

        private fun getPreviewExecutor(): ThreadPoolExecutor {
            var executor = previewExecutor
            if (!executor.isShutdown && !executor.isTerminated) return executor
            synchronized(MediaPreviewHook::class.java) {
                executor = previewExecutor
                if (executor.isShutdown || executor.isTerminated) {
                    executor = createPreviewExecutor()
                    previewExecutor = executor
                }
                return executor
            }
        }
    }

    /** Store the zoom relative to fit-center, so panning never exposes an empty edge. */
    private class ZoomableImageView(context: Context) : ImageView(context) {
        private var zoom = 1f
        private var dx = 0f
        private var dy = 0f
        private val transform = Matrix()

        private fun place(factor: Float, focusX: Float, focusY: Float) {
            val image = drawable ?: return
            if (width <= 0 || height <= 0 || image.intrinsicWidth <= 0 || image.intrinsicHeight <= 0) return
            val fit = minOf(width.toFloat() / image.intrinsicWidth, height.toFloat() / image.intrinsicHeight)
            val next = (zoom * factor).coerceIn(.5f, maxOf(2.5f, 10f / fit))
            val ratio = next / zoom
            val scale = fit * next
            fun axis(center: Float, extent: Float, pan: Float, pivot: Float): Float {
                val limit = (extent / 2 - center).coerceAtLeast(0f)
                return (ratio * pan + (1 - ratio) * (pivot - center)).coerceIn(-limit, limit)
            }
            val w = scale * image.intrinsicWidth
            val h = scale * image.intrinsicHeight
            dx = axis(width / 2f, w, dx, focusX)
            dy = axis(height / 2f, h, dy, focusY)
            zoom = next
            transform.setScale(scale, scale)
            transform.postTranslate((width - w) / 2 + dx, (height - h) / 2 + dy)
            imageMatrix = transform
        }

        private val pinch = android.view.ScaleGestureDetector(context,
            object : android.view.ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: android.view.ScaleGestureDetector): Boolean {
                    place(detector.scaleFactor, detector.focusX, detector.focusY)
                    return true
                }
            }).apply { isQuickScaleEnabled = false }

        private val gestures = android.view.GestureDetector(context,
            object : android.view.GestureDetector.SimpleOnGestureListener() {
                override fun onDown(e: MotionEvent) = true
                override fun onDoubleTap(e: MotionEvent): Boolean {
                    place((if (zoom > 1f) 1f else 2.5f) / zoom, e.x, e.y)
                    return true
                }
                override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
                    if (pinch.isInProgress || zoom <= 1f) return false
                    dx -= distanceX
                    dy -= distanceY
                    place(1f, 0f, 0f)
                    return true
                }
            })

        init { scaleType = ScaleType.MATRIX }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (event.pointerCount > 1) parent?.requestDisallowInterceptTouchEvent(true)
            pinch.onTouchEvent(event)
            gestures.onTouchEvent(event)
            return true
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            dx = 0f
            dy = 0f
            zoom = 1f
            place(1f, 0f, 0f)
        }
    }
}
