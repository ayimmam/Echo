package org.ethioware.echo.pilot

import org.json.JSONObject

/*
 * What the teacher sees from the on-device sound model: minutes per kind of sound, from window sample counts
 * (never wall-clock). Pure, so the rules and every string are JVM-tested (SoundEstimateTest).
 * Rule 2: no "participation", no talk-time split, no scores, no comparisons, no speaker identification.
 */
internal data class SoundEstimate(
    val oneVoice: Long,
    val severalVoices: Long,
    val quiet: Long,
    val notSure: Long,
    val notChecked: Long,
) {
    /** Samples the model was asked about (rejected input excluded). */
    val usable get() = oneVoice + severalVoices + quiet + notSure

    /** More than half of the usable time is "not sure" (or nothing was usable): show only the caveat. */
    val mostlyNotSure get() = usable == 0L || notSure * 2 > usable

    companion object {
        /**
         * The estimate saved for [revision] by the current rules, or null when there is none to show:
         * pending or stale analysis, a failed run, no loaded sound model, or counts that do not add up.
         */
        fun from(analysis: JSONObject, revision: String): SoundEstimate? {
            if (analysis.optString("revision") != revision || analysis.optString("rules") != ANALYSIS_RULES) return null
            if (!analysis.isNull("failure")) return null
            val state = analysis.optJSONObject("models")?.optJSONObject("sound")?.optString("state")
            if (state != ModelState.LOADED) return null
            val sound = analysis.optJSONObject("sound_samples") ?: return null
            val rejected = analysis.optJSONObject("rejected_samples") ?: return null
            fun count(value: JSONObject, key: String): Long? =
                if (value.has(key) && !value.isNull(key)) value.optLong(key, -1L).takeIf { it >= 0 } else null
            val keys = SOUND_MODEL_LABELS + listOf(BUCKET_ABSTAINED, BUCKET_NO_OUTPUT, BUCKET_NOT_RUN)
            val soundCounts = keys.associateWith { count(sound, it) ?: return null }
            val rejectedCounts = listOf(WINDOW_PARTIAL, WINDOW_QUIET_INPUT, WINDOW_CLIPPED).map { count(rejected, it) ?: return null }
            if (soundCounts.getValue(BUCKET_NOT_RUN) != 0L) return null
            val estimate = SoundEstimate(
                oneVoice = soundCounts.getValue("single_voice"),
                severalVoices = soundCounts.getValue("overlapping_voices"),
                quiet = soundCounts.getValue("no_voice"),
                notSure = soundCounts.getValue("indeterminate") + soundCounts.getValue(BUCKET_ABSTAINED) +
                    soundCounts.getValue(BUCKET_NO_OUTPUT),
                notChecked = rejectedCounts.sum(),
            )
            val decoded = analysis.optLong("decoded_samples", -1L)
            if (decoded <= 0L || estimate.usable + estimate.notChecked != decoded) return null
            return estimate
        }
    }
}

/** Whole minutes from samples, rounded half up; anything above zero but under half a minute is "under 1 min". */
internal fun soundMinutes(samples: Long, locale: String, rate: Int = CAPTURE_RATE): String {
    val perMinute = rate * 60L
    val minutes = (samples + perMinute / 2) / perMinute
    return when {
        samples > 0L && minutes == 0L -> tr(locale, "under 1 min", "ከ1 ደቂቃ በታች")
        else -> tr(locale, "$minutes min", "$minutes ደቂቃ")
    }
}

internal data class SoundEstimateText(
    val title: String,
    /** Label and minutes, in display order. Empty when Echo could not tell for most of the lesson. */
    val rows: List<Pair<String, String>>,
    val headline: String?,
    val caveat: String,
    /** One sentence for TalkBack. */
    val spoken: String,
)

internal fun soundEstimateText(estimate: SoundEstimate, locale: String): SoundEstimateText {
    val title = tr(locale, "Sound estimate", "የድምጽ ግምት")
    val caveat = tr(locale,
        "Echo estimated this from sound only. It can be wrong. It does not show who spoke or judge your teaching.",
        "Echo ይህን የገመተው ከድምጽ ብቻ ነው። ሊሳሳት ይችላል። ማን እንደተናገረ አያሳይም፤ ማስተማርዎንም አይገመግምም።")
    if (estimate.mostlyNotSure) {
        val headline = tr(locale, "Echo could not tell for most of this lesson.", "Echo ለአብዛኛው የዚህ ትምህርት ክፍል መለየት አልቻለም።")
        return SoundEstimateText(title, emptyList(), headline, caveat, "$title. $headline $caveat")
    }
    val rows = listOf(
        tr(locale, "One voice", "አንድ ድምጽ") to soundMinutes(estimate.oneVoice, locale),
        tr(locale, "Several voices at once", "ብዙ ድምጾች በአንድ ጊዜ") to soundMinutes(estimate.severalVoices, locale),
        tr(locale, "Quiet", "ጸጥታ") to soundMinutes(estimate.quiet, locale),
        tr(locale, "Echo is not sure", "Echo እርግጠኛ አይደለም") to soundMinutes(estimate.notSure, locale),
        tr(locale, "Not checked (sound too loud/quiet or recording gap)", "አልተፈተሸም (ድምጹ በጣም ከፍ/ዝቅ ያለ ወይም የቅጂ ክፍተት)") to
            soundMinutes(estimate.notChecked, locale),
    )
    val spoken = "$title: " + rows.joinToString("; ") { (label, minutes) -> "$label, $minutes" } + ". $caveat"
    return SoundEstimateText(title, rows, null, caveat, spoken)
}
