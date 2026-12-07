package com.waenhancer.ui.screens.calls

import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.waenhancer.app.R
import com.waenhancer.calls.CallRecordingRules
import com.waenhancer.calls.CallRecordingStore
import com.waenhancer.calls.RecordingCleanup
import com.waenhancer.ui.components.StitchSwitch
import com.waenhancer.ui.designsystem.WaexIcons
import com.waenhancer.ui.designsystem.WaexTheme
import com.waenhancer.ui.navigation.LocalWaexPreferenceManager
import com.waenhancer.utils.UiText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * How the record button on WhatsApp's call screen looks and behaves, with a live preview.
 * Every value is a string or boolean preference read by CallRecordingHook at each call.
 */
@Composable
fun CallRecordButtonCustomization() {
    val prefs = LocalWaexPreferenceManager.current
    val epoch = prefs.targetEpoch
    var style by remember(epoch) { mutableStateOf(prefs.getString("call_recording_button_style", "native") ?: "native") }
    var position by remember(epoch) { mutableStateOf(prefs.getString("call_recording_button_position", "top_end") ?: "top_end") }
    var size by remember(epoch) { mutableStateOf(prefs.getString("call_recording_button_size", "normal") ?: "normal") }
    var opacity by remember(epoch) { mutableStateOf(prefs.getString("call_recording_button_opacity", "100") ?: "100") }
    var drag by remember(epoch) { mutableStateOf(prefs.getBoolean("call_recording_button_drag", true)) }
    var timer by remember(epoch) { mutableStateOf(prefs.getBoolean("call_recording_show_timer", true)) }
    var haptics by remember(epoch) { mutableStateOf(prefs.getBoolean("call_recording_haptics", true)) }
    var holdToStop by remember(epoch) { mutableStateOf(prefs.getBoolean("call_recording_hold_to_stop", false)) }
    var previewRecording by remember { mutableStateOf(false) }

    CustomizationCard(UiText.get(R.string.waex_ui_call_button_look, "BUTTON ON THE CALL SCREEN")) {
        CallScreenPreview(style, position, size, opacity.toIntOrNull() ?: 100, timer, previewRecording) {
            previewRecording = !previewRecording
        }
        Spacer(Modifier.height(4.dp))
        Text(
            UiText.get(R.string.waex_ui_call_button_preview_hint, "Tap the button in the preview to see it recording."),
            style = WaexTheme.typography.bodySm, color = WaexTheme.colors.onSurfaceVariant, fontSize = 11.sp,
            modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center
        )
        Divider()
        ChoiceRow(UiText.get(R.string.waex_ui_call_button_style, "Style"), style, listOf(
            "native" to UiText.get(R.string.waex_ui_call_button_style_native, "Like WhatsApp"),
            "pill" to UiText.get(R.string.waex_ui_call_button_style_pill, "Pill"),
            "dot" to UiText.get(R.string.waex_ui_call_button_style_dot, "Small dot")
        )) { style = it; prefs.putString("call_recording_button_style", it) }
        ChoiceRow(UiText.get(R.string.waex_ui_call_button_position, "Position"), position, listOf(
            "top_start" to UiText.get(R.string.waex_ui_pos_top_left, "Top left"),
            "top_center" to UiText.get(R.string.waex_ui_pos_top_center, "Top"),
            "top_end" to UiText.get(R.string.waex_ui_pos_top_right, "Top right"),
            "bottom_start" to UiText.get(R.string.waex_ui_pos_bottom_left, "Bottom left"),
            "bottom_end" to UiText.get(R.string.waex_ui_pos_bottom_right, "Bottom right")
        )) {
            position = it
            prefs.putString("call_recording_button_position", it)
            prefs.putString("call_recording_button_reset", System.currentTimeMillis().toString())
        }
        ChoiceRow(UiText.get(R.string.waex_ui_call_button_size, "Size"), size, listOf(
            "small" to UiText.get(R.string.waex_ui_size_small, "Small"),
            "normal" to UiText.get(R.string.waex_ui_size_normal, "Normal"),
            "large" to UiText.get(R.string.waex_ui_size_large, "Large")
        )) { size = it; prefs.putString("call_recording_button_size", it) }
        ChoiceRow(UiText.get(R.string.waex_ui_call_button_opacity, "Visibility"), opacity, listOf(
            "100" to "100 %", "75" to "75 %", "50" to "50 %", "35" to "35 %"
        )) { opacity = it; prefs.putString("call_recording_button_opacity", it) }
        Divider()
        SwitchRow(UiText.get(R.string.waex_ui_call_button_timer, "Show recording time"),
            UiText.get(R.string.waex_ui_call_button_timer_desc, "A running timer with a blinking red dot."), timer) {
            timer = it; prefs.putBoolean("call_recording_show_timer", it)
        }
        SwitchRow(UiText.get(R.string.waex_ui_call_button_drag, "Move by dragging"),
            UiText.get(R.string.waex_ui_call_button_drag_desc, "Drag the button anywhere on the call screen; it stays there for the next calls."), drag) {
            drag = it; prefs.putBoolean("call_recording_button_drag", it)
        }
        SwitchRow(UiText.get(R.string.waex_ui_call_button_haptics, "Vibrate on tap"),
            UiText.get(R.string.waex_ui_call_button_haptics_desc, "A short tick when recording starts or stops."), haptics) {
            haptics = it; prefs.putBoolean("call_recording_haptics", it)
        }
        SwitchRow(UiText.get(R.string.waex_ui_call_button_hold, "Hold to stop"),
            UiText.get(R.string.waex_ui_call_button_hold_desc, "Prevents stopping a recording by an accidental tap."), holdToStop) {
            holdToStop = it; prefs.putBoolean("call_recording_hold_to_stop", it)
        }
        Spacer(Modifier.height(6.dp))
        val colors = WaexTheme.colors
        Text(
            UiText.get(R.string.waex_ui_call_button_reset, "Put the button back in its corner"),
            color = colors.primary, fontWeight = FontWeight.SemiBold, fontSize = 13.sp,
            modifier = Modifier
                .clip(WaexTheme.radius.defaultShape)
                .clickable { prefs.putString("call_recording_button_reset", System.currentTimeMillis().toString()) }
                .padding(vertical = 8.dp, horizontal = 4.dp)
        )
    }
}

