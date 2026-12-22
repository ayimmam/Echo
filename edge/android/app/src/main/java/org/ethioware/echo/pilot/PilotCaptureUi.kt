package org.ethioware.echo.pilot

import org.ethioware.echo.ui.i18n.S
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

private val HeroTop = Color(0xFF2C596A)
private val HeroBottom = Color(0xFF1B3F50)
private val RecordingRed = Color(0xFFDF4D47)
internal val PilotAccent = Color(0xFF23796F)

@Composable
internal fun TeacherWelcome(locale: String, enabled: Boolean, selectLanguage: (String) -> Unit, next: () -> Unit) {
    Column(
        Modifier.fillMaxSize().pilotHero().statusBarsPadding()
            .verticalScroll(rememberScrollState()).padding(28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(22.dp, Alignment.CenterVertically),
    ) {
        Surface(color = Color.White.copy(alpha = .12f), shape = RoundedCornerShape(26.dp)) {
            Box(Modifier.size(88.dp), contentAlignment = Alignment.Center) {
                PilotGlyph(PilotIcon.Wave, Color.White, Modifier.size(46.dp))
            }
        }
        Text("ECHO", color = Color.White, style = MaterialTheme.typography.displayMedium)
        Surface(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                AppLanguageChoice(locale, enabled, selectLanguage)
            }
        }
        Text(
            tr(locale, "Record a lesson. Reflect on your practice.", "ትምህርትዎን ይቅዱ። እንዴት እንዳስተማሩ ያስቡበት።"),
            color = Color.White, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center,
            modifier = Modifier.semantics { heading() },
        )
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            WelcomeFact(tr(locale, "Record, listen back and reflect without internet.", "ያለ ኢንተርኔት ይቅዱ፣ መልሰው ያዳምጡና ያስቡበት።"))
            WelcomeFact(tr(locale, "Recordings and notes are encrypted on this phone.", "ቅጂዎችና ማስታወሻዎች በዚህ ስልክ ላይ ተመስጥረው ይቀመጣሉ።"))
            WelcomeFact(tr(locale, "Get the required school permission before recording a class.", "የክፍል ትምህርት ከመቅዳትዎ በፊት ከትምህርት ቤቱ አስፈላጊውን ፈቃድ ያግኙ።"))
        }
        Button(
            onClick = next, enabled = enabled, modifier = Modifier.fillMaxWidth().heightIn(min = 54.dp),
            shape = RoundedCornerShape(16.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = PilotNavy),
        ) { Text(tr(locale, "Set up my class", "ክፍልዎን ያዘጋጁ")) }
    }
}

