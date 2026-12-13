package org.ethioware.echo

import org.ethioware.echo.pilot.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

class SoundAccountingTest {
    private val window = ANALYSIS_WINDOW_SAMPLES

    private fun fakeModel(name: String) = object : WindowModel {
        override val version = name
        override fun predict(samples: ShortArray): WindowPrediction? = null
        override fun close() {}
    }

    @Test fun `rejected input stays separate from the model's indeterminate answer`() {
        val tally = AnalysisTally()
        tally.add(1_000, quietInput = false, rejection = WINDOW_PARTIAL, soundBucket = null, languageBucket = null)
        tally.add(window, quietInput = true, rejection = WINDOW_QUIET_INPUT, soundBucket = null, languageBucket = null)
        tally.add(window, quietInput = false, rejection = WINDOW_CLIPPED, soundBucket = null, languageBucket = null)
        tally.add(window, quietInput = false, rejection = null, soundBucket = "indeterminate", languageBucket = "am")
        tally.add(window, quietInput = false, rejection = null, soundBucket = BUCKET_ABSTAINED, languageBucket = BUCKET_ABSTAINED)
        assertEquals(1_000L, tally.rejected.getValue(WINDOW_PARTIAL))
        assertEquals(window.toLong(), tally.rejected.getValue(WINDOW_QUIET_INPUT))
        assertEquals(window.toLong(), tally.rejected.getValue(WINDOW_CLIPPED))
        assertEquals(window.toLong(), tally.sound.getValue("indeterminate"))
        assertEquals(window.toLong(), tally.sound.getValue(BUCKET_ABSTAINED))
        assertEquals(2L * window, tally.usable)
        assertEquals(window.toLong(), tally.quietInputSamples)
        assertEquals(mapOf("am" to window.toLong()), tally.language.toMap())
        assertEquals(window.toLong(), tally.languageUnused.getValue(BUCKET_ABSTAINED))
        val json = tally.writeTo(JSONObject())
        assertEquals(window.toLong(), json.getJSONObject("sound_samples").getLong("indeterminate"))
        assertEquals(1_000L + 2L * window, json.getLong("rejected_total_samples"))
        assertEquals(window.toLong(), json.getLong("language_accepted_samples"))
    }

    @Test fun `every decoded sample is in exactly one bucket`() {
        val tally = AnalysisTally()
        val sounds = listOf("single_voice", "overlapping_voices", "no_voice", "indeterminate",
            BUCKET_ABSTAINED, BUCKET_NO_OUTPUT, BUCKET_NOT_RUN)
        val rejections = listOf(WINDOW_PARTIAL, WINDOW_QUIET_INPUT, WINDOW_CLIPPED)
        var expected = 0L
        for (index in 0 until 50) {
            if (index % 4 == 0) {
                val size = if (rejections[index % 3] == WINDOW_PARTIAL) 1 + index * 37 else window
                tally.add(size, index % 8 == 0, rejections[index % 3], null, null)
                expected += size
            } else {
                tally.add(window, false, null, sounds[index % sounds.size], if (index % 2 == 0) "en" else null)
                expected += window
            }
        }
        assertTrue(tally.balanced)
        assertEquals(expected, tally.decoded)
        assertEquals(expected, tally.rejected.values.sum() + tally.sound.values.sum())
        val json = tally.writeTo(JSONObject())
        assertEquals(expected, json.getLong("decoded_samples"))
        assertEquals(expected, json.getLong("usable_samples") + json.getLong("rejected_total_samples"))
    }

    @Test fun `a window cannot be both rejected and classified`() {
        val tally = AnalysisTally()
        assertThrows(IllegalArgumentException::class.java) { tally.add(window, false, WINDOW_CLIPPED, "single_voice", null) }
        assertThrows(IllegalArgumentException::class.java) { tally.add(window, false, null, null, null) }
        assertThrows(IllegalArgumentException::class.java) { tally.add(window, false, null, "talking", null) }
        assertEquals(0L, tally.decoded)
    }

