package org.ethioware.echo.pilot

import kotlin.math.log10
import kotlin.math.sqrt

internal const val WAVEFORM_STEP_MS = 30
internal const val WAVEFORM_BARS = 120

/** Loudness strips for the live recorder: one bar per 30 ms, newest last, each 0..1. */
internal class RecordingWaveform {
    private val levels = FloatArray(WAVEFORM_BARS)
    private var next = 0
    private var samples = 0
    private var sumSquares = 0.0
    private val windowSamples = CAPTURE_RATE * WAVEFORM_STEP_MS / 1000

    var completedWindows = 0
        private set

    fun addSample(sample: Short) {
        val value = sample.toDouble()
        sumSquares += value * value
        samples++
        if (samples == windowSamples) {
            levels[next] = level(sqrt(sumSquares / samples))
            next = (next + 1) % levels.size
            completedWindows++
            samples = 0
            sumSquares = 0.0
        }
    }

    fun levels(): List<Float> = List(levels.size) { levels[(next + it) % levels.size] }

    companion object {
        /** Below this, a bar is a dot. Low enough that quiet classroom speech is visible. */
        const val FLOOR_DB = -55.0
        const val CEILING_DB = -6.0

        /** Maps RMS to a 0..1 height on a decibel scale, which is what makes the strips sensitive to soft speech. */
        fun level(rms: Double): Float {
            if (rms <= 0) return 0f
            val db = 20 * log10(rms / 32768.0)
            return ((db - FLOOR_DB) / (CEILING_DB - FLOOR_DB)).coerceIn(0.0, 1.0).toFloat()
        }
    }
}
