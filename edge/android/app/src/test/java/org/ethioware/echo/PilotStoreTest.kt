package org.ethioware.echo

import org.ethioware.echo.pilot.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

class PilotStoreTest {
    private class Files : PrivateFiles {
        val data = mutableMapOf<String, ByteArray>()
        val operations = mutableListOf<String>()
        val reads = mutableListOf<String>()
        var failLessonWrite = false
        var failDeleteOnce: String? = null
        override fun names() = data.keys.toList()
        override fun read(name: String): ByteArray? {
            reads += name
            return data[name]?.clone()
        }
        override fun write(name: String, bytes: ByteArray) {
            if (failLessonWrite && name.startsWith("lesson.")) error("disk full")
            data[name] = bytes.clone()
            operations += "write:$name"
        }
        override fun delete(name: String) {
            if (failDeleteOnce == name) { failDeleteOnce = null; error("interrupted delete") }
            data.remove(name); operations += "delete:$name"
        }
    }
    private val files = Files()
    private var time = Instant.parse("2026-10-05T07:00:00Z").toEpochMilli()
    private val store = PilotStore(files) { time }
    private val profile = ClassProfile(id = "class-one", grade = 4, language = "om")
    private fun recorded(): LocalLesson {
        val row = store.create(profile)
        store.append(row.id, byteArrayOf(1, 2), 30_000, 480_000, 2, 0)
        return row
    }

    private fun savedPart(minutes: Int, marker: Byte, reason: String = "", classProfile: ClassProfile = profile): LocalLesson {
        val row = store.create(classProfile)
        repeat(minutes * 2) { store.append(row.id, byteArrayOf(marker), 30_000, 480_000, 0, 0) }
        time += minutes * 60_000L
        return store.finish(row.id, reason)
    }

    @Test fun `combined recording plays captured parts in time order and does not duplicate audio`() {
        val first = savedPart(14, 1, "Microphone route changed.")
        time += 7 * 60_000L
        val second = savedPart(16, 2)
        val latest = listOf(second, first)
        assertEquals(latest.map { it.id }, suggestCombinedSources(latest))
        store.now()
        files.operations.clear()

        val combined = store.combineRecordings(latest.map { it.id })
        assertEquals(30 * 60_000L, combined.capturedMs)
        assertEquals(listOf(first.id, second.id), combined.sources.map { it.id })
        assertEquals(listOf("write:combined.${combined.id}"), files.operations)
        assertEquals(combined.id, store.combineRecordings(listOf(first.id, second.id)).id)
        assertEquals(2, store.lessons().size)

        val reopened = PilotStore(files) { time }.also { it.recover() }
        assertEquals(combined, reopened.combinedRecordings(reopened.lessons()).single())
        assertArrayEquals(byteArrayOf(1), reopened.combinedAudio(combined.id, first.id, first.chunks - 1))
        assertArrayEquals(byteArrayOf(2), reopened.combinedAudio(combined.id, second.id, 0))
        reopened.removeCombinedRecording(combined.id)
        assertTrue(reopened.combinedRecordings(reopened.lessons()).isEmpty())
        assertArrayEquals(byteArrayOf(1), reopened.audio(first.id, 0))
        assertArrayEquals(byteArrayOf(2), reopened.audio(second.id, 0))
    }

    @Test fun `combination enforces duration class and interruption requirements`() {
        val interrupted = savedPart(16, 1, "Microphone route changed.")
        val short = savedPart(13, 2)
        val limit = savedPart(24, 3)
        val long = savedPart(25, 4)
        val other = savedPart(16, 5, classProfile = profile.copy(id = "class-two"))
        val invalid = listOf(
            listOf(interrupted, short), listOf(interrupted, long), listOf(interrupted, other),
            listOf(short, limit), listOf(interrupted, interrupted),
        )
        for (parts in invalid) {
            assertThrows(IllegalArgumentException::class.java) { store.combineRecordings(parts.map { it.id }) }
        }
        assertEquals(40 * 60_000L, store.combineRecordings(listOf(limit.id, interrupted.id)).capturedMs)
    }

