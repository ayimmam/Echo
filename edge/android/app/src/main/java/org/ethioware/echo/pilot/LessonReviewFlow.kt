package org.ethioware.echo.pilot

import androidx.activity.compose.BackHandler
import org.ethioware.echo.ui.i18n.S
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/*
 * Guided lesson review: the required per-lesson loop (confirm language → choose goal and see the signed card →
 * rate relevance) as three short steps instead of one long card at the bottom of Lesson detail.
 * Every step saves as it goes (PilotStore), so leaving half way loses nothing and "Continue review" resumes.
 * Cards still come only from the verified pack (PilotStore.suggestLesson → PracticePack.choose).
 */

internal fun lessonLanguageOptions(locale: String) = linkedMapOf(
    "am" to tr(locale, "Amharic", "አማርኛ"),
    "en" to tr(locale, "English", "እንግሊዝኛ"),
    "both" to tr(locale, "Both", "ሁለቱም"),
    "other" to tr(locale, "Another language", "ሌላ ቋንቋ"),
    "unsure" to tr(locale, "Unsure", "እርግጠኛ አይደለሁም"),
)

internal fun relevanceOptions(locale: String) = linkedMapOf(
    "relevant" to tr(locale, "Relevant", "ተስማሚ"),
    "partly" to tr(locale, "Partly relevant", "በከፊል ተስማሚ"),
    "not_relevant" to tr(locale, "Not relevant", "ተስማሚ አይደለም"),
)

/** Saved lessons of [classId] whose required review is not finished, newest first. Expired lessons are left out. */
internal fun reviewsDue(lessons: List<LocalLesson>, classId: String, now: Long = System.currentTimeMillis()): List<LocalLesson> =
    lessons.filter {
        it.profile.id == classId && it.status != "recording" && now < it.expiresAt &&
            it.review != null && it.review.rating == null
    }.sortedByDescending { it.createdAt }

/** Card text for a suggestion, only when it was chosen for the current app language and is still in the verified pack. */
internal fun suggestionText(pack: PracticePack?, suggestion: LessonSuggestion?, locale: String): PracticeText? {
    val chosen = suggestion ?: return null
    if (chosen.locale != locale) return null
    return pack?.cards?.firstOrNull { it.id == chosen.cardId && it.revision == chosen.revision }?.texts?.get(locale)
}

/** First unfinished step: 0 language, 1 goal + card, 2 rating, 3 done. */
internal fun reviewStep(review: LessonReview, hasCardText: Boolean): Int = when {
    review.rating != null -> 3
    review.language == null -> 0
    review.suggestion == null || !hasCardText -> 1
    else -> 2
}

