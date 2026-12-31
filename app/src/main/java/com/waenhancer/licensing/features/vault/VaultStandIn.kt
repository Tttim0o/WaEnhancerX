package com.waenhancer.licensing.features.vault

import android.content.Context
import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import android.os.Bundle
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle

/*
 * Test-build stand-in for the private Pro vault media module: no media is captured, kept or
 * shown, so preserved messages stay text-only. Never part of main or an upstream PR.
 */
object VaultMedia {
    class Viewer {
        val compact: Boolean get() = false
        val isAudio: Boolean get() = false
        fun caption(text: String?): String? = text
    }

    class Pending : java.io.Closeable {
        fun attach(bundle: Bundle) {}
        fun confirmed(response: Bundle): Boolean = true
        override fun close() {}
    }

    class Index {
        fun find(jid: String?, id: String?, fromMe: Boolean, text: String?): Viewer? = null
    }

    @JvmStatic fun index(context: Context): Index? = null

    @JvmStatic fun capture(context: Context, prefs: SharedPreferences, db: SQLiteDatabase, rowId: Long, type: Int): Pending? = null

    @JvmStatic fun publish(context: Context, all: MutableMap<String, Any?>) {}

    @JvmStatic fun filter(context: Context, key: String?, value: Any?): Any? = value

    @JvmStatic fun receive(context: Context, prefs: SharedPreferences, target: String?, extras: Bundle, result: Bundle): Boolean = false
}

@Composable
fun VaultMediaSetting(
    pro: Boolean,
    refresh: Int,
    activate: () -> Unit,
    read: (String) -> Boolean,
    write: (String, Boolean) -> Unit,
    title: TextStyle,
    description: TextStyle,
    modifier: Modifier = Modifier,
    badge: @Composable (Boolean) -> Unit = {},
    toggle: @Composable (Boolean, Boolean, (Boolean) -> Unit) -> Unit = { _, _, _ -> }
) {}

@Composable
fun VaultPlaybackHost(pro: Boolean, content: @Composable () -> Unit) = content()

@Composable
fun VaultAttachment(attachment: VaultMedia.Viewer, textColor: Color, timestampColor: Color) {}
