package org.ethioware.echo.pilot

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

/** First-run PIN creation (enter, then confirm) and the unlock screen. Shown full screen on navy. */
@Composable
internal fun PinScreen(vm: PilotViewModel, locale: String) {
    val creating = !vm.pinSet
    var first by rememberSaveable { mutableStateOf("") }
    var entry by rememberSaveable { mutableStateOf("") }
    var mismatch by rememberSaveable { mutableStateOf(false) }
    var resetting by rememberSaveable { mutableStateOf(false) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(vm.lockedUntil) { while (System.currentTimeMillis() < vm.lockedUntil) { now = System.currentTimeMillis(); delay(1000) }; now = System.currentTimeMillis() }
    val waitSeconds = ((vm.lockedUntil - now + 999) / 1000).coerceAtLeast(0)
    LaunchedEffect(vm.pinError) { if (vm.pinError != null) entry = "" }
    val title = when {
        !creating -> tr(locale, "Enter your PIN", "ፒንዎን ያስገቡ")
        first.isEmpty() -> tr(locale, "Create a 4-digit PIN", "ባለ 4 አሃዝ ፒን ይፍጠሩ")
        else -> tr(locale, "Enter the PIN again", "ፒኑን እንደገና ያስገቡ")
    }
    val hint = when {
        waitSeconds > 0 -> tr(locale, "Too many tries. Wait $waitSeconds s.", "ብዙ ሙከራዎች። $waitSeconds ሰከንድ ይጠብቁ።")
        mismatch -> tr(locale, "The PINs did not match. Start again.", "ፒኖቹ አልተመሳሰሉም። እንደገና ይጀምሩ።")
        vm.pinError != null -> tr(locale, "Wrong PIN. Try again.", "የተሳሳተ ፒን። እንደገና ይሞክሩ።")
        creating -> tr(locale, "The PIN protects your recordings on this phone. Don't use your birth year.", "ፒኑ በዚህ ስልክ ላይ ያሉ ቅጂዎችዎን ይጠብቃል። የትውልድ ዓመትዎን አይጠቀሙ።")
        else -> ""
    }
    fun submit(value: String) {
        when {
            !creating -> vm.unlock(value)
            first.isEmpty() -> { first = value; entry = ""; mismatch = false }
            value == first -> vm.createPin(value)
            else -> { first = ""; entry = ""; mismatch = true }
        }
    }
    Column(
        Modifier.fillMaxSize().background(PilotNavy).statusBarsPadding().verticalScroll(rememberScrollState()).padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(20.dp, Alignment.CenterVertically),
    ) {
        PilotGlyph(PilotIcon.Wave, Color.White, Modifier.size(40.dp))
        Text(title, color = Color.White, style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
        PinDots(entry.length)
        Text(hint, color = Color(0xFFD9E8EB), textAlign = TextAlign.Center, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        PinPad(enabled = !vm.busy && waitSeconds == 0L, locale = locale,
            onDigit = { digit ->
                if (entry.length < PinLock.LENGTH) {
                    entry += digit
                    if (entry.length == PinLock.LENGTH) { val value = entry; if (!creating) entry = ""; submit(value) }
                }
            },
            onDelete = { entry = entry.dropLast(1) })
        if (!creating) TextButton(onClick = { resetting = true }) { Text(tr(locale, "Forgot PIN?", "ፒኑን ረሱት?"), color = Color.White) }
    }
    if (resetting) AlertDialog(
        onDismissRequest = { resetting = false },
        title = { Text(tr(locale, "Reset PIN and erase recordings?", "ፒኑን ዳግም ያስጀምሩና ቅጂዎችን ይሰርዙ?")) },
        text = { Text(tr(locale, "To protect your lessons, a forgotten PIN can only be reset by permanently deleting all recordings, notes and reflections on this phone. Class settings remain.", "ትምህርቶችዎን ለመጠበቅ የተረሳ ፒን ዳግም የሚጀመረው በዚህ ስልክ ላይ ያሉትን ሁሉንም ቅጂዎች፣ ማስታወሻዎችና ምልከታዎች በቋሚነት በመሰረዝ ብቻ ነው። የክፍል ቅንብሮች ይቆያሉ።")) },
        confirmButton = { TextButton(onClick = { resetting = false; vm.resetPinAndData() }) { Text(tr(locale, "Erase and reset", "ሰርዝና ዳግም አስጀምር"), color = MaterialTheme.colorScheme.error) } },
        dismissButton = { TextButton(onClick = { resetting = false }) { Text(tr(locale, "Cancel", "ይቅር")) } },
    )
}

@Composable private fun PinDots(filled: Int) {
    Row(horizontalArrangement = Arrangement.spacedBy(16.dp), modifier = Modifier.semantics { contentDescription = "$filled of ${PinLock.LENGTH}" }) {
        repeat(PinLock.LENGTH) { index ->
            Box(Modifier.size(18.dp).border(2.dp, Color.White, CircleShape)
                .background(if (index < filled) Color.White else Color.Transparent, CircleShape))
        }
    }
}

@Composable private fun PinPad(enabled: Boolean, locale: String, onDigit: (Char) -> Unit, onDelete: () -> Unit) {
    val rows = listOf("123", "456", "789")
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        rows.forEach { row -> Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) { row.forEach { PinKey(it.toString(), enabled) { onDigit(it) } } } }
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Spacer(Modifier.size(72.dp))
            PinKey("0", enabled) { onDigit('0') }
            PinKey("⌫", enabled, tr(locale, "Delete digit", "አሃዝ ሰርዝ"), onDelete)
        }
    }
}

