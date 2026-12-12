package org.ethioware.echo

import org.ethioware.echo.pilot.*
import org.junit.Assert.*
import org.junit.Test

class PinAndPlaybackTest {
    private class MemoryFiles : PrivateFiles {
        val values = mutableMapOf<String, ByteArray>()
        override fun names() = values.keys.toList()
        override fun read(name: String) = values[name]
        override fun write(name: String, bytes: ByteArray) { values[name] = bytes }
        override fun delete(name: String) { values.remove(name) }
    }
    private val files = MemoryFiles()
    private val store = PilotStore(files) { 1_765_000_000_000 }

    @Test fun pinIsHashedSaltedAndVerified() {
        store.savePin("4821")
        val record = store.pinRecord()!!
        assertFalse(record.toString().contains("4821"))
        assertTrue(PinLock.matches(record, "4821"))
        assertFalse(PinLock.matches(record, "4822"))
        assertNotEquals(PinLock.create("4821").getString("hash"), record.getString("hash"))
        assertFalse(PinLock.valid("123")); assertFalse(PinLock.valid("12a4")); assertTrue(PinLock.valid("0000"))
        store.clearPin()
        assertNull(store.pinRecord())
        assertFalse(PinLock.matches(null, "4821"))
    }

    @Test fun lockoutStartsAfterFiveFailuresAndIsCapped() {
        assertEquals(0L, PinLock.lockoutMs(4))
        assertEquals(30_000L, PinLock.lockoutMs(5))
        assertEquals(60_000L, PinLock.lockoutMs(6))
        assertEquals(15 * 60_000L, PinLock.lockoutMs(40))
    }

    @Test fun timelineLocatesPositionsAcrossChunks() {
        val timeline = AudioTimeline(listOf(30_000, 30_000, 10_000))
        assertEquals(70_000L, timeline.totalMs)
        assertEquals(0 to 0L, timeline.locate(-5))
        assertEquals(1 to 5_000L, timeline.locate(35_000))
        assertEquals(2 to 0L, timeline.locate(60_000))
        assertEquals(2 to 9_999L, timeline.locate(500_000))
        assertEquals(60_000L, timeline.startOf(2))
    }

    @Test fun timelineUsesSampleEvidenceAndSkipsGaps() {
        val row = store.create(ClassProfile(id = "c"))
        store.append(row.id, byteArrayOf(1), 30_000, 480_000, 0, 0)
        store.append(row.id, byteArrayOf(2), 15_000, 240_000, 0, 0)
        val saved = store.finish(row.id)
        val timeline = AudioTimeline.of(saved)
        assertEquals(2, timeline.segmentMs.size)
        assertEquals(45_000L, timeline.totalMs)
    }

    @Test fun renameIsTrimmedBoundedAndPersisted() {
        val row = store.create(ClassProfile(id = "c"))
        store.append(row.id, byteArrayOf(1), 1_000, 16_000, 0, 0)
        store.finish(row.id)
        store.renameLesson(row.id, "  Grade 2 reading\tweek 1  ")
        assertEquals("Grade 2 readingweek 1", store.lessons().single().title)
        store.renameLesson(row.id, "x".repeat(200))
        assertEquals(MAX_TITLE, store.lessons().single().title.length)
        store.renameLesson(row.id, "   ")
        assertEquals("", store.lessons().single().title)
    }

    @Test fun analyticsBucketsNeverCarryRawDurations() {
        assertEquals("under_1m", Analytics.durationBucket(59))
        assertEquals("30_60m", Analytics.durationBucket(40 * 60))
        assertEquals("over_60m", Analytics.durationBucket(2 * 3600))
    }
}
