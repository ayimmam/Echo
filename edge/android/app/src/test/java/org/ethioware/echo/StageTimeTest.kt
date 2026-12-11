package org.ethioware.echo.pilot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StageTimeTest {
    @Test
    fun countsCallsAndReturnsTheBlockValue() {
        val time = StageTime()
        assertEquals("a", time.measure { "a" })
        assertEquals(2, time.measure { 2 })
        assertEquals(2, time.calls)
        val json = time.json()
        assertEquals(2, json.getInt("calls"))
        assertTrue(json.getDouble("total_ms") >= 0.0)
        assertTrue(json.getDouble("max_ms") <= json.getDouble("total_ms") + 0.1)
    }

    @Test
    fun countsACallThatThrows() {
        val time = StageTime()
        runCatching { time.measure { error("model failed") } }
        assertEquals(1, time.calls)
    }

    @Test
    fun emptyStageHasNoMean() {
        assertTrue(StageTime().json().isNull("mean_ms"))
    }
}