@Composable private fun PinKey(label: String, enabled: Boolean, description: String = label, click: () -> Unit) {
    Surface(onClick = click, enabled = enabled, shape = CircleShape, color = Color.White.copy(alpha = .12f), contentColor = Color.White,
        modifier = Modifier.size(72.dp).semantics { contentDescription = description }) {
        Box(contentAlignment = Alignment.Center) { Text(label, style = MaterialTheme.typography.headlineSmall) }
    }
}

/** Settings → Privacy: change the PIN after confirming the current one. */
@Composable internal fun ChangePinCard(vm: PilotViewModel, locale: String) {
    var current by rememberSaveable { mutableStateOf("") }
    var next by rememberSaveable { mutableStateOf("") }
    var result by remember { mutableStateOf<Boolean?>(null) }
    PilotCard {
        Text(tr(locale, "App PIN", "የመተግበሪያ ፒን"), style = MaterialTheme.typography.titleMedium)
        Text(tr(locale, "Echo asks for the PIN when it opens and after a minute in the background.", "Echo ሲከፈትና ከአንድ ደቂቃ በኋላ ከበስተጀርባ ሲመለስ ፒኑን ይጠይቃል።"), color = PilotMuted)
        val digits = { value: String -> value.filter(Char::isDigit).take(PinLock.LENGTH) }
        OutlinedTextField(current, { current = digits(it) }, label = { Text(tr(locale, "Current PIN", "የአሁኑ ፒን")) }, singleLine = true,
            visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.NumberPassword),
            modifier = Modifier.fillMaxWidth())
        OutlinedTextField(next, { next = digits(it) }, label = { Text(tr(locale, "New PIN", "አዲስ ፒን")) }, singleLine = true,
            visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.NumberPassword),
            modifier = Modifier.fillMaxWidth())
        Button(onClick = { vm.changePin(current, next) { ok -> result = ok; if (ok) { current = ""; next = "" } } },
            enabled = !vm.busy && PinLock.valid(current) && PinLock.valid(next)) { Text(tr(locale, "Change PIN", "ፒን ቀይር")) }
        result?.let { Text(if (it) tr(locale, "PIN changed.", "ፒኑ ተቀይሯል።") else tr(locale, "Current PIN is wrong.", "የአሁኑ ፒን ትክክል አይደለም።"),
            color = if (it) PilotMuted else MaterialTheme.colorScheme.error) }
    }
}

/** One-time question after setup, and the same switch in Settings → Privacy. */
@Composable internal fun AnalyticsConsentDialog(vm: PilotViewModel, locale: String) = AlertDialog(
    onDismissRequest = {},
    title = { Text(tr(locale, "Help improve Echo?", "Echo እንዲሻሻል ይርዱ?")) },
    text = { Text(analyticsExplanation(locale)) },
    confirmButton = { TextButton(onClick = { vm.setAnalytics(true) }) { Text(tr(locale, "Allow", "ፍቀድ")) } },
    dismissButton = { TextButton(onClick = { vm.setAnalytics(false) }) { Text(tr(locale, "No thanks", "አይ፣ አመሰግናለሁ")) } },
)

internal fun analyticsExplanation(locale: String) = tr(locale,
    "Echo can send the team which buttons you use and a screen recording with all text and pictures hidden. It never sends lesson audio, names, notes or ratings text. You can turn this off in Settings at any time.",
    "Echo የትኞቹን ቁልፎች እንደሚጠቀሙና ሁሉም ጽሑፍና ምስሎች የተደበቁበት የማያ ቅጂ ለቡድኑ ሊልክ ይችላል። የትምህርት ድምጽ፣ ስሞች፣ ማስታወሻዎች ወይም የጽሑፍ ደረጃዎች ፈጽሞ አይላክም። በቅንብሮች ውስጥ በማንኛውም ጊዜ ማጥፋት ይችላሉ።")

@Composable internal fun AnalyticsSettings(vm: PilotViewModel, locale: String) {
    if (!Analytics.available) return
    PilotCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(tr(locale, "Share app usage", "የመተግበሪያ አጠቃቀምን አጋራ"), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            Switch(vm.analyticsConsent == true, onCheckedChange = vm::setAnalytics)
        }
        Text(analyticsExplanation(locale), color = PilotMuted, style = MaterialTheme.typography.bodySmall)
        Analytics.supportId()?.let { Text(tr(locale, "Support ID: $it", "የድጋፍ መለያ፦ $it"), color = PilotMuted, style = MaterialTheme.typography.bodySmall) }
    }
}

