package org.ethioware.echo.pilot

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

internal fun combinedTitle(locale: String) = tr(locale, "Combined recording", "የተጣመረ ቅጂ")

@Composable
internal fun CombineRecordingsDialog(
    candidates: List<LocalLesson>, locale: String, busy: Boolean, dismiss: () -> Unit, combine: (List<String>) -> Unit,
) {
    var selectedIds by rememberSaveable { mutableStateOf(ArrayList(suggestCombinedSources(candidates))) }
    val selected = candidates.filter { it.id in selectedIds }
    val duration = durationText(selected.sumOf { it.capturedMs }, locale)
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(tr(locale, "Combine recordings", "ቅጂዎችን አጣምር")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(tr(locale, "Choose parts of the same lesson. Include an interrupted part and select 30–40 minutes of audio.",
                    "የአንድ ትምህርት ክፍሎችን ይምረጡ። የተቋረጠ ክፍል ያካትቱ እና ከ30 እስከ 40 ደቂቃ ድምጽ ይምረጡ።"))
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 232.dp)) {
                    items(candidates, key = { it.id }) { row ->
                        val checked = row.id in selectedIds
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                .toggleable(checked, enabled = !busy, role = Role.Checkbox) { include ->
                                    selectedIds = ArrayList(if (include) selectedIds + row.id else selectedIds - row.id)
                                }.padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Checkbox(checked, onCheckedChange = null, enabled = !busy)
                            Column {
                                Text(lessonTitle(row, locale))
                                RecordingPartDuration(row, locale)
                            }
                        }
                    }
                }
                Text(tr(locale, "Selected audio · $duration", "የተመረጠ ድምጽ · $duration"), fontWeight = FontWeight.SemiBold)
            }
        },
        confirmButton = {
            TextButton(onClick = { combine(selected.map { it.id }) }, enabled = !busy && canCombineRecordings(selected)) {
                Text(tr(locale, "Combine", "አጣምር"))
            }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text(tr(locale, "Cancel", "ይቅር")) } },
    )
}

@Composable
internal fun CombinedRecordingSummary(recording: CombinedRecording, locale: String, open: () -> Unit) =
    PilotCard(onClick = open) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f)) {
                Text(recording.title.ifBlank { combinedTitle(locale) }, fontWeight = FontWeight.SemiBold)
                Text("${durationText(recording.capturedMs, locale)} · ${lessonTitle(recording.sources.first(), locale)}",
                    color = PilotMuted, style = MaterialTheme.typography.bodySmall)
            }
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null)
        }
    }

@Composable
internal fun CombinedRecordingDetail(vm: PilotViewModel, recording: CombinedRecording, locale: String, back: () -> Unit) {
    var renaming by rememberSaveable(recording.id) { mutableStateOf(false) }
    val timeline = remember(recording.id, recording.sources.map { it.id }) {
        AudioTimeline(recording.sources.flatMap { AudioTimeline.of(it).segmentMs })
    }
    Page(recording.title.ifBlank { combinedTitle(locale) }, durationText(recording.capturedMs, locale), locale, back) {
        TextButton(onClick = { renaming = true }, enabled = !vm.busy) { Text(tr(locale, "Rename", "እንደገና ሰይም")) }
        PilotCard {
            TimelinePlayer(vm, recording.id, timeline, locale) { vm.playCombined(recording, it) }
            Text(tr(locale, "The saved parts play in order. Time between recordings is skipped.",
                "የተቀመጡት ክፍሎች በቅደም ተከተል ይጫወታሉ። በቅጂዎች መካከል ያለው ጊዜ ይዘለላል።"), color = PilotMuted)
        }
        PilotCard {
            SectionTitle(tr(locale, "Recording parts", "የቅጂ ክፍሎች"))
            for (row in recording.sources) {
                Text(lessonTitle(row, locale), fontWeight = FontWeight.SemiBold)
                RecordingPartDuration(row, locale)
            }
        }
        TextButton(onClick = { vm.removeCombinedRecording(recording) }, enabled = !vm.busy) {
            Text(tr(locale, "Remove combined recording", "የተጣመረውን ቅጂ አስወግድ"))
        }
    }
    if (renaming) RenameDialog(recording.title, locale, prompt = false,
        onSave = { vm.renameCombined(recording.id, it); renaming = false }, onDismiss = { renaming = false })
}

@Composable
private fun RecordingPartDuration(row: LocalLesson, locale: String) {
    val duration = durationText(row.capturedMs, locale)
    val label = if (row.status == "interrupted") "$duration · ${localizedStatus(row.status, locale)}" else duration
    Text(label, color = PilotMuted, style = MaterialTheme.typography.bodySmall)
}