@Composable private fun WelcomeFact(text: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(6.dp).background(Color(0xFFB9DAD3), CircleShape))
        Text(text, color = Color.White, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
internal fun HomeScreen(
    vm: PilotViewModel,
    state: RecordingStatus,
    locale: String,
    start: () -> Unit,
    check: () -> Unit,
    history: (String) -> Unit,
    reflection: () -> Unit,
    review: (String) -> Unit,
) {
    val today = LocalDate.now()
    val rows = vm.lessons
    val classId = vm.selectedId
    val recent = remember(rows, classId) { rows.firstOrNull { it.profile.id == classId && it.chunks > 0 } }
    val week = remember(rows, classId, today) { weeklyLessons(rows, classId, monday(today), ZoneId.systemDefault()) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        Column(Modifier.fillMaxWidth().pilotHero(48).statusBarsPadding().padding(horizontal = 24.dp)) {
            // Settings is a bottom tab now; the old menu icon here was a second, unlabeled route to it.
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                Spacer(Modifier.weight(1f))
                Icon(Icons.Default.Lock, null, tint = Color(0xFFCDE5E2), modifier = Modifier.size(15.dp))
                Spacer(Modifier.width(6.dp))
                Text(tr(locale, "Works offline", "ያለ ኢንተርኔት ይሠራል"), color = Color(0xFFCDE5E2), style = MaterialTheme.typography.labelMedium)
            }
            Spacer(Modifier.height(12.dp))
            Text(tr(locale, "Welcome", "እንኳን ደህና መጡ"), color = Color.White, style = MaterialTheme.typography.bodyLarge)
            Text(vm.profile?.name.orEmpty(), color = Color.White, style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold, modifier = Modifier.semantics { heading() })
            Text(tr(locale, "Record today’s lesson.", "የዛሬን ትምህርት ይቅዱ።"), color = Color(0xFFDAE8EA), style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(20.dp))
        }
        Column(Modifier.padding(start = 24.dp, end = 24.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (vm.profiles.size > 1) Box(Modifier.background(Color.White, RoundedCornerShape(16.dp)).padding(10.dp)) {
                ClassChoice(vm, locale)
            }
            // The outcome of the last recording (saved, partly saved, failed) sits above the card so it is seen first.
            if (!state.running) RecordingOutcome(state, locale)
            CaptureCard(vm, state, locale, start, check)
            val due = remember(rows, classId) { reviewsDue(rows, classId) }
            if (due.isNotEmpty()) PilotCard(onClick = { review(due.first().id) }) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Surface(shape = CircleShape, color = PilotMint) {
                        Box(Modifier.size(42.dp), contentAlignment = Alignment.Center) { PilotGlyph(PilotIcon.Book, PilotAccent) }
                    }
                    Column(Modifier.weight(1f)) {
                        Text(if (due.size == 1) tr(locale, "1 lesson to review", "1 ትምህርት ምልከታ ይጠብቃል")
                            else tr(locale, "${due.size} lessons to review", "${due.size} ትምህርቶች ምልከታ ይጠብቃሉ"),
                            fontWeight = FontWeight.SemiBold)
                        Text(lessonTitle(due.first(), locale), color = PilotMuted, style = MaterialTheme.typography.bodySmall)
                    }
                    Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null)
                }
            }
            SectionTitle(tr(locale, "This week", "በዚህ ሳምንት"), tr(locale, "View reflection", "ምልከታ ይመልከቱ"), reflection)
            PilotCard {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    Stat(week.size.toString(), tr(locale, "Recordings", "ቅጂዎች"))
                    Stat(durationText(week.sumOf { it.capturedMs }, locale), tr(locale, "Total recorded", "ጠቅላላ የቅጂ ጊዜ"))
                }
            }
            SectionTitle(tr(locale, "Last recording", "የመጨረሻ ቅጂ"))
            if (recent == null) {
                PilotCard { Text(tr(locale, "Your first saved lesson will appear here.", "የመጀመሪያው የተቀመጠ ትምህርትዎ እዚህ ይታያል።"), color = PilotMuted) }
            } else LessonSummary(recent, locale) { history(recent.id) }
        }
    }
}

@Composable
internal fun CaptureCard(
    vm: PilotViewModel, state: RecordingStatus, locale: String, start: () -> Unit, check: () -> Unit,
) = PilotCard {
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Surface(shape = CircleShape, color = PilotMint) {
            Box(Modifier.size(50.dp), contentAlignment = Alignment.Center) { PilotGlyph(PilotIcon.Wave, PilotAccent) }
        }
        val title = if (vm.externalMic && !vm.externalConnected) tr(locale, "Connect your microphone", "ማይክሮፎኑን ያገናኙ")
            else tr(locale, "Ready to record", "ለመቅዳት ዝግጁ")
        Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
    }
    MicrophoneControls(vm, locale, check)
    // Explain why Start is disabled instead of leaving a grey button. No silent fallback: the teacher chooses.
    if (vm.externalMic && !vm.externalConnected) Text(
        tr(locale, "Plug the K9 receiver into the phone and switch both units on. Or choose Phone microphone above.",
            "የK9 ተቀባዩን ከስልኩ ጋር ያገናኙና ሁለቱንም ያብሩ። ወይም ከላይ «የስልክ ማይክሮፎን»ን ይምረጡ።"),
        color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium,
    )
    Button(
        onClick = start, enabled = !vm.busy && !state.running && (!vm.externalMic || vm.externalConnected),
        modifier = Modifier.fillMaxWidth().heightIn(min = 54.dp), shape = RoundedCornerShape(16.dp),
    ) {
        PilotGlyph(PilotIcon.Mic, LocalContentColor.current, Modifier.size(19.dp))
        Spacer(Modifier.width(8.dp))
        Text(tr(locale, "Start recording", "መቅዳት ይጀምሩ"))
    }
}