/** When and how recordings are made and kept. */
@Composable
fun CallRecordingBehaviourCustomization(autoStart: Boolean) {
    val prefs = LocalWaexPreferenceManager.current
    val epoch = prefs.targetEpoch
    var quality by remember(epoch) { mutableStateOf(prefs.getString("call_recording_quality", "normal") ?: "normal") }
    var delay by remember(epoch) { mutableStateOf(prefs.getString("call_recording_start_delay", "2") ?: "2") }
    var direction by remember(epoch) { mutableStateOf(prefs.getString("call_recording_direction", "both") ?: "both") }
    var minimum by remember(epoch) { mutableStateOf(prefs.getString("call_recording_min_seconds", "0") ?: "0") }
    var toast by remember(epoch) { mutableStateOf(prefs.getBoolean("call_recording_saved_toast", true)) }
    var bothSides by remember(epoch) { mutableStateOf(prefs.getBoolean("call_recording_whatsapp_audio", true)) }
    var transcribe by remember(epoch) { mutableStateOf(prefs.getBoolean("call_recording_transcribe", false)) }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        CustomizationCard(UiText.get(R.string.waex_ui_call_recording_behaviour, "RECORDING BEHAVIOUR")) {
            ChoiceRow(UiText.get(R.string.waex_ui_call_quality, "Quality"), quality, listOf(
                "low" to UiText.get(R.string.waex_ui_quality_low, "Small files"),
                "normal" to UiText.get(R.string.waex_ui_quality_normal, "Normal"),
                "high" to UiText.get(R.string.waex_ui_quality_high, "High")
            )) { quality = it; prefs.putString("call_recording_quality", it) }
            if (autoStart) {
                ChoiceRow(UiText.get(R.string.waex_ui_call_auto_which, "Record by itself"), direction, listOf(
                    "both" to UiText.get(R.string.waex_ui_calls_all, "All calls"),
                    "incoming" to UiText.get(R.string.waex_ui_calls_incoming, "Incoming"),
                    "outgoing" to UiText.get(R.string.waex_ui_calls_outgoing, "Outgoing")
                )) { direction = it; prefs.putString("call_recording_direction", it) }
                ChoiceRow(UiText.get(R.string.waex_ui_call_start_after, "Start after the call connects"), delay, listOf(
                    "0" to UiText.get(R.string.waex_ui_at_once, "At once"), "2" to "2 s", "5" to "5 s", "10" to "10 s"
                )) { delay = it; prefs.putString("call_recording_start_delay", it) }
            }
            ChoiceRow(UiText.get(R.string.waex_ui_call_min_length, "Don't keep recordings shorter than"), minimum, listOf(
                "0" to UiText.get(R.string.waex_ui_keep_all, "Keep all"), "5" to "5 s", "15" to "15 s", "30" to "30 s"
            )) { minimum = it; prefs.putString("call_recording_min_seconds", it) }
            Divider()
            SwitchRow(UiText.get(R.string.waex_ui_call_both_sides, "Record both sides from WhatsApp's audio"),
                UiText.get(R.string.waex_ui_call_both_sides_desc, "Takes the sound straight from the call, so the other person is recorded too. If this WhatsApp version does not allow it, the microphone is used after 3 seconds."), bothSides) {
                bothSides = it; prefs.putBoolean("call_recording_whatsapp_audio", it)
            }
            SwitchRow(UiText.get(R.string.waex_ui_call_saved_toast, "Say when a recording is saved"),
                UiText.get(R.string.waex_ui_call_saved_toast_desc, "A short message with the length after the call."), toast) {
                toast = it; prefs.putBoolean("call_recording_saved_toast", it)
            }
            SwitchRow(UiText.get(R.string.waex_ui_call_transcribe, "Transcribe recordings automatically"),
                UiText.get(R.string.waex_ui_call_transcribe_desc, "After each call the recording is sent to the speech-to-text service set up under Voice note transcription. Long calls take a while."), transcribe) {
                transcribe = it; prefs.putBoolean("call_recording_transcribe", it)
            }
        }
        CallRecordingKeepCustomization()
        CallRecordingRulesCustomization()
    }
}