    @Test fun `threshold 0_75 is accepted and 0_7499 abstains`() {
        assertEquals("single_voice", soundBucket(WindowPrediction("single_voice", 0.75), true))
        assertEquals(BUCKET_ABSTAINED, soundBucket(WindowPrediction("single_voice", 0.7499), true))
        assertEquals("overlapping_voices", soundBucket(WindowPrediction("overlapping_voices", 0.9), true))
        assertEquals("indeterminate", soundBucket(WindowPrediction("indeterminate", 0.99), true))
        assertEquals("indeterminate", soundBucket(WindowPrediction("indeterminate", 0.3), true))
        assertEquals(BUCKET_NO_OUTPUT, soundBucket(null, true))
        assertEquals(BUCKET_NO_OUTPUT, soundBucket(WindowPrediction("unknown", 0.99), true))
        assertEquals(BUCKET_NOT_RUN, soundBucket(null, false))
        assertEquals("am", languageBucket(WindowPrediction("am", 0.75), true))
        assertEquals(BUCKET_ABSTAINED, languageBucket(WindowPrediction("am", 0.7499), true))
        assertEquals(BUCKET_NO_OUTPUT, languageBucket(null, true))
        assertEquals(BUCKET_NOT_RUN, languageBucket(null, false))
    }

    @Test fun `input checks reject partial, quiet and clipped windows in that order`() {
        val quiet = ShortArray(window)
        assertEquals(WINDOW_PARTIAL, windowRejection(InputLevels.of(quiet, window - 1)))
        assertEquals(WINDOW_QUIET_INPUT, windowRejection(InputLevels.of(quiet, window)))
        val normal = ShortArray(window) { (if (it % 2 == 0) 1_000 else -1_000).toShort() }
        assertNull(windowRejection(InputLevels.of(normal, window)))
        val clipped = normal.copyOf().also { values -> for (index in 0 until window / 50) values[index] = 32_767.toShort() }
        assertEquals(WINDOW_CLIPPED, windowRejection(InputLevels.of(clipped, window)))
        val fewClipped = normal.copyOf().also { values -> values[0] = 32_767.toShort() }
        assertNull(windowRejection(InputLevels.of(fewClipped, window)))
    }

    @Test fun `model state is explicit when absent, failed or loaded`() {
        val absent = openModelState(Result.success("none")) { error("must not open an absent model") }
        assertNull(absent.first)
        assertEquals(ModelState(ModelState.ABSENT), absent.second)
        assertEquals(ModelState.ABSENT, absent.second.json().getString("state"))
        val notPackaged = openModelState(Result.success("abc")) { null }
        assertEquals(ModelState.ABSENT, notPackaged.second.state)
        val manifest = openModelState(Result.failure(ModelLoadFailure("invalid_manifest"))) { fakeModel("x") }
        assertEquals(ModelState(ModelState.FAILED, reason = "invalid_manifest"), manifest.second)
        assertNull(manifest.first)
        assertEquals("hash_mismatch", openModelState(Result.success("abc")) { throw ModelLoadFailure("hash_mismatch") }.second.reason)
        assertEquals("out_of_memory", openModelState(Result.success("abc")) { throw OutOfMemoryError() }.second.reason)
        assertEquals("load_failed", openModelState(Result.success("abc")) { throw IllegalStateException("ort") }.second.reason)
        val loaded = openModelState(Result.success("abc")) { fakeModel("abc") }
        assertNotNull(loaded.first)
        assertTrue(loaded.second.loaded)
        assertEquals("abc", loaded.second.json().getString("version"))
        assertTrue(loaded.second.json().isNull("reason"))
    }

    @Test fun `analysis failures carry reason codes`() {
        assertEquals("decode_failed", analysisFailureCode(AnalysisFailure("decode_failed", IllegalStateException())))
        assertEquals("out_of_memory", analysisFailureCode(OutOfMemoryError()))
        assertEquals("analysis_failed", analysisFailureCode(IllegalArgumentException()))
    }

