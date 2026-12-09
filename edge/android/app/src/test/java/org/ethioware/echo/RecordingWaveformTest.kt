package org.ethioware.echo

import org.ethioware.echo.pilot.CAPTURE_RATE
import org.ethioware.echo.pilot.RecordingWaveform
import org.ethioware.echo.pilot.WAVEFORM_BARS
import org.ethioware.echo.pilot.WAVEFORM_STEP_MS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordingWaveformTest {
    private val samplesPerWindow = CAPTURE_RATE * WAVEFORM_STEP_MS / 1000

    private fun RecordingWaveform.window(amplitude: Int) =
        repeat(samplesPerWindow) { addSample((if (it % 2 == 0) amplitude else -amplitude).toShort()) }

    @Test fun completesAWindowOnlyAfterEnoughSamples() {
        val waveform = RecordingWaveform()
        repeat(samplesPerWindow - 1) { waveform.addSample(1000) }
        assertEquals(0, waveform.completedWindows)
        waveform.addSample(1000)
        assertEquals(1, waveform.completedWindows)
    }

    @Test fun silenceIsFlatAndFullScaleIsFull() {
        val waveform = RecordingWaveform()
        waveform.window(0)
        waveform.window(32767)
        assertEquals(listOf(0f, 1f), waveform.levels().takeLast(2))
    }

    @Test fun softSpeechIsClearlyVisible() {
        // About -40 dBFS, typical of a teacher a few metres from the phone.
        val waveform = RecordingWaveform()
        waveform.window(328)
        val level = waveform.levels().last()
        assertTrue("level was $level", level in .25f..0.4f)
    }

    @Test fun louderIsTaller() {
        assertTrue(RecordingWaveform.level(3000.0) > RecordingWaveform.level(300.0))
        assertEquals(0f, RecordingWaveform.level(0.0))
    }

    @Test fun keepsOnlyTheMostRecentBarsInTimeOrder() {
        val waveform = RecordingWaveform()
        val amplitudes = (1..WAVEFORM_BARS + 5).map { it * 200 }
        amplitudes.forEach { waveform.window(it) }
        val expected = amplitudes.takeLast(WAVEFORM_BARS).map { RecordingWaveform.level(it.toDouble()) }
        assertEquals(expected, waveform.levels())
    }
}