/** Automatic cleanup of old or excess recordings in WAEX's own recording folder. */
@Composable
private fun CallRecordingKeepCustomization() {
    val prefs = LocalWaexPreferenceManager.current
    val epoch = prefs.targetEpoch
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val colors = WaexTheme.colors
    var keepDays by remember(epoch) { mutableStateOf(prefs.getString("call_recording_keep_days", "0") ?: "0") }
    var maxMb by remember(epoch) { mutableStateOf(prefs.getString("call_recording_max_mb", "0") ?: "0") }
    var cleaning by remember { mutableStateOf(false) }

    CustomizationCard(UiText.get(R.string.waex_ui_call_keep_title, "KEEPING RECORDINGS")) {
        ChoiceRow(UiText.get(R.string.waex_ui_call_keep_days, "Delete recordings older than"), keepDays, listOf(
            "0" to UiText.get(R.string.waex_ui_call_keep_never, "Never"),
            "7" to UiText.get(R.string.waex_ui_call_keep_7_days, "7 days"),
            "30" to UiText.get(R.string.waex_ui_call_keep_30_days, "30 days"),
            "90" to UiText.get(R.string.waex_ui_call_keep_90_days, "90 days"),
            "365" to UiText.get(R.string.waex_ui_call_keep_1_year, "1 year")
        )) { keepDays = it; prefs.putString("call_recording_keep_days", it) }
        ChoiceRow(UiText.get(R.string.waex_ui_call_keep_max, "Use at most"), maxMb, listOf(
            "0" to UiText.get(R.string.waex_ui_call_keep_no_limit, "No limit"),
            "500" to "500 MB", "1000" to "1 GB", "2000" to "2 GB", "5000" to "5 GB"
        )) { maxMb = it; prefs.putString("call_recording_max_mb", it) }
        Text(
            UiText.get(R.string.waex_ui_call_keep_note, "Checked after every call. Only WAEX's own recording folder is cleaned."),
            style = WaexTheme.typography.bodySm, color = colors.onSurfaceVariant, fontSize = 11.sp
        )
        Spacer(Modifier.height(6.dp))
        Text(
            if (cleaning) UiText.get(R.string.waex_ui_call_keep_cleaning, "Cleaning up…")
            else UiText.get(R.string.waex_ui_call_keep_clean_now, "Clean up now"),
            color = if (cleaning) colors.onSurfaceVariant else colors.primary,
            fontWeight = FontWeight.SemiBold, fontSize = 13.sp,
            modifier = Modifier
                .clip(WaexTheme.radius.defaultShape)
                .clickable(enabled = !cleaning) {
                    cleaning = true
                    val appContext = context.applicationContext
                    val target = prefs.editedTargetPackage
                    scope.launch {
                        val removed = withContext(Dispatchers.IO) {
                            runCatching { RecordingCleanup.run(appContext, target) }.getOrDefault(-1)
                        }
                        cleaning = false
                        val message = when {
                            removed < 0 -> UiText.get(R.string.waex_ui_call_keep_clean_failed, "Could not clean up the recordings.")
                            removed == 0 -> UiText.get(R.string.waex_ui_call_keep_clean_nothing, "Nothing to clean up.")
                            else -> UiText.quantity(R.plurals.waex_recordings_cleaned, removed, "Deleted %d recording(s)", removed)
                        }
                        Toast.makeText(appContext, message, Toast.LENGTH_SHORT).show()
                    }
                }
                .padding(vertical = 8.dp, horizontal = 4.dp)
        )
    }
}

