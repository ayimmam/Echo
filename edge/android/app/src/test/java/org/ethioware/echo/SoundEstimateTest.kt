package org.ethioware.echo

import org.ethioware.echo.pilot.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SoundEstimateTest {
    private val minute = CAPTURE_RATE * 60L
    private val second = CAPTURE_RATE.toLong()

    private fun analysis(
        tally: AnalysisTally, revision: String = "r1", rules: String = ANALYSIS_RULES,
        sound: String = ModelState.LOADED, failure: String? = null,
    ): JSONObject = tally.writeTo(JSONObject().put("rules", rules).put("revision", revision)
        .put("failure", failure ?: JSONObject.NULL)
        .put("models", JSONObject().put("sound", ModelState(sound).json())))

    private fun sampleTally(): AnalysisTally = AnalysisTally().apply {
        repeat(30) { add(ANALYSIS_WINDOW_SAMPLES, false, null, "single_voice", null) }   // 2 min
        repeat(15) { add(ANALYSIS_WINDOW_SAMPLES, false, null, "overlapping_voices", null) } // 1 min
        repeat(15) { add(ANALYSIS_WINDOW_SAMPLES, false, null, "no_voice", null) }      // 1 min
        repeat(10) { add(ANALYSIS_WINDOW_SAMPLES, false, null, "indeterminate", null) }
        repeat(5) { add(ANALYSIS_WINDOW_SAMPLES, false, null, BUCKET_ABSTAINED, null) }  // not sure: 1 min
        add(1_000, false, WINDOW_PARTIAL, null, null)
        repeat(3) { add(ANALYSIS_WINDOW_SAMPLES, true, WINDOW_QUIET_INPUT, null, null) }
    }

    @Test fun `estimate is read from sample counts of the current revision only`() {
        val estimate = SoundEstimate.from(analysis(sampleTally()), "r1")!!
        assertEquals(30L * ANALYSIS_WINDOW_SAMPLES, estimate.oneVoice)
        assertEquals(15L * ANALYSIS_WINDOW_SAMPLES, estimate.severalVoices)
        assertEquals(15L * ANALYSIS_WINDOW_SAMPLES, estimate.quiet)
        assertEquals(15L * ANALYSIS_WINDOW_SAMPLES, estimate.notSure)
        assertEquals(1_000L + 3L * ANALYSIS_WINDOW_SAMPLES, estimate.notChecked)
        assertFalse(estimate.mostlyNotSure)
        assertNull(SoundEstimate.from(analysis(sampleTally()), "r2"))
        assertNull(SoundEstimate.from(analysis(sampleTally(), rules = "december-audio-v1"), "r1"))
        assertNull(SoundEstimate.from(analysis(sampleTally(), sound = ModelState.ABSENT), "r1"))
        assertNull(SoundEstimate.from(analysis(sampleTally(), sound = ModelState.FAILED), "r1"))
        assertNull(SoundEstimate.from(analysis(sampleTally(), failure = "decode_failed"), "r1"))
        assertNull(SoundEstimate.from(analysis(sampleTally()).put("decoded_samples", 5L), "r1"))
        assertNull(SoundEstimate.from(JSONObject().put("rules", ANALYSIS_RULES).put("revision", "r1"), "r1"))
        val notRun = AnalysisTally().apply { add(ANALYSIS_WINDOW_SAMPLES, false, null, BUCKET_NOT_RUN, null) }
        assertNull(SoundEstimate.from(analysis(notRun), "r1"))
    }

    @Test fun `minutes round half up and small amounts say under 1 min`() {
        assertEquals("0 min", soundMinutes(0, "en"))
        assertEquals("under 1 min", soundMinutes(1, "en"))
        assertEquals("under 1 min", soundMinutes(30 * second - 1, "en"))
        assertEquals("1 min", soundMinutes(30 * second, "en"))
        assertEquals("1 min", soundMinutes(89 * second, "en"))
        assertEquals("2 min", soundMinutes(90 * second, "en"))
        assertEquals("45 min", soundMinutes(45 * minute, "en"))
        assertEquals("2 ደቂቃ", soundMinutes(2 * minute, "am"))
    }

    @Test fun `summary rows come from sample counts`() {
        val text = soundEstimateText(SoundEstimate.from(analysis(sampleTally()), "r1")!!, "en")
        assertNull(text.headline)
        assertEquals(listOf("One voice" to "2 min", "Several voices at once" to "1 min", "Quiet" to "1 min",
            "Echo is not sure" to "1 min", "Not checked (sound too loud/quiet or recording gap)" to "under 1 min"), text.rows)
        assertTrue(text.spoken.startsWith("Sound estimate: One voice, 2 min;"))
        assertTrue(text.spoken.endsWith(text.caveat))
    }

    @Test fun `more than half not sure shows only the caveat`() {
        val half = SoundEstimate(oneVoice = 50, severalVoices = 0, quiet = 0, notSure = 50, notChecked = 1_000)
        assertFalse(half.mostlyNotSure)
        assertEquals(5, soundEstimateText(half, "en").rows.size)
        val most = SoundEstimate(oneVoice = 49, severalVoices = 0, quiet = 0, notSure = 51, notChecked = 0)
        assertTrue(most.mostlyNotSure)
        val text = soundEstimateText(most, "en")
        assertTrue(text.rows.isEmpty())
        assertEquals("Echo could not tell for most of this lesson.", text.headline)
        assertEquals("Echo estimated this from sound only. It can be wrong. It does not show who spoke or judge your teaching.", text.caveat)
        assertTrue(SoundEstimate(0, 0, 0, 0, 5_000).mostlyNotSure)
    }

    private fun allTexts(locale: String): List<String> {
        val estimates = listOf(
            SoundEstimate(10 * minute, 3 * minute, 2 * minute, minute, 20 * second),
            SoundEstimate(0, 0, 0, 0, 0),
            SoundEstimate(minute, 0, 0, 5 * minute, minute),
        )
        return estimates.flatMap { estimate ->
            val text = soundEstimateText(estimate, locale)
            listOfNotNull(text.title, text.headline, text.caveat, text.spoken) + text.rows.flatMap { listOf(it.first, it.second) }
        } + listOf(soundMinutes(1, locale), soundMinutes(3 * minute, locale))
    }

    @Test fun `no forbidden wording in any sound estimate string`() {
        val forbidden = listOf("particip", "talk time", "talk-time", "teacher talk", "pupil talk", "student talk",
            "score", "rank", "compar", "speaker", "%", "percent", "good", "bad")
        allTexts("en").forEach { text ->
            val lower = text.lowercase()
            forbidden.forEach { word -> assertFalse("\"$word\" in: $text", lower.contains(word)) }
        }
    }

    @Test fun `every string has an Amharic version`() {
        val english = allTexts("en")
        val amharic = allTexts("am")
        assertEquals(english.size, amharic.size)
        english.zip(amharic).forEach { (en, am) ->
            assertTrue(am.isNotBlank())
            if (en.any { it.isLetter() }) assertNotEquals(en, am)
        }
    }
}
