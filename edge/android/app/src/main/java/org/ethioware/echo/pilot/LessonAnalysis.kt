package org.ethioware.echo.pilot

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

internal interface WindowModel : java.io.Closeable {
    val version: String
    fun predict(samples: ShortArray): WindowPrediction?
}

internal data class WindowPrediction(val label: String, val score: Double)

internal const val ANALYSIS_WINDOW_SAMPLES = CAPTURE_RATE * 4
private const val RULES = "december-audio-v1"

internal object LessonAnalysis {
    val changes = MutableStateFlow(0L)

    fun schedule(context: Context) {
        val scheduler = context.getSystemService(JobScheduler::class.java)
        if (scheduler.getPendingJob(3103) == null) {
            scheduler.schedule(JobInfo.Builder(3103, ComponentName(context, LessonAnalysisJob::class.java))
                .setMinimumLatency(1_000).setPersisted(true).build())
        }
    }

    fun revision(row: LocalLesson) = "${row.checkpointAt}:${row.chunks}:${row.capturedMs}:${row.samples}"

    fun run(
        row: LocalLesson, store: PilotStore, language: WindowModel?, sound: WindowModel?, cancelled: () -> Boolean,
    ): JSONObject {
        val windows = JSONArray()
        val languageSamples = mutableMapOf<String, Long>()
        val soundSamples = linkedMapOf("single_voice" to 0L, "overlapping_voices" to 0L, "no_voice" to 0L, "indeterminate" to 0L)
        val samples = ShortArray(ANALYSIS_WINDOW_SAMPLES)
        var decoded = 0L
        var usable = 0L
        var quiet = 0L
        var offset = 0L
        var previousInputEnd = 0L
        var fill = 0
        val started = System.nanoTime()
        val soundTime = StageTime()
        val languageTime = StageTime()
        fun consume() {
            if (fill == 0) return
            check(!cancelled())
            var clipped = 0
            var low = 0
            for (index in 0 until fill) {
                val amplitude = kotlin.math.abs(samples[index].toInt())
                if (amplitude >= 32_760) clipped++
                if (amplitude <= 64) low++
            }
            val quietInput = low * 100 >= fill * 95
            if (quietInput) quiet += fill
            val acceptable = fill == samples.size && clipped * 100 < fill && !quietInput
            val soundGuess = if (acceptable && sound != null) soundTime.measure { sound.predict(samples) } else null
            val mode = soundGuess?.label?.takeIf { it in soundSamples && soundGuess.score >= .75 } ?: "indeterminate"
            val speech = acceptable && mode != "no_voice"
            val estimate = if (speech && language != null) languageTime.measure { language.predict(samples) } else null
            val accepted = estimate?.label?.takeIf { estimate.score >= .75 }
            if (estimate != null && accepted != null) {
                languageSamples[accepted] = languageSamples.getOrDefault(accepted, 0) + fill
            }
            if (acceptable) usable += fill
            soundSamples[mode] = soundSamples.getValue(mode) + fill
            windows.put(JSONObject().put("offset_samples", offset).put("samples", fill)
                .put("usable", acceptable).put("quiet_input", quietInput).put("sound_mode", mode)
                .put("language", estimate?.label ?: JSONObject.NULL).put("score", estimate?.score ?: JSONObject.NULL)
                .put("accepted", accepted != null))
            offset += fill
            fill = 0
        }
        try {
            for (index in 0 until row.chunks) {
                check(!cancelled())
                val evidence = row.chunkEvidence.getOrNull(index)
                if (evidence != null && evidence.startSample != previousInputEnd) {
                    consume()
                    offset = evidence.startSample
                }
                val limit = evidence?.let { it.endSample - it.startSample } ?: (CAPTURE_RATE * 35L)
                var chunkSamples = 0L
                decode(store.audio(row.id, index), cancelled) { value ->
                    if (chunkSamples < limit) {
                        chunkSamples++
                        decoded++
                        samples[fill++] = value
                        if (fill == samples.size) consume()
                    }
                }
                if (evidence != null) {
                    if (chunkSamples < limit) {
                        consume()
                        offset = evidence.endSample
                    }
                    previousInputEnd = evidence.endSample
                }
            }
            consume()
        } finally {
            samples.fill(0)
        }
        val totalMs = (System.nanoTime() - started) / 1_000_000.0
        val modelMs = soundTime.totalMs + languageTime.totalMs
        val timing = JSONObject().put("total_ms", totalMs.rounded())
            // Decode is interleaved with inference, so it is reported as the remainder (decode + windowing + output).
            .put("decode_and_other_ms", (totalMs - modelMs).coerceAtLeast(0.0).rounded())
            .put("sound_model", soundTime.json()).put("language_model", languageTime.json())
            .put("audio_ms", decoded * 1000 / CAPTURE_RATE)
            .put("realtime_factor", if (decoded > 0) (totalMs / (decoded * 1000.0 / CAPTURE_RATE)).rounded(4) else JSONObject.NULL)
        val am = languageSamples.getOrDefault("am", 0)
        val en = languageSamples.getOrDefault("en", 0)
        val acceptedSamples = languageSamples.values.sum()
        val minLanguageSamples = ANALYSIS_WINDOW_SAMPLES.toLong()
        val label = when {
            language == null -> null
            am + en < minLanguageSamples || am + en < acceptedSamples * .8 -> "uncertain"
            am >= minLanguageSamples && en >= minLanguageSamples && minOf(am, en) >= (am + en) * .2 -> "both"
            am >= en -> "am"
            else -> "en"
        }
        return SignalAnalysis.build(row).put("rules", RULES).put("revision", revision(row))
            .put("language_model", language?.version ?: JSONObject.NULL)
            .put("sound_model", sound?.version ?: JSONObject.NULL)
            .put("decoded_samples", decoded).put("usable_samples", usable).put("quiet_samples", quiet)
            .put("language_accepted_samples", acceptedSamples)
            .put("language_samples", JSONObject(languageSamples)).put("estimated_language", label ?: JSONObject.NULL)
            .put("sound_samples", JSONObject(soundSamples)).put("windows", windows).put("timing", timing)
    }