/** Contacts that are always or never recorded automatically, by phone number or private (@lid) id. */
@Composable
private fun CallRecordingRulesCustomization() {
    val prefs = LocalWaexPreferenceManager.current
    val epoch = prefs.targetEpoch
    val context = LocalContext.current
    val colors = WaexTheme.colors
    var always by remember(epoch) { mutableStateOf(prefs.getString(CallRecordingRules.PREF_ALWAYS, "") ?: "") }
    var never by remember(epoch) { mutableStateOf(prefs.getString(CallRecordingRules.PREF_NEVER, "") ?: "") }
    var names by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var number by remember { mutableStateOf("") }
    var numberError by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        val appContext = context.applicationContext
        names = withContext(Dispatchers.IO) {
            runCatching {
                CallRecordingStore.get(appContext).all()
                    .mapNotNull { record ->
                        val entry = CallRecordingRules.entryFor(record.contactJid) ?: return@mapNotNull null
                        record.contactName.takeIf { it.isNotBlank() }?.let { entry to it }
                    }
                    .toMap()
            }.getOrDefault(emptyMap())
        }
    }

    fun save() {
        prefs.putString(CallRecordingRules.PREF_ALWAYS, always)
        prefs.putString(CallRecordingRules.PREF_NEVER, never)
    }
    fun put(entry: String, toAlways: Boolean) {
        if (toAlways) {
            always = CallRecordingRules.with(always, entry); never = CallRecordingRules.without(never, entry)
        } else {
            never = CallRecordingRules.with(never, entry); always = CallRecordingRules.without(always, entry)
        }
        save()
    }
    fun remove(entry: String, fromAlways: Boolean) {
        if (fromAlways) always = CallRecordingRules.without(always, entry) else never = CallRecordingRules.without(never, entry)
        save()
    }
    fun addTyped(toAlways: Boolean) {
        val entry = CallRecordingRules.normalizeNumber(number)
        if (entry == null) { numberError = true; return }
        put(entry, toAlways)
        number = ""
        numberError = false
    }

    CustomizationCard(UiText.get(R.string.waex_ui_call_rules_title, "PER-CONTACT RULES")) {
        Text(
            UiText.get(R.string.waex_ui_call_rules_desc, "Always record: recorded by itself even when automatic recording is off or the direction does not match. Never record: no automatic recording; the button still works."),
            style = WaexTheme.typography.bodyMd, color = colors.onSurfaceVariant, fontSize = 12.sp
        )
        Divider()
        RuleList(UiText.get(R.string.waex_ui_call_rule_always, "Always record"),
            CallRecordingRules.parse(always).toList(), names) { remove(it, true) }
        Spacer(Modifier.height(10.dp))
        RuleList(UiText.get(R.string.waex_ui_call_rule_never, "Never record"),
            CallRecordingRules.parse(never).toList(), names) { remove(it, false) }
        Divider()
        OutlinedTextField(
            value = number,
            onValueChange = { number = it; numberError = false },
            label = { Text(UiText.get(R.string.waex_ui_call_rule_number, "Phone number with country code")) },
            singleLine = true,
            isError = numberError,
            supportingText = if (numberError) {
                { Text(UiText.get(R.string.waex_ui_number_chat_invalid, "Add the country code, for example +421…")) }
            } else null,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(Modifier.height(8.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            RuleButton(UiText.get(R.string.waex_ui_call_rule_add_always, "Always"), Modifier.weight(1f)) { addTyped(true) }
            RuleButton(UiText.get(R.string.waex_ui_call_rule_add_never, "Never"), Modifier.weight(1f)) { addTyped(false) }
        }
    }
}

@Composable
private fun RuleList(title: String, entries: List<String>, names: Map<String, String>, onRemove: (String) -> Unit) {
    val colors = WaexTheme.colors
    Text(title, style = WaexTheme.typography.bodyMd, fontWeight = FontWeight.SemiBold,
        color = colors.onSurface, fontSize = 13.sp)
    Spacer(Modifier.height(4.dp))
    if (entries.isEmpty()) {
        Text(UiText.get(R.string.waex_ui_call_rule_empty, "Nobody yet"),
            style = WaexTheme.typography.bodySm, color = colors.onSurfaceVariant, fontSize = 12.sp)
        return
    }
    entries.forEach { entry ->
        val isPrivate = entry.endsWith("@lid")
        val number = if (isPrivate) null else "+$entry"
        val name = names[entry]
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(name ?: number ?: UiText.get(R.string.waex_ui_call_rule_private_number, "Private number"),
                    style = WaexTheme.typography.bodyMd, color = colors.onSurface, fontSize = 13.sp, maxLines = 1)
                if (name != null && number != null) {
                    Text(number, style = WaexTheme.typography.bodySm, color = colors.onSurfaceVariant, fontSize = 11.sp)
                }
            }
            IconButton(onClick = { onRemove(entry) }, modifier = Modifier.size(36.dp)) {
                Icon(WaexIcons.Clear, contentDescription = UiText.get(R.string.waex_ui_call_rule_remove, "Remove"),
                    tint = colors.onSurfaceVariant, modifier = Modifier.size(18.dp))
            }
        }
    }
}