@Composable
internal fun LessonReviewFlow(
    vm: PilotViewModel, row: LocalLesson, review: LessonReview, locale: String,
    close: () -> Unit, listen: () -> Unit, next: (String) -> Unit,
) {
    val pack = vm.practicePack
    val chosen = review.suggestion
    val text = suggestionText(pack, chosen, locale)
    var step by rememberSaveable(row.id) { mutableIntStateOf(reviewStep(review, text != null)) }
    // Never show a step whose inputs are missing (for example after the app language changed).
    val shown = when {
        review.rating != null -> 3
        step >= 1 && review.language == null -> 0
        step >= 2 && text == null -> 1
        else -> step
    }
    val goals = remember(row.profile) { Coaching.available(row.profile) }
    var goal by rememberSaveable(row.id) {
        mutableStateOf((review.goal ?: row.profile.goal).takeIf { id -> goals.any { it.id == id } } ?: goals.firstOrNull()?.id.orEmpty())
    }
    var choice by rememberSaveable(row.id) { mutableStateOf("") }
    var reason by rememberSaveable(row.id) { mutableStateOf("") }
    val cardLanguage = locale in setOf("en", "am")
    val languages = lessonLanguageOptions(locale)
    val relevance = relevanceOptions(locale)

    // Ask for a card whenever the goal changes, or the saved card was chosen for another app language or lesson language.
    // After the store saves, review.goal == goal and the keys stop changing, so this runs once per real change.
    LaunchedEffect(row.id, shown, goal, review.goal, chosen, review.language, locale, pack?.version) {
        val needsCard = text == null || chosen?.confirmedLanguage != review.language
        if (shown == 1 && pack != null && cardLanguage && goal.isNotEmpty() && (review.goal != goal || needsCard)) {
            vm.suggestLesson(row.id, goal, locale)
        }
    }
    BackHandler { if (shown in 1..2) { step = shown - 1 } else { close() } }

    Page(tr(locale, "Lesson review", "የትምህርት ምልከታ"), lessonTitle(row, locale), locale, back = close) {
        if (shown < 3) {
            Text(tr(locale, "Step ${shown + 1} of 3", "ደረጃ ${shown + 1} ከ3"),
                style = MaterialTheme.typography.labelLarge, color = PilotMuted)
            LinearProgressIndicator(progress = { (shown + 1) / 3f }, modifier = Modifier.fillMaxWidth(), color = PilotAccent)
        }
        when (shown) {
            0 -> {
                PilotCard {
                    StepQuestion(tr(locale, "Which language did you teach in?", "ትምህርቱን በየትኛው ቋንቋ አስተማሩ?"))
                    languages[vm.estimates[row.id]?.label]?.let { estimate ->
                        Text(tr(locale, "Echo's estimate: $estimate. Please check it.", "የEcho ግምት፦ $estimate። እባክዎ ያረጋግጡ።"), color = PilotMuted)
                    }
                    OptionList("", review.language.orEmpty(), languages, !vm.busy) { vm.confirmLanguage(row.id, it) }
                    if (row.chunks > 0) TextButton(onClick = listen) {
                        Text(tr(locale, "Not sure? Listen to the lesson first", "እርግጠኛ አይደሉም? መጀመሪያ ትምህርቱን ያዳምጡ"))
                    }
                }
                StepButtons(locale, back = null, nextLabel = tr(locale, "Next", "ቀጣይ"),
                    nextEnabled = review.language != null && !vm.busy) { step = 1 }
            }
            1 -> {
                PilotCard {
                    StepQuestion(tr(locale, "What do you want to work on?", "በምን ላይ መሥራት ይፈልጋሉ?"))
                    OptionList("", goal, goals.associate { it.id to localizedCard(it, locale).title }, !vm.busy) { goal = it }
                }
                PilotCard {
                    Text(tr(locale, "Practice card", "የልምምድ ካርድ"), color = PilotAccent, style = MaterialTheme.typography.labelLarge)
                    when {
                        !cardLanguage -> Text(tr(locale,
                            "Practice cards are in English and Amharic. Change the app language in Settings to see one.",
                            "የልምምድ ካርዶች በእንግሊዝኛና በአማርኛ ናቸው። ካርድ ለማየት በቅንብሮች ውስጥ የመተግበሪያ ቋንቋውን ይቀይሩ።"))
                        pack == null -> {
                            Text(pilotCopy(locale, S.PILOT_PACK_MISSING))
                            if (vm.researchOrigin.isNotBlank()) TextButton(
                                onClick = { vm.refreshPracticePack(force = true) },
                                enabled = vm.packRefresh != PackRefresh.CHECKING,
                            ) {
                                Text(pilotCopy(locale, if (vm.packRefresh == PackRefresh.CHECKING)
                                    S.PILOT_PACK_CHECKING else S.PILOT_PACK_CHECK))
                            }
                        }
                        review.goal != goal || vm.busy && text == null -> Row(
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                            Text(tr(locale, "Finding a card…", "ካርድ በመፈለግ ላይ…"), color = PilotMuted)
                        }
                        text == null -> Text(tr(locale,
                            "No approved card for this goal yet. Choose another goal, or finish later.",
                            "ለዚህ ግብ የጸደቀ ካርድ ገና የለም። ሌላ ግብ ይምረጡ ወይም በኋላ ይጨርሱ።"))
                        else -> CardBody(text, locale)
                    }
                }
                StepButtons(locale, back = { step = 0 }, nextLabel = tr(locale, "Next", "ቀጣይ"),
                    nextEnabled = text != null && review.goal == goal && !vm.busy) { step = 2 }
            }
            2 -> {
                PilotCard {
                    StepQuestion(tr(locale, "How relevant is this card for your class?", "ይህ ካርድ ለክፍልዎ ምን ያህል ተስማሚ ነው?"))
                    text?.let { Text(it.title, fontWeight = FontWeight.SemiBold) }
                    OptionList("", choice, relevance, !vm.busy) { choice = it }
                    OutlinedTextField(reason, { reason = it.take(300) }, enabled = !vm.busy, modifier = Modifier.fillMaxWidth(),
                        label = { Text(tr(locale, "Why? (optional)", "ለምን? (አማራጭ)")) },
                        supportingText = { Text(tr(locale, "Leave out learner names.", "የተማሪዎችን ስም አያካትቱ።")) })
                }
                StepButtons(locale, back = { step = 1 }, nextLabel = tr(locale, "Save rating", "ደረጃ አስቀምጥ"),
                    nextEnabled = chosen != null && choice in relevance && !vm.busy) {
                    if (chosen != null) vm.rateLesson(row.id, chosen, choice, reason.trim())
                }
            }
            else -> {
                val rating = review.rating
                PilotCard {
                    StepQuestion(tr(locale, "Review saved", "ምልከታው ተቀምጧል"))
                    if (rating != null) Text(tr(locale, "Your rating: ${relevance[rating.value].orEmpty()}",
                        "ደረጃዎ፦ ${relevance[rating.value].orEmpty()}"))
                    val rated = rating?.suggestion?.let { pinned ->
                        pack?.cards?.firstOrNull { it.id == pinned.cardId && it.revision == pinned.revision }?.texts?.get(locale)
                    }
                    rated?.let { CardBody(it, locale) }
                    Text(tr(locale, "Try it in your next lessons. You can find it again on this lesson's page in History.",
                        "በሚቀጥሉት ትምህርቶችዎ ይሞክሩት። በታሪክ ውስጥ በዚህ ትምህርት ገጽ ላይ እንደገና ያገኙታል።"), color = PilotMuted)
                }
                val others = reviewsDue(vm.lessons, row.profile.id).filter { it.id != row.id }
                if (others.isNotEmpty()) Button(onClick = { next(others.first().id) }, enabled = !vm.busy,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp), shape = RoundedCornerShape(16.dp)) {
                    Text(tr(locale, "Review the next lesson (${others.size} left)", "ቀጣዩን ትምህርት ይመልከቱ (${others.size} ቀርቷል)"))
                }
                OutlinedButton(onClick = close, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
                    shape = RoundedCornerShape(16.dp)) { Text(tr(locale, "Done", "ጨርሻለሁ")) }
            }
        }
    }
}