    @Test fun `combined playback stops if a source is deleted or expires`() {
        val first = savedPart(15, 1, "Microphone route changed.")
        val second = savedPart(15, 2)
        val third = savedPart(20, 3, "Microphone route changed.")
        val expiredGroup = store.combineRecordings(listOf(first.id, second.id))
        val deletedGroup = store.combineRecordings(listOf(second.id, third.id))

        time = first.expiresAt
        assertThrows(IllegalStateException::class.java) { store.combinedAudio(expiredGroup.id, second.id, 0) }
        store.expire()
        assertFalse(files.names().contains("combined.${expiredGroup.id}"))
        assertArrayEquals(byteArrayOf(2), store.combinedAudio(deletedGroup.id, second.id, 0))

        store.deleteLesson(third.id)
        assertThrows(IllegalStateException::class.java) { store.combinedAudio(deletedGroup.id, second.id, 0) }
        assertTrue(store.combinedRecordings(store.lessons()).isEmpty())
        assertTrue(files.names().none { it.startsWith("combined.") })
    }

    @Test fun `grade four and all four classroom languages are supported`() {
        LANGUAGES.keys.forEach { assertTrue(profile.copy(language = it).valid()) }
        assertFalse(profile.copy(grade = 5).valid())
        assertFalse(profile.copy(size = 0).valid())
    }
    @Test fun `secondary profile is scoped and legacy profile retains its cohort`() {
        val secondary = profile.copy(grade = 11, subject = "Mathematics", goal = "math_reasoning", topic = "Quadratic equations")
        assertTrue(secondary.valid())
        assertEquals("secondary", ClassProfile.parse(secondary.json()).cohort)
        assertEquals("Quadratic equations", ClassProfile.parse(secondary.json()).topic)
        assertFalse(secondary.copy(goal = "reading").valid())
        assertFalse(secondary.copy(grade = 10).valid())
        val legacy = profile.json().apply { remove("schema"); remove("cohort"); remove("topic") }
        assertEquals("early_grade", ClassProfile.parse(legacy).cohort)
        assertEquals("", ClassProfile.parse(legacy).topic)
        assertThrows(IllegalArgumentException::class.java) {
            ClassProfile.parse(secondary.json().put("cohort", "early_grade"))
        }
    }
    @Test fun `draft practice selection respects secondary subject`() {
        val math = profile.copy(grade = 11, subject = "Mathematics", goal = "math_reasoning")
        assertTrue(Coaching.available(math).any { it.id == "math_reasoning" })
        assertFalse(Coaching.available(math).any { it.id == "reading" })
        assertFalse(Coaching.available(profile).any { it.id == "math_reasoning" })
        assertFalse(Coaching.forGoal(math).reviewed)
    }
    @Test fun `reflection composer is useful without recording and does not invent a metric`() {
        val math = profile.copy(grade = 11, subject = "Mathematics", goal = "math_reasoning")
        val report = ReflectionComposer.compose(math, emptyList(), JSONObject(), Coaching.forGoal(math))
        assertTrue(report.observation.contains("No saved lesson audio"))
        assertTrue(report.limitation.contains("No validated acoustic observation"))
        assertNotNull(report.action)
        assertFalse(report.observation.contains("understood"))
    }
    @Test fun `recording snapshots profile rather than later class edits`() {
        val row = recorded()
        store.finish(row.id)
        store.saveSettings(JSONObject().put("class", profile.copy(grade = 1).json()))
        assertEquals(4, store.lessons().single().profile.grade)
        assertEquals(30_000L, store.lessons().single().capturedMs)
    }
    @Test fun `retention expires audio notes and reflections exactly at thirty days`() {
        val row = recorded()
        store.correct(row.id, "Partner or group work", "Local context", false)
        store.saveReflection(profile.id, LocalDate.parse("2026-10-05"), JSONObject().put("chosen", "understanding"))
        store.saveSettings(JSONObject().put("locale", "om"))
        time += RETENTION_MS - 1
        assertEquals(1, store.lessons().size)
        time++
        assertTrue(store.lessons().isEmpty())
        assertTrue(files.names().none { it.startsWith("audio.") || it.startsWith("reflection.") })
        assertEquals("om", store.settings().getString("locale"))
    }
    @Test fun `changing a reflection does not restart its retention clock`() {
        val week = LocalDate.parse("2026-10-05")
        store.saveReflection(profile.id, week, JSONObject().put("chosen", "reading"))
        time += RETENTION_MS - 1
        store.saveReflection(profile.id, week, JSONObject().put("chosen", "understanding"))
        time++
        assertEquals(0, store.reflection(profile.id, week).length())
    }
    @Test fun `clock rollback cannot resurrect expired data`() {
        recorded()
        val start = time
        time += RETENTION_MS
        store.expire()
        time = start
        assertTrue(store.lessons().isEmpty())
        assertEquals(start + RETENTION_MS, store.now())
    }
    @Test fun `playback denies expired audio even before maintenance runs`() {
        val row = recorded()
        assertArrayEquals(byteArrayOf(1, 2), store.audio(row.id, 0))
        time += RETENTION_MS
        assertThrows(IllegalStateException::class.java) { store.audio(row.id, 0) }
    }
    @Test fun `recovery marks interruption without inventing elapsed duration`() {
        recorded()
        time += 86_400_000
        PilotStore(files) { time }.recover()
        val row = store.lessons().single()
        assertEquals("interrupted", row.status)
        assertEquals(30_000L, row.capturedMs)
        assertTrue(row.reason.contains("completed chunks"))
    }
    @Test fun `a paused lesson keeps the pause as a timeline gap and counts only saved audio`() {
        val row = store.create(profile)
        store.append(row.id, byteArrayOf(1), 1000, 16_000, 0, 0, savedSamples = 16_000)
        // A 3-second phone call, then recording resumes.
        store.append(row.id, byteArrayOf(2), 2000, 32_000, 0, 0, savedSamples = 32_000, gapSamples = 48_000)
        store.finish(row.id, attemptedMs = 6000)
        val saved = store.lessons().single()
        assertEquals("saved", saved.status)
        assertEquals(listOf(0L to 16_000L, 64_000L to 96_000L), saved.chunkEvidence.map { it.startSample to it.endSample })
        assertEquals(3000L, saved.capturedMs)
        assertEquals(.5, store.analyzeSignal(row.id)!!.getDouble("capture_fraction"), 0.0001)
    }
    @Test fun `committed chunks retain bounded sample evidence and attempted time`() {
        val row = store.create(profile)
        store.append(row.id, byteArrayOf(1, 2), 1000, 16_000, 0, 0, commitElapsedMs = 1200, savedSamples = 16_000)
        store.finish(row.id, attemptedMs = 1500)
        val saved = store.lessons().single()
        assertEquals(1, saved.chunkEvidence.size)
        assertEquals(0L, saved.chunkEvidence.single().startSample)
        assertEquals(16_000L, saved.chunkEvidence.single().endSample)
        assertEquals(1500L, saved.attemptedMs)
        assertEquals(1000.0 / 1500, store.analyzeSignal(row.id)!!.getDouble("capture_fraction"), 0.0001)
        assertFalse(store.signalAnalysis(row.id)!!.getBoolean("gap_timing_available"))
    }
    @Test fun `audio check is immediately available from saved metadata without reading audio or writing a report`() {
        val row = store.create(profile)
        store.append(row.id, byteArrayOf(1), 1_000, 16_000, 160, 15_200)
        assertNull(store.signalAnalysis(row.id))
        val saved = store.finish(row.id)
        files.operations.clear()
        files.reads.clear()

        val evidence = SignalAnalysis.evidence(saved)!!
        assertTrue(evidence.frequentClipping)
        assertTrue(evidence.mostlyNearZero)
        assertTrue(store.signalAnalysis(row.id)!!.getBoolean("signal_available"))
        assertTrue(files.operations.isEmpty())
        assertTrue(files.reads.none { it.startsWith("audio.") })

        store.deleteLesson(row.id)
        assertNull(store.signalAnalysis(row.id))
    }
    @Test fun `short or missing signal evidence never claims usable audio`() {
        val row = store.create(profile)
        val empty = store.finish(row.id)
        assertEquals("interrupted", empty.status)
        assertNull(SignalAnalysis.evidence(empty))
        val short = empty.copy(chunks = 1, samples = 100, quiet = 100)
        assertFalse(SignalAnalysis.evidence(short)!!.mostlyNearZero)
        assertNull(SignalAnalysis.evidence(short.copy(quiet = 101)))
    }
    @Test fun `crash between audio and metadata does not count uncommitted audio`() {
        val row = recorded()
        files.failLessonWrite = true
        assertThrows(IllegalStateException::class.java) { store.append(row.id, byteArrayOf(3), 30_000, 1, 0, 0) }
        files.failLessonWrite = false
        store.recover()
        assertEquals(1, store.lessons().single().chunks)
        assertFalse(files.names().contains("audio.${row.id}.1"))
    }
    @Test fun `corrections leave original recording facts intact`() {
        val row = recorded()
        store.correct(row.id, "Other adult or recorded audio", "A colleague visited", true)
        val changed = store.lessons().single()
        assertEquals(30_000L, changed.capturedMs)
        assertEquals(2L, changed.clipped)
        assertTrue(changed.excluded)
        assertEquals("A colleague visited", changed.note)
    }
    @Test fun `weekly reflection isolates classes dates and excluded lessons`() {
        val row = recorded()
        val other = store.create(profile.copy(id = "class-two"))
        store.append(other.id, byteArrayOf(1), 2000, 10, 0, 0)
        val week = LocalDate.parse("2026-10-05")
        val zone = ZoneId.of("Africa/Addis_Ababa")
        assertTrue(weeklyLessons(store.lessons(), profile.id, week, zone).isEmpty())
        store.finish(row.id)
        store.finish(other.id)
        assertEquals(1, weeklyLessons(store.lessons(), profile.id, week, zone).size)
        store.correct(row.id, "Not specified", "", true)
        assertTrue(weeklyLessons(store.lessons(), profile.id, week, ZoneId.of("Africa/Addis_Ababa")).isEmpty())
    }
    @Test fun `ordinary deletion hides immediately and retains only encrypted audio for fifteen days`() {
        val first = recorded()
        val second = recorded()
        files.operations.clear()
        store.deleteLesson(first.id)
        assertEquals(second.id, store.lessons().single().id)
        assertFalse(files.names().contains("lesson.${first.id}"))
        assertTrue(files.names().contains("audio.${first.id}.0"))
        assertTrue(files.names().contains("deletion.${first.id}"))
        assertTrue(files.operations.indexOf("write:deletion.${first.id}") < files.operations.indexOf("delete:lesson.${first.id}"))
        assertThrows(IllegalStateException::class.java) { store.audio(first.id, 0) }
        assertThrows(IllegalStateException::class.java) { store.deleteLesson(first.id) }

        time += SHADOW_DELETE_MS - 1
        store.expire()
        assertTrue(files.names().contains("audio.${first.id}.0"))
        time++
        store.expire()
        assertTrue(files.names().none { it.contains(first.id) })
    }
    @Test fun `shadow deletion deadline supersedes the earlier active expiry`() {
        val row = recorded()
        time += RETENTION_MS - 24 * 60 * 60 * 1000L
        store.deleteLesson(row.id)
        time += 24 * 60 * 60 * 1000L
        store.expire()
        assertTrue(files.names().contains("audio.${row.id}.0"))
        time += SHADOW_DELETE_MS - 24 * 60 * 60 * 1000L
        store.expire()
        assertTrue(files.names().none { it.contains(row.id) })
    }
    @Test fun `restart keeps shadow deleted audio inaccessible until cleanup deadline`() {
        val row = recorded()
        store.deleteLesson(row.id)
        PilotStore(files) { time }.recover()
        assertTrue(store.lessons().isEmpty())
        assertTrue(files.names().contains("audio.${row.id}.0"))
        time += SHADOW_DELETE_MS
        PilotStore(files) { time }.recover()
        assertTrue(files.names().none { it.contains(row.id) })
    }
    @Test fun `committed tombstone hides a lesson when metadata cleanup is interrupted`() {
        val row = recorded()
        files.failDeleteOnce = "lesson.${row.id}"
        store.deleteLesson(row.id)
        assertTrue(files.names().contains("lesson.${row.id}"))
        assertTrue(store.lessons().isEmpty())
        assertThrows(IllegalStateException::class.java) { store.audio(row.id, 0) }

        PilotStore(files) { time }.recover()
        assertFalse(files.names().contains("lesson.${row.id}"))
        assertTrue(files.names().contains("audio.${row.id}.0"))
    }
    @Test fun `delete all immediately purges shadow deleted audio`() {
        val row = recorded()
        store.deleteLesson(row.id)
        store.clearCollectedData()
        assertTrue(files.names().none { it.contains(row.id) })
    }
    @Test fun `research withdrawal immediately purges shadow deleted audio`() {
        val row = recorded()
        store.deleteLesson(row.id)
        store.withdrawResearch()
        assertTrue(files.names().none { it.contains(row.id) })
    }
    @Test fun `erase collected data preserves class configuration`() {
        recorded()
        store.saveSettings(JSONObject().put("selected", profile.id))
        store.clearCollectedData()
        assertTrue(store.lessons().isEmpty())
        assertEquals(profile.id, store.settings().getString("selected"))
    }
    @Test fun `settings patches preserve reminder deduplication state`() {
        store.saveSettings(JSONObject().put("remindedWeek", "2026-10-05").put("locale", "en"))
        store.patchSettings(JSONObject().put("locale", "om"))
        assertEquals("2026-10-05", store.settings().getString("remindedWeek"))
        assertEquals("om", store.settings().getString("locale"))
    }
    @Test fun `audit is bounded and analytics is allowlisted and opt in`() {
        repeat(140) { store.auditEvent("storage", "cleanup_retry", "completed", retryBucket = 1) }
        val audit = JSONObject(files.data.getValue("audit").toString(Charsets.UTF_8)).getJSONArray("events")
        assertEquals(128, audit.length())
        assertFalse(audit.getJSONObject(0).has("detail"))
        store.usabilityEvent("review_opened", mapOf("language" to "am"))
        assertFalse(files.names().contains("usability"))
        store.patchSettings(JSONObject().put("syntheticAnalytics", true))
        store.usabilityEvent("review_opened", mapOf("language" to "am"))
        assertEquals("review_opened", JSONObject(files.data.getValue("usability").toString(Charsets.UTF_8)).getJSONArray("events").getJSONObject(0).getString("name"))
        assertThrows(IllegalArgumentException::class.java) { store.usabilityEvent("screen_capture", mapOf("path" to "private")) }
    }
    @Test fun `amharic card pack has parity with every released draft card`() {
        Coaching.cards.forEach { card ->
            val localized = localizedCard(card, "am")
            assertTrue(localized.title.any { it in 'ሀ'..'፿' })
            assertEquals(card.steps.size, localized.steps.size)
            assertTrue(localized.example.isNotBlank())
            assertTrue(localized.limitations.isNotBlank())
            assertTrue(localized.notFitWhen.isNotBlank())
        }
    }
    @Test fun `a corrupt record is not replaced by synthetic or empty data`() {
        val row = recorded()
        files.data["lesson.${row.id}"] = "corrupt".toByteArray()
        assertThrows(Exception::class.java) { store.lessons() }
        assertTrue(files.names().any { it.startsWith("audio.") })
    }
    @Test fun `reading specific coaching is not suggested for mathematics`() {
        assertEquals("understanding", Coaching.forGoal("reading", "Mathematics").id)
        assertEquals("reading", Coaching.forGoal("reading", "Reading").id)
    }
}
