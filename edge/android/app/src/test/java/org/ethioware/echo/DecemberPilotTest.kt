package org.ethioware.echo

import org.ethioware.echo.pilot.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.Signature
import java.time.Instant
import java.time.LocalDate
import java.util.Base64

class DecemberPilotTest {
    private class MemoryFiles : PrivateFiles {
        val values = mutableMapOf<String, ByteArray>()
        override fun names() = values.keys.toList()
        override fun read(name: String) = values[name]
        override fun write(name: String, bytes: ByteArray) { values[name] = bytes }
        override fun delete(name: String) { values.remove(name) }
    }

    private val now = Instant.parse("2026-12-06T16:00:00Z").toEpochMilli()
    private val files = MemoryFiles()
    private val store = PilotStore(files) { now }
    private val profile = ClassProfile(id = "test-class")
    private val week = LocalDate.parse("2026-11-30")
    private val translation = PracticeText("Recall", "Recall one idea.", "Use previously taught material.")
    private val pack = PracticePack(1, listOf(PublishedPractice("recall", 2, setOf(2), setOf("Reading"),
        setOf("all"), mapOf("en" to translation, "am" to translation), "https://example.test")))

    @Test fun lessonFinalizationRatingCorrectionAndDeletionAreDurable() {
        val row = store.create(profile)
        store.append(row.id, byteArrayOf(1), 1_999, 32_000, 0, 0)
        val finished = store.finish(row.id, attemptedMs = 3_000)
        assertEquals(2_000L, finished.capturedMs)
        assertNull(finished.review!!.rating)
        store.confirmLessonLanguage(row.id, "am")
        store.suggestLesson(row.id, profile.goal, "en", pack)
        val reopened = PilotStore(files) { now }
        val suggestion = reopened.lessons().single().review!!.suggestion!!
        reopened.rateLesson(row.id, suggestion, "relevant", "")
        reopened.rateLesson(row.id, suggestion, "not_relevant", "duplicate")
        reopened.confirmLessonLanguage(row.id, "both")
        reopened.suggestLesson(row.id, "explanations", "en", pack)
        val review = reopened.lessons().single().review!!
        assertEquals("both", review.language)
        assertEquals("relevant", review.rating!!.value)
        assertEquals("am", review.rating!!.suggestion.confirmedLanguage)
        assertEquals("explanations", review.suggestion!!.goal)
        reopened.deleteLesson(row.id)
        reopened.commitAnalysis(finished, "late", JSONObject())
        assertFalse(files.names().any { it.startsWith("lesson.") || it.startsWith("analysis.") })
    }

    @Test fun weeklyProjectionKeepsDenominatorsSeparateAndOmitsLocalNotes() {
        val row = store.create(profile)
        store.append(row.id, byteArrayOf(1), 2_000, 32_000, 0, 0)
        store.finish(row.id, attemptedMs = 3_000)
        store.confirmLessonLanguage(row.id, "both")
        store.suggestLesson(row.id, profile.goal, "en", pack)
        val suggestion = store.lessons().single().review!!.suggestion!!
        store.rateLesson(row.id, suggestion, "relevant", "Never sent by research projection")
        repeat(2) { store.prepareWeeklyReflection(profile.id, week) }
        assertEquals(1, files.names().count { it.startsWith("reflection.") })
        val payload = ResearchProjection.buildV3(profile, store.lessons(), store.reflection(profile.id, week), week)
        assertEquals(1, payload.getInt("lesson_reviews_answered"))
        assertEquals(1, payload.getInt("relevant_reviews"))
        assertEquals(2, payload.getInt("saved_seconds"))
        assertEquals(3, payload.getInt("attempted_seconds"))
        assertEquals(1, payload.getJSONObject("teacher_languages").getInt("both"))
        assertTrue(payload.isNull("rating"))
        assertFalse(payload.toString().contains("Never sent"))
    }

    @Test fun practicePackRejectsTamperingAndSignedWithdrawalSupersedesCachedPack() {
        val pair = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
        fun envelope(version: Int, cards: JSONArray): JSONObject {
            val payload = JSONObject().put("version", version).put("schema", 1)
                .put("scope", "echo-december-primary").put("cards", cards).toString().toByteArray()
            val signature = Signature.getInstance("SHA256withECDSA").run {
                initSign(pair.private)
                update(payload)
                sign()
            }
            return JSONObject().put("payload", Base64.getEncoder().encodeToString(payload))
                .put("signature", Base64.getEncoder().encodeToString(signature))
        }
        val card = JSONObject("""{"id":"recall","revision":2,"grades":[2],"subjects":["Reading"],"goals":["all"],
            "source":"https://example.test","texts":{"en":{"title":"Recall","instruction":"Recall one idea.","unsuitable":"Use familiar material."},
            "am":{"title":"አስታውስ","instruction":"አንድ ሐሳብ አስታውስ።","unsuitable":"የታወቀ ሐሳብ ይጠቀሙ።"}}}""")
        val good = envelope(1, JSONArray().put(card))
        val key = pair.public.encoded
        val original = PracticePack.verify(good, key)
        store.updatePracticeEnvelope(good, key, original)
        val withdrawal = envelope(2, JSONArray())
        val removed = PracticePack.verify(withdrawal, key)
        store.updatePracticeEnvelope(withdrawal, key, removed)
        assertEquals(0, store.updatePracticeEnvelope(good, key, original).cards.size)
        val tampered = JSONObject(good.toString()).put("payload", withdrawal.getString("payload"))
        assertThrows(IllegalArgumentException::class.java) { PracticePack.verify(tampered, key) }
    }
}