@Composable private fun StepQuestion(text: String) =
    Text(text, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, modifier = Modifier.semantics { heading() })

@Composable private fun CardBody(text: PracticeText, locale: String) {
    Text(text.title, style = MaterialTheme.typography.titleLarge)
    Text(text.instruction)
    if (text.unsuitable.isNotBlank()) Text(tr(locale, "Not a fit when: ${text.unsuitable}", "የማይስማማው፦ ${text.unsuitable}"), color = PilotMuted)
}

@Composable private fun StepButtons(locale: String, back: (() -> Unit)?, nextLabel: String, nextEnabled: Boolean, next: () -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        if (back != null) OutlinedButton(onClick = back, modifier = Modifier.weight(1f).heightIn(min = 52.dp),
            shape = RoundedCornerShape(16.dp)) { Text(tr(locale, "Back", "ተመለስ")) }
        Button(onClick = next, enabled = nextEnabled, modifier = Modifier.weight(1f).heightIn(min = 52.dp),
            shape = RoundedCornerShape(16.dp)) { Text(nextLabel) }
    }
}

/** Lesson detail summary: where the review stands, with one button to start or continue it. */
@Composable internal fun ReviewStatusCard(vm: PilotViewModel, review: LessonReview, locale: String, open: () -> Unit) = PilotCard {
    SectionTitle(tr(locale, "Lesson review", "የትምህርት ምልከታ"))
    val rating = review.rating
    if (rating == null) {
        val done = listOf(review.language != null, review.suggestion != null).count { it }
        Text(tr(locale, "Not finished · $done of 3 steps done", "አልተጠናቀቀም · ከ3 ደረጃዎች $done ተጠናቀዋል"))
        Button(onClick = open, enabled = !vm.busy, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
            shape = RoundedCornerShape(16.dp)) {
            Text(if (done == 0) tr(locale, "Start review", "ምልከታ ይጀምሩ") else tr(locale, "Continue review", "ምልከታውን ይቀጥሉ"))
        }
    } else {
        val pinned = rating.suggestion
        vm.practicePack?.cards?.firstOrNull { it.id == pinned.cardId && it.revision == pinned.revision }?.texts?.get(locale)
            ?.let { CardBody(it, locale) }
        Text(tr(locale, "Your rating: ${relevanceOptions(locale)[rating.value].orEmpty()}",
            "ደረጃዎ፦ ${relevanceOptions(locale)[rating.value].orEmpty()}"), color = PilotMuted)
        lessonLanguageOptions(locale)[review.language]?.let {
            Text(tr(locale, "Lesson language: $it", "የትምህርቱ ቋንቋ፦ $it"), color = PilotMuted)
        }
    }
}