@Composable
private fun RuleButton(label: String, modifier: Modifier, onClick: () -> Unit) {
    val colors = WaexTheme.colors
    val radius = WaexTheme.radius
    Box(
        modifier = modifier
            .clip(radius.defaultShape)
            .background(colors.primary.copy(alpha = 0.12f))
            .border(1.dp, colors.primary, radius.defaultShape)
            .clickable(onClick = onClick)
            .padding(vertical = 10.dp, horizontal = 6.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(label, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = colors.primary, textAlign = TextAlign.Center)
    }
}

// ─── Building blocks ────────────────────────────────────────────────────

@Composable
private fun CustomizationCard(title: String, content: @Composable () -> Unit) {
    val colors = WaexTheme.colors
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = title, style = WaexTheme.typography.labelSm, fontWeight = FontWeight.Bold,
            color = colors.onSurfaceVariant, modifier = Modifier.padding(start = 4.dp)
        )
        Surface(
            shape = WaexTheme.radius.bentoCardShape, color = colors.surfaceDim,
            border = BorderStroke(1.dp, colors.outlineVariant), modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(16.dp)) { content() }
        }
    }
}

@Composable
private fun Divider() {
    Spacer(Modifier.height(12.dp))
    HorizontalDivider(color = WaexTheme.colors.outlineVariant.copy(alpha = 0.5f), thickness = 1.dp)
    Spacer(Modifier.height(12.dp))
}