/** Name a recording. Blank keeps the automatic subject-and-date name. */
@Composable internal fun RenameDialog(current: String, locale: String, prompt: Boolean, onSave: (String) -> Unit, onDismiss: () -> Unit) {
    var value by rememberSaveable { mutableStateOf(current) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (prompt) tr(locale, "Name this recording", "ይህን ቅጂ ይሰይሙ") else tr(locale, "Rename recording", "ቅጂውን እንደገና ይሰይሙ")) },
        text = {
            OutlinedTextField(value, { value = it.replace('\n', ' ').take(MAX_TITLE) }, singleLine = true,
                label = { Text(tr(locale, "Recording name", "የቅጂ ስም")) },
                supportingText = { Text(tr(locale, "For example: Grade 2 reading, week 1. Leave out learner names.", "ለምሳሌ፦ 2ኛ ክፍል ንባብ፣ 1ኛ ሳምንት። የተማሪዎችን ስም አያካትቱ።")) },
                modifier = Modifier.fillMaxWidth())
        },
        confirmButton = { TextButton(onClick = { onSave(value) }) { Text(tr(locale, "Save", "አስቀምጥ")) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(if (prompt) tr(locale, "Skip", "ዝለል") else tr(locale, "Cancel", "ይቅር")) } },
    )
}

/** Stop confirmation: an accidental tap on the big red button must not end the lesson. */
@Composable internal fun StopRecordingDialog(locale: String, onStop: () -> Unit, onKeep: () -> Unit) = AlertDialog(
    onDismissRequest = onKeep,
    title = { Text(tr(locale, "Stop recording?", "መቅዳቱ ይቁም?")) },
    text = { Text(tr(locale, "The lesson recorded so far is saved on this phone. To continue recording, tap Keep recording.", "እስካሁን የተቀዳው ትምህርት በዚህ ስልክ ላይ ይቀመጣል። መቅዳቱን ለመቀጠል «መቅዳት ቀጥል» የሚለውን ይንኩ።")) },
    confirmButton = { TextButton(onClick = onStop) { Text(tr(locale, "Stop and save", "አቁመው ያስቀምጡ")) } },
    dismissButton = { Button(onClick = onKeep) { Text(tr(locale, "Keep recording", "መቅዳት ቀጥል")) } },
)

/** Whole-recording player: drag to any point, skip 15 s, or jump between parts. */
@Composable internal fun TimelinePlayer(
    vm: PilotViewModel, id: String, timeline: AudioTimeline, locale: String, play: (Long) -> Unit,
) {
    LaunchedEffect(id, timeline.segmentMs) { vm.showTimeline(id, timeline) }
    val playing = vm.playing == id
    val total = timeline.totalMs.coerceAtLeast(1)
    var dragging by remember(id) { mutableStateOf<Float?>(null) }
    val position = dragging?.toLong() ?: vm.playPositionMs.coerceIn(0, total)
    val (part, _) = timeline.locate(position)
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Slider(
            value = position.toFloat(), valueRange = 0f..total.toFloat(),
            onValueChange = { dragging = it },
            onValueChangeFinished = { dragging?.let { vm.seekTo(id, it.toLong()) }; dragging = null },
            enabled = !vm.busy || playing,
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = tr(locale, "Playback position", "የማጫወቻ ቦታ") },
        )
        Row(Modifier.fillMaxWidth()) {
            Text(timerText(position / 1000), style = MaterialTheme.typography.labelMedium, color = PilotMuted)
            Spacer(Modifier.weight(1f))
            Text(timerText(total / 1000), style = MaterialTheme.typography.labelMedium, color = PilotMuted)
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = { vm.seekTo(id, position - 15_000) }) { Text(tr(locale, "−15 s", "−15 ሰ")) }
            FilledIconButton(onClick = { if (playing) vm.stopPlayback() else play(if (position >= total - 500) 0 else position) },
                enabled = playing || !vm.busy, modifier = Modifier.size(60.dp)) {
                val label = if (playing) tr(locale, "Pause", "ለአፍታ አቁም") else tr(locale, "Play", "አጫውት")
                if (playing) Row(horizontalArrangement = Arrangement.spacedBy(5.dp), modifier = Modifier.semantics { contentDescription = label }) {
                    repeat(2) { Box(Modifier.size(width = 6.dp, height = 20.dp).background(Color.White, RoundedCornerShape(2.dp))) }
                } else Icon(Icons.Default.PlayArrow, label, modifier = Modifier.size(28.dp))
            }
            TextButton(onClick = { vm.seekTo(id, position + 15_000) }) { Text(tr(locale, "+15 s", "+15 ሰ")) }
        }
        if (timeline.segmentMs.size > 1) Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { vm.seekTo(id, timeline.startOf(part - 1)) }, enabled = part > 0) { Text(tr(locale, "Previous part", "ቀዳሚ ክፍል")) }
            Text("${part + 1} / ${timeline.segmentMs.size}", style = MaterialTheme.typography.labelMedium)
            TextButton(onClick = { vm.seekTo(id, timeline.startOf(part + 1)) }, enabled = part < timeline.segmentMs.lastIndex) { Text(tr(locale, "Next part", "ቀጣይ ክፍል")) }
        }
    }
}