/** Shown once after Stop and save: name the recording (optional) and go straight into the review, or leave it for later. */
@Composable internal fun SavedRecordingDialog(current: String, locale: String, canReview: Boolean, onDone: (String, Boolean) -> Unit) {
    var value by rememberSaveable { mutableStateOf(current) }
    AlertDialog(
        onDismissRequest = { onDone(value, false) },
        title = { Text(tr(locale, "Recording saved", "ቅጂው ተቀምጧል")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(tr(locale, "It is encrypted on this phone.", "በዚህ ስልክ ላይ ተመስጥሮ ተቀምጧል።"))
                OutlinedTextField(value, { value = it.replace('\n', ' ').take(MAX_TITLE) }, singleLine = true,
                    label = { Text(tr(locale, "Name (optional)", "ስም (አማራጭ)")) },
                    supportingText = { Text(tr(locale, "For example: Grade 2 reading, week 1. Leave out learner names.", "ለምሳሌ፦ 2ኛ ክፍል ንባብ፣ 1ኛ ሳምንት። የተማሪዎችን ስም አያካትቱ።")) },
                    modifier = Modifier.fillMaxWidth())
                if (canReview) Text(tr(locale, "The review has three short steps: language, goal and card, rating.",
                    "ምልከታው ሶስት አጭር ደረጃዎች አሉት፦ ቋንቋ፣ ግብና ካርድ፣ ደረጃ።"), color = PilotMuted)
            }
        },
        confirmButton = {
            TextButton(onClick = { onDone(value, canReview) }) {
                Text(if (canReview) tr(locale, "Review now", "አሁን ይመልከቱ") else tr(locale, "Save", "አስቀምጥ"))
            }
        },
        dismissButton = {
            TextButton(onClick = { onDone(value, false) }) {
                Text(if (canReview) tr(locale, "Later", "በኋላ") else tr(locale, "Skip", "ዝለል"))
            }
        },
    )
}