@Composable
private fun ChoiceRow(title: String, selected: String, options: List<Pair<String, String>>, onPick: (String) -> Unit) {
    val colors = WaexTheme.colors
    val radius = WaexTheme.radius
    Text(title, style = WaexTheme.typography.bodyMd, fontWeight = FontWeight.SemiBold,
        color = colors.onSurface, fontSize = 13.sp)
    Spacer(Modifier.height(8.dp))
    // Up to three per line, so long labels stay readable on narrow phones.
    options.chunked(if (options.size == 4) 4 else 3).forEach { line ->
        Row(Modifier.fillMaxWidth().padding(bottom = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            line.forEach { (key, label) ->
                val active = key == selected
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(radius.defaultShape)
                        .background(if (active) colors.primary.copy(alpha = 0.12f) else colors.surface)
                        .border(1.dp, if (active) colors.primary else colors.outlineVariant, radius.defaultShape)
                        .clickable { onPick(key) }
                        .padding(vertical = 9.dp, horizontal = 6.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(label, fontSize = 12.sp, textAlign = TextAlign.Center,
                        fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                        color = if (active) colors.primary else colors.onSurface)
                }
            }
            repeat((if (options.size == 4) 4 else 3) - line.size) { Spacer(Modifier.weight(1f)) }
        }
    }
    Spacer(Modifier.height(4.dp))
}

@Composable
private fun SwitchRow(title: String, description: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    val colors = WaexTheme.colors
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = WaexTheme.typography.bodyMd, fontWeight = FontWeight.SemiBold, color = colors.onSurface)
            Text(description, style = WaexTheme.typography.bodyMd, color = colors.onSurfaceVariant, fontSize = 12.sp)
        }
        Spacer(Modifier.width(10.dp))
        StitchSwitch(checked = checked, onCheckedChange = onChange)
    }
}