    @Test fun `language pooling is unchanged`() {
        val w = window.toLong()
        assertNull(pooledLanguage(false, mapOf("am" to 10 * w)))
        assertEquals("uncertain", pooledLanguage(true, emptyMap()))
        assertEquals("uncertain", pooledLanguage(true, mapOf("am" to w / 2)))
        assertEquals("uncertain", pooledLanguage(true, mapOf("am" to 2 * w, "other" to 2 * w)))
        assertEquals("am", pooledLanguage(true, mapOf("am" to 9 * w, "en" to w)))
        assertEquals("en", pooledLanguage(true, mapOf("en" to 3 * w)))
        assertEquals("both", pooledLanguage(true, mapOf("am" to 3 * w, "en" to 2 * w)))
    }

    private class MemoryFiles : PrivateFiles {
        val values = mutableMapOf<String, ByteArray>()
        override fun names() = values.keys.toList()
        override fun read(name: String) = values[name]
        override fun write(name: String, bytes: ByteArray) { values[name] = bytes }
        override fun delete(name: String) { values.remove(name) }
    }

    @Test fun `new rules re-analyse but keep review, confirmed language, rating and the first prediction`() {
        val now = Instant.parse("2026-12-13T16:00:00Z").toEpochMilli()
        val files = MemoryFiles()
        val store = PilotStore(files) { now }
        val profile = ClassProfile(id = "test-class")
        val translation = PracticeText("Recall", "Recall one idea.", "Use previously taught material.")
        val pack = PracticePack(1, listOf(PublishedPractice("recall", 2, setOf(2), setOf("Reading"),
            setOf("all"), mapOf("en" to translation, "am" to translation), "https://example.test")))
        val created = store.create(profile)
        store.append(created.id, byteArrayOf(1), 4_000, 64_000, 0, 0)
        store.finish(created.id, attemptedMs = 4_000)
        store.confirmLessonLanguage(created.id, "am")
        store.suggestLesson(created.id, profile.goal, "en", pack)
        val suggestion = store.lessons().single().review!!.suggestion!!
        store.rateLesson(created.id, suggestion, "relevant", "")
        val row = store.lessons().single()

        val old = JSONObject().put("created", store.now()).put("rules", "december-audio-v1").put("estimated_language", "am")
            .put("language_model", "lang-1").put("language_accepted_samples", 64_000L)
        store.commitAnalysis(row, "december-audio-v1:lang-1:sound-1", old)
        val version = "$ANALYSIS_RULES:lang-1:sound-1"
        assertTrue(store.analysisPending(row, version))
        assertNull(store.soundEstimate(row))

        val tally = AnalysisTally()
        tally.add(window, false, null, "single_voice", "en")
        val fresh = tally.writeTo(JSONObject().put("created", store.now()).put("rules", ANALYSIS_RULES).put("failure", JSONObject.NULL)
            .put("estimated_language", "en").put("language_model", "lang-1")
            .put("models", JSONObject().put("sound", ModelState(ModelState.LOADED, version = "sound-1").json())))
        store.commitAnalysis(row, version, fresh)
        assertFalse(store.analysisPending(row, version))

        val review = store.lessons().single().review!!
        assertEquals("am", review.language)
        assertEquals("relevant", review.rating!!.value)
        assertEquals(suggestion, review.rating!!.suggestion)
        assertEquals("en", store.languageEstimate(row)!!.label)
        val estimate = store.soundEstimate(row)!!
        assertEquals(window.toLong(), estimate.oneVoice)
        assertEquals(0L, estimate.notChecked)
        val saved = JSONObject(String(files.values.getValue("analysis.${row.id}"), Charsets.UTF_8))
        assertEquals("am", saved.getJSONObject("original_prediction").getString("label"))
        assertEquals(version, saved.getString("job_version"))
    }
}