    private fun decode(bytes: ByteArray, cancelled: () -> Boolean, sample: (Short) -> Unit) {
        MemoryAudio(bytes).use { source ->
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(source)
                check(extractor.trackCount == 1)
                val format = extractor.getTrackFormat(0)
                check(format.getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_AUDIO_AAC)
                extractor.selectTrack(0)
                val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
                try {
                    codec.configure(format, null, null, 0)
                    codec.start()
                    val info = MediaCodec.BufferInfo()
                    var inputEnded = false
                    var outputEnded = false
                    var deadline = SystemClock.elapsedRealtime() + 4_000
                    while (!outputEnded) {
                        check(!cancelled() && SystemClock.elapsedRealtime() < deadline)
                        if (!inputEnded) {
                            val input = codec.dequeueInputBuffer(2_000)
                            if (input >= 0) {
                                val buffer = requireNotNull(codec.getInputBuffer(input))
                                buffer.clear()
                                val size = extractor.readSampleData(buffer, 0)
                                if (size < 0) {
                                    codec.queueInputBuffer(input, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                    inputEnded = true
                                } else {
                                    codec.queueInputBuffer(input, 0, size, extractor.sampleTime, 0)
                                    extractor.advance()
                                }
                            }
                        }
                        val index = codec.dequeueOutputBuffer(info, 2_000)
                        if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                            val output = codec.outputFormat
                            check(output.getInteger(MediaFormat.KEY_SAMPLE_RATE) == CAPTURE_RATE &&
                                output.getInteger(MediaFormat.KEY_CHANNEL_COUNT) == 1 &&
                                output.getInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT) == AudioFormat.ENCODING_PCM_16BIT)
                        }
                        if (index >= 0) {
                            try {
                                if (info.size > 0) {
                                    val buffer = requireNotNull(codec.getOutputBuffer(index)).order(ByteOrder.nativeOrder())
                                    buffer.limit(info.offset + info.size)
                                    buffer.position(info.offset)
                                    while (buffer.remaining() >= 2) sample(buffer.short)
                                }
                                deadline = SystemClock.elapsedRealtime() + 4_000
                                outputEnded = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                            } finally {
                                codec.releaseOutputBuffer(index, false)
                            }
                        }
                    }
                } finally {
                    codec.release()
                }
            } finally {
                extractor.release()
            }
        }
    }
}