/** A small drawing of a WhatsApp call screen with the button where it will appear. */
@Composable
private fun CallScreenPreview(
    style: String, position: String, size: String, opacity: Int, timer: Boolean,
    recording: Boolean, onTap: () -> Unit
) {
    val scale = when (size) { "small" -> 0.8f; "large" -> 1.25f; else -> 1f } * 0.62f
    fun d(v: Float): Dp = (v * scale).dp
    val red = Color(0xFFE53935)
    Box(
        Modifier
            .fillMaxWidth()
            .height(300.dp)
            .clip(RoundedCornerShape(18.dp))
            .background(Color(0xFF0B141A))
    ) {
        // WhatsApp's call screen: name and status at the top, round controls at the bottom.
        Column(Modifier.fillMaxWidth().padding(top = 26.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.size(54.dp).clip(CircleShape).background(Color(0xFF2A3942)))
            Spacer(Modifier.height(8.dp))
            Box(Modifier.width(96.dp).height(10.dp).clip(RoundedCornerShape(5.dp)).background(Color(0xFFE9EDEF)))
            Spacer(Modifier.height(6.dp))
            Box(Modifier.width(44.dp).height(7.dp).clip(RoundedCornerShape(4.dp)).background(Color(0xFF8696A0)))
        }
        Row(
            Modifier.align(Alignment.BottomCenter).padding(bottom = 18.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            repeat(3) { Box(Modifier.size(36.dp).clip(CircleShape).background(Color(0x33FFFFFF))) }
            Box(Modifier.size(36.dp).clip(CircleShape).background(Color(0xFFF15C6D)))
        }
        val alignment = when (position) {
            "top_start" -> Alignment.TopStart
            "top_center" -> Alignment.TopCenter
            "bottom_start" -> Alignment.BottomStart
            "bottom_end" -> Alignment.BottomEnd
            else -> Alignment.TopEnd
        }
        val pad = if (position.startsWith("bottom")) Modifier.padding(start = 12.dp, end = 12.dp, bottom = 74.dp)
        else Modifier.padding(start = 12.dp, end = 12.dp, top = 110.dp)
        Box(Modifier.align(alignment).then(pad).alpha(opacity / 100f).clickable(onClick = onTap)) {
            when (style) {
                "pill" -> Row(
                    Modifier.clip(RoundedCornerShape(50)).background(if (recording) red.copy(alpha = 0.93f) else Color(0x66000000))
                        .padding(horizontal = d(12f), vertical = d(7f)),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(Modifier.size(d(10f)).clip(CircleShape).background(if (recording) Color.White else Color(0xFFF15C6D)))
                    Spacer(Modifier.width(d(8f)))
                    Text(if (recording) (if (timer) "REC 0:42" else "REC") else UiText.get(R.string.waex_ui_record_word, "Record"),
                        color = Color.White, fontWeight = FontWeight.Bold, fontSize = (13 * scale).sp)
                }
                "dot" -> Row(verticalAlignment = Alignment.CenterVertically) {
                    if (recording) {
                        Box(Modifier.size(d(14f)).clip(CircleShape).background(red))
                        if (timer) {
                            Spacer(Modifier.width(d(5f)))
                            Text("0:42", color = Color.White, fontWeight = FontWeight.Bold, fontSize = (11 * scale).sp)
                        }
                    } else {
                        Box(
                            Modifier.size(d(24f)).clip(CircleShape).background(Color(0x44000000))
                                .border(d(1.5f), Color(0xCCFFFFFF), CircleShape),
                            contentAlignment = Alignment.Center
                        ) { Box(Modifier.size(d(8f)).clip(CircleShape).background(Color(0xFFF15C6D))) }
                    }
                }
                else -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(
                        Modifier.size(d(56f)).clip(CircleShape).background(if (recording) Color.White else Color(0x33FFFFFF)),
                        contentAlignment = Alignment.Center
                    ) {
                        if (recording) {
                            Box(Modifier.size(d(17f)).clip(RoundedCornerShape(d(3f))).background(red))
                        } else {
                            Box(
                                Modifier.size(d(22f)).clip(CircleShape).border(d(2f), Color.White, CircleShape),
                                contentAlignment = Alignment.Center
                            ) { Box(Modifier.size(d(12f)).clip(CircleShape).background(Color(0xFFF15C6D))) }
                        }
                    }
                    Spacer(Modifier.height(d(5f)))
                    Text(if (recording && timer) "● 0:42" else if (recording) UiText.get(R.string.waex_ui_stop_word, "Stop")
                        else UiText.get(R.string.waex_ui_record_word, "Record"),
                        color = Color.White, fontSize = (12 * scale).sp)
                }
            }
        }
    }
}