@Composable
internal fun MicrophoneControls(vm: PilotViewModel, locale: String, check: () -> Unit) {
    val enabled = !vm.busy && !RecordingMonitor.state.running
    Column {
        OptionList(
            tr(locale, "Microphone", "ማይክሮፎን"), if (vm.externalMic) "external" else "phone",
            linkedMapOf("external" to tr(locale, "External (wired / USB)", "ውጫዊ ማይክሮፎን (ገመድ ወይም USB)"),
                "phone" to tr(locale, "Phone microphone", "የስልክ ማይክሮፎን")), enabled,
        ) { vm.selectMic(it == "external") }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            val status = when {
                vm.externalMic && !vm.externalConnected -> tr(locale, "Connect your microphone", "ማይክሮፎኑን ያገናኙ")
                else -> when (vm.micCheck.state) {
                    "checking" -> tr(locale, "Speak briefly", "ለአጭር ጊዜ ይናገሩ")
                    "ready" -> tr(locale, "Signal detected", "ድምጽ ተገኝቷል")
                    "no_signal", "no_input" -> if (vm.externalMic) tr(locale, "No signal. Check power and mute.", "ድምጽ አልተገኘም። ማይኩ መብራቱንና ድምጹ አለመዘጋቱን ያረጋግጡ።")
                        else tr(locale, "No signal. Speak close to the phone.", "ድምጽ አልተገኘም። ወደ ስልኩ ቀርበው ይናገሩ።")
                    "route_failed", "failed" -> tr(locale, "Check the microphone and retry", "ማይክሮፎኑን ፈትሸው እንደገና ይሞክሩ")
                    "permission" -> tr(locale, "Microphone access is needed", "የማይክሮፎን ፈቃድ ያስፈልጋል")
                    else -> if (vm.externalMic) tr(locale, "Connected", "ተገናኝቷል") else tr(locale, "Built-in input", "የስልኩ ማይክሮፎን")
                }
            }
            Text(status, modifier = Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.bodyMedium,
                color = if (vm.micCheck.state == "ready") PilotAccent else PilotMuted)
            OutlinedButton(onClick = check, enabled = enabled && (!vm.externalMic || vm.externalConnected),
                modifier = Modifier.heightIn(min = 48.dp)) {
                Text(tr(locale, "Test mic", "ማይኩን ይፈትሹ"))
            }
        }
    }
}