/** Wall-clock time spent in one inference stage, for on-device performance measurement only. */
internal class StageTime {
    var calls = 0
        private set
    private var totalNanos = 0L
    private var maxNanos = 0L
    val totalMs get() = totalNanos / 1_000_000.0

    fun <T> measure(block: () -> T): T {
        val start = System.nanoTime()
        try {
            return block()
        } finally {
            val elapsed = System.nanoTime() - start
            calls++
            totalNanos += elapsed
            maxNanos = maxOf(maxNanos, elapsed)
        }
    }

    fun json(): JSONObject = JSONObject().put("calls", calls).put("total_ms", totalMs.rounded())
        .put("mean_ms", if (calls > 0) (totalMs / calls).rounded() else JSONObject.NULL)
        .put("max_ms", (maxNanos / 1_000_000.0).rounded())
}

private fun Double.rounded(places: Int = 1): Double {
    val factor = Math.pow(10.0, places.toDouble())
    return Math.round(this * factor) / factor
}

class LessonAnalysisJob : JobService() {
    private var cancelled: AtomicBoolean? = null

    companion object {
        private val worker = Executors.newSingleThreadExecutor { action ->
            Thread(action, "Echo lesson analysis").apply { priority = Thread.MIN_PRIORITY }
        }
    }

    override fun onStartJob(params: JobParameters): Boolean {
        val stop = AtomicBoolean(false)
        cancelled = stop
        worker.execute {
            val interrupted = { stop.get() || RecordingMonitor.state.running }
            val retry = runCatching {
                val store = PilotRuntime.store(this)
                val modelVersion = runCatching { modelVersion(this, "language") }.getOrDefault("invalid")
                val soundVersion = runCatching { modelVersion(this, "sound") }.getOrDefault("invalid")
                val version = "$RULES:$modelVersion:$soundVersion"
                val pending = store.lessons().filter { it.review != null && store.analysisPending(it, version) }
                if (pending.isEmpty()) return@runCatching false
                val loadStart = System.nanoTime()
                runCatching { openWindowModel(this, "language") }.getOrNull().use { language ->
                    runCatching { openWindowModel(this, "sound") }.getOrNull().use { sound ->
                        val loadMs = (System.nanoTime() - loadStart) / 1_000_000.0
                        for (row in pending) {
                            if (interrupted()) return@runCatching true
                            val value = runCatching { LessonAnalysis.run(row, store, language, sound, interrupted) }
                                .getOrElse { SignalAnalysis.build(row).put("failure", "analysis_unavailable") }
                            if (interrupted()) return@runCatching true
                            if (modelVersion != "none" && language == null || soundVersion != "none" && sound == null) {
                                value.put("failure", "model_unavailable")
                            }
                            value.optJSONObject("timing")?.let { timing ->
                                timing.put("model_load_ms", loadMs.rounded())
                                // Numbers only: no lesson id, audio, or labels reach logcat.
                                Log.i("EchoTiming", "audio_ms=${timing.opt("audio_ms")} total_ms=${timing.opt("total_ms")} " +
                                    "rtf=${timing.opt("realtime_factor")} load_ms=${timing.opt("model_load_ms")} " +
                                    "decode_other_ms=${timing.opt("decode_and_other_ms")} " +
                                    "sound=${timing.optJSONObject("sound_model")} language=${timing.optJSONObject("language_model")}")
                            }
                            store.commitAnalysis(row, version, value)
                            LessonAnalysis.changes.value += 1
                        }
                    }
                }
                false
            }.getOrDefault(true)
            if (!stop.get()) jobFinished(params, retry)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        cancelled?.set(true)
        return true
    }
}