@Composable
internal fun ActiveRecording(state: RecordingStatus, external: Boolean, locale: String, stop: () -> Unit) {
    Column(
        Modifier.fillMaxSize().pilotHero().statusBarsPadding()
            .verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 36.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(24.dp, Alignment.CenterVertically),
    ) {
        val title = when {
            state.stopping -> tr(locale, "Saving on this phone…", "በዚህ ስልክ ላይ በማስቀመጥ ላይ…")
            state.paused -> tr(locale, "Paused", "ቆሟል")
            state.lessonId == null -> tr(locale, "Checking microphone…", "ማይክሮፎኑን በመፈተሽ ላይ…")
            else -> tr(locale, "Recording", "በመቅዳት ላይ")
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.size(10.dp).background(if (state.paused) PausedAmber else RecordingRed, CircleShape))
            Text(title, color = Color.White, style = MaterialTheme.typography.titleMedium)
        }
        // Small phones (under 360 dp wide) and large text get a smaller timer so HH:MM:SS never wraps or clips.
        val narrow = LocalConfiguration.current.screenWidthDp < 360
        val timerStyle = when {
            LocalDensity.current.fontScale > 1.25f -> MaterialTheme.typography.displaySmall
            narrow -> MaterialTheme.typography.displayMedium
            else -> MaterialTheme.typography.displayLarge
        }
        Text(timerText(state.seconds), color = Color.White, style = timerStyle, maxLines = 1, textAlign = TextAlign.Center)
        Text(
            if (external) tr(locale, "External microphone", "ውጫዊ ማይክሮፎን") else tr(locale, "Phone microphone", "የስልክ ማይክሮፎን"),
            color = Color(0xFFD9E8EB), textAlign = TextAlign.Center,
        )
        if (state.stopping) {
            LinearProgressIndicator(Modifier.fillMaxWidth(), color = Color(0xFFA6D1CB))
        } else {
            LevelWave(state.paused)
        }
        if (state.paused && !state.stopping) {
            Surface(color = Color.White.copy(alpha = .12f), shape = RoundedCornerShape(14.dp)) {
                Text(pauseMessage(state.pauseReason, locale), Modifier.padding(12.dp), color = Color.White,
                    style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
            }
        }
        if (!state.paused && !state.stopping) state.warning?.let { warning ->
            val key = if (warning == CaptureWarning.QUIET) S.PILOT_AUDIO_QUIET else S.PILOT_AUDIO_CLIPPED
            Text(pilotCopy(locale, key), color = PausedAmber, textAlign = TextAlign.Center,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
        val stopLabel = tr(locale, "Stop and save", "አቁመው ያስቀምጡ")
        var confirming by rememberSaveable { mutableStateOf(false) }
        if (confirming && !state.stopping) StopRecordingDialog(locale,
            onStop = { confirming = false; stop() },
            onKeep = { confirming = false; Analytics.track("recording_stop_cancelled") })
        Surface(
            onClick = { confirming = true; Analytics.track("recording_stop_prompted") }, enabled = !state.stopping, shape = CircleShape,
            color = RecordingRed, contentColor = Color.White,
            modifier = Modifier.size(if (narrow) 96.dp else 108.dp).semantics {
                role = Role.Button
                contentDescription = stopLabel
            },
        ) {
            Box(contentAlignment = Alignment.Center) {
                Box(Modifier.size(32.dp).background(Color.White, RoundedCornerShape(6.dp)))
            }
        }
        Text(stopLabel, color = Color.White, style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.clearAndSetSemantics {})
        Text(tr(locale, "You can lock your screen while recording.", "እየቀዱ ማያዎን መቆለፍ ይችላሉ።"), color = Color(0xFFC8DCE1),
            style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
    }
}

@Composable
internal fun RecordingOutcome(state: RecordingStatus, locale: String) {
    if (state.message.isBlank()) return
    val color = if (state.failed) MaterialTheme.colorScheme.errorContainer else PilotMint
    Surface(color = color, shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
        Text(localizedStatus(state.message, locale), Modifier.padding(12.dp), style = MaterialTheme.typography.bodyMedium)
    }
}

private val PausedAmber = Color(0xFFFFC24D)

/**
 * Voice-memo style live waveform: thin mirrored strips scroll left into a red playhead, with a dotted
 * baseline ahead of it. Heights are on a decibel scale (RecordingWaveform), so soft speech still moves them.
 */
@Composable private fun LevelWave(paused: Boolean) {
    val levels = RecordingMonitor.levels
    val scroll = remember { Animatable(1f) }
    LaunchedEffect(levels, paused) {
        if (levels.isNotEmpty() && !paused) {
            scroll.snapTo(0f)
            scroll.animateTo(1f, tween(WAVEFORM_STEP_MS, easing = LinearEasing))
        }
    }
    val description = if (paused) "Recording paused" else "Live microphone level"
    Canvas(Modifier.fillMaxWidth().height(120.dp).clipToBounds().semantics { contentDescription = description }) {
        val playhead = size.width * .72f
        val barWidth = 2.5.dp.toPx()
        val step = barWidth + 2.dp.toPx()
        val maxHalf = size.height * .42f
        val dot = barWidth / 2
        val bars = if (paused) Color.White.copy(alpha = .35f) else Color.White
        // Dotted baseline for the time still to come.
        var x = playhead + step
        while (x < size.width) {
            drawCircle(Color.White.copy(alpha = .3f), radius = 1.dp.toPx(), center = Offset(x, center.y))
            x += step
        }
        val visible = minOf(levels.size, (playhead / step).toInt() + 2)
        val shift = (1f - scroll.value) * step
        for (age in 0 until visible) {
            val level = levels[levels.size - 1 - age]
            val barX = playhead - dot - age * step + shift
            if (barX < -barWidth) break
            val half = maxOf(dot, level * maxHalf)
            // Older strips fade slightly toward the left edge.
            val alpha = .45f + .55f * (barX / playhead).coerceIn(0f, 1f)
            drawLine(bars.copy(alpha = bars.alpha * alpha), Offset(barX, center.y - half), Offset(barX, center.y + half),
                strokeWidth = barWidth, cap = StrokeCap.Round)
        }
        val head = if (paused) PausedAmber else RecordingRed
        drawLine(head, Offset(playhead, 6.dp.toPx()), Offset(playhead, size.height - 6.dp.toPx()), 1.5.dp.toPx())
        drawCircle(head, radius = 3.5.dp.toPx(), center = Offset(playhead, 6.dp.toPx()))
        drawCircle(head, radius = 3.5.dp.toPx(), center = Offset(playhead, size.height - 6.dp.toPx()))
    }
}

private fun Modifier.pilotHero(overlap: Int = 0) = drawBehind {
    val bottom = size.height + overlap.dp.toPx()
    val radius = if (overlap > 0) 32.dp.toPx() else 0f
    drawRoundRect(Brush.verticalGradient(listOf(HeroTop, HeroBottom), endY = bottom),
        size = Size(size.width, bottom), cornerRadius = CornerRadius(radius))
    if (radius > 0) drawRect(HeroTop, size = Size(size.width, radius))
    val accent = Path().apply {
        moveTo(size.width * .5f, bottom * .7f)
        quadraticTo(size.width * .8f, bottom * .33f, size.width, bottom * .42f)
        lineTo(size.width, bottom * .75f)
        quadraticTo(size.width * .75f, bottom * .62f, size.width * .5f, bottom * .7f)
        close()
    }
    drawPath(accent, Color.White.copy(alpha = .065f))
}

internal enum class PilotIcon { Home, Mic, Clipboard, Book, Wave }

@Composable
internal fun PilotGlyph(icon: PilotIcon, tint: Color, modifier: Modifier = Modifier) {
    Canvas(modifier.size(24.dp)) {
        val unit = minOf(size.width, size.height) / 24f
        translate(left = center.x - 12 * unit, top = center.y - 12 * unit) {
            scale(unit, unit, Offset.Zero) {
                val stroke = Stroke(width = 1.8f, cap = StrokeCap.Round, join = StrokeJoin.Round)
                fun line(x1: Float, y1: Float, x2: Float, y2: Float) =
                    drawLine(tint, Offset(x1, y1), Offset(x2, y2), stroke.width, StrokeCap.Round)
                fun path(build: Path.() -> Unit) = drawPath(Path().apply(build), tint, style = stroke)
                when (icon) {
                    PilotIcon.Home -> path {
                        moveTo(3f, 10f); lineTo(12f, 3f); lineTo(21f, 10f); lineTo(21f, 21f)
                        lineTo(3f, 21f); close()
                        moveTo(9f, 21f); lineTo(9f, 13f); lineTo(15f, 13f); lineTo(15f, 21f)
                    }
                    PilotIcon.Mic -> {
                        drawRoundRect(tint, Offset(8.5f, 2f), Size(7f, 12f), CornerRadius(3.5f), style = stroke)
                        path { moveTo(5f, 10f); lineTo(5f, 12f); cubicTo(5f, 20f, 19f, 20f, 19f, 12f); lineTo(19f, 10f) }
                        line(12f, 18f, 12f, 22f)
                    }
                    PilotIcon.Clipboard -> {
                        path {
                            moveTo(8f, 5f); lineTo(5f, 5f); lineTo(5f, 21f); lineTo(19f, 21f)
                            lineTo(19f, 5f); lineTo(16f, 5f)
                        }
                        drawRoundRect(tint, Offset(8f, 3f), Size(8f, 5f), CornerRadius(1.5f), style = stroke)
                    }
                    PilotIcon.Book -> path {
                        moveTo(12f, 7f); quadraticTo(9f, 3f, 2f, 5f); lineTo(2f, 20f)
                        quadraticTo(8f, 18f, 12f, 21f); quadraticTo(16f, 18f, 22f, 20f)
                        lineTo(22f, 5f); quadraticTo(15f, 3f, 12f, 7f); lineTo(12f, 21f)
                    }
                    PilotIcon.Wave -> {
                        line(2.8f, 9.2f, 2.8f, 14.8f)
                        line(7.4f, 6f, 7.4f, 18f)
                        line(12f, 2f, 12f, 22f)
                        line(16.6f, 6f, 16.6f, 18f)
                        line(21.2f, 9.2f, 21.2f, 14.8f)
                    }
                }
            }
        }
    }
}

internal fun timerText(seconds: Long) = String.format(Locale.ROOT, "%02d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60)

internal fun durationText(millis: Long, locale: String): String {
    val seconds = millis / 1000
    return when {
        seconds >= 3600 -> "${seconds / 3600} ${tr(locale, "hr", "ሰዓት")} ${seconds / 60 % 60} ${tr(locale, "min", "ደቂቃ")}"
        seconds >= 60 -> "${seconds / 60} ${tr(locale, "min", "ደቂቃ")} ${seconds % 60} ${tr(locale, "sec", "ሰከንድ")}"
        else -> "$seconds ${tr(locale, "sec", "ሰከንድ")}"
    }
}
