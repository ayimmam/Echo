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

internal object LessonAnalysis {
    val changes = MutableStateFlow(0L)

    fun schedule(context: Context) {
        val scheduler = context.getSystemService(JobScheduler::class.java)
        for ((id, charging) in listOf(3105 to true, 3106 to false)) {
            if (scheduler.getPendingJob(id) != null) continue
            scheduler.schedule(JobInfo.Builder(id, ComponentName(context, LessonAnalysisJob::class.java))
                .setRequiresCharging(charging).setRequiresDeviceIdle(!charging)
                .setRequiresBatteryNotLow(true).setRequiresStorageNotLow(true).setPersisted(true).build())
        }
    }

    fun revision(row: LocalLesson) = "${row.checkpointAt}:${row.chunks}:${row.capturedMs}:${row.samples}"

    /** Runs [block]; any exception except an [AnalysisFailure] becomes an [AnalysisFailure] with [code]. */
    private fun <T> stage(code: String, block: () -> T): T = try {
        block()
    } catch (error: AnalysisFailure) {
        throw error
    } catch (error: Exception) {
        throw AnalysisFailure(code, error)
    }

    fun run(
        row: LocalLesson, store: PilotStore, language: WindowModel?, sound: WindowModel?, cancelled: () -> Boolean,
    ): JSONObject {
        val windows = JSONArray()
        val tally = AnalysisTally()
        val samples = ShortArray(ANALYSIS_WINDOW_SAMPLES)
        var offset = 0L
        var previousInputEnd = 0L
        var fill = 0
        val started = System.nanoTime()
        val soundTime = StageTime()
        val languageTime = StageTime()
        fun consume() {
            if (fill == 0) return
            check(!cancelled())
            val levels = InputLevels.of(samples, fill)
            val rejection = windowRejection(levels, samples.size)
            val soundGuess = if (rejection == null && sound != null) {
                stage("sound_inference_failed") { soundTime.measure { sound.predict(samples) } }
            } else null
            val soundResult = if (rejection == null) soundBucket(soundGuess, sound != null) else null
            val speech = rejection == null && soundResult != "no_voice"
            val estimate = if (speech && language != null) {
                stage("language_inference_failed") { languageTime.measure { language.predict(samples) } }
            } else null
            val languageResult = if (speech) languageBucket(estimate, language != null) else null
            tally.add(fill, levels.quietInput, rejection, soundResult, languageResult)
            windows.put(JSONObject().put("offset_samples", offset).put("samples", fill)
                .put("usable", rejection == null).put("quiet_input", levels.quietInput)
                .put("rejected", rejection ?: JSONObject.NULL).put("sound", soundResult ?: JSONObject.NULL)
                .put("sound_score", soundGuess?.score ?: JSONObject.NULL)
                .put("language", estimate?.label ?: JSONObject.NULL).put("score", estimate?.score ?: JSONObject.NULL)
                .put("accepted", estimate != null && languageResult == estimate.label))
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
                val audio = stage("audio_unreadable") { store.audio(row.id, index) }
                stage("decode_failed") {
                    decode(audio, cancelled) { value ->
                        if (chunkSamples < limit) {
                            chunkSamples++
                            samples[fill++] = value
                            if (fill == samples.size) consume()
                        }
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
        check(tally.balanced) { "Unbalanced analysis accounting" }
        val decoded = tally.decoded
        val totalMs = (System.nanoTime() - started) / 1_000_000.0
        val modelMs = soundTime.totalMs + languageTime.totalMs
        val timing = JSONObject().put("total_ms", totalMs.rounded())
            // Decode is interleaved with inference, so it is reported as the remainder (decode + windowing + output).
            .put("decode_and_other_ms", (totalMs - modelMs).coerceAtLeast(0.0).rounded())
            .put("sound_model", soundTime.json()).put("language_model", languageTime.json())
            .put("audio_ms", decoded * 1000 / CAPTURE_RATE)
            .put("realtime_factor", if (decoded > 0) (totalMs / (decoded * 1000.0 / CAPTURE_RATE)).rounded(4) else JSONObject.NULL)
        val label = pooledLanguage(language != null, tally.language)
        val value = SignalAnalysis.build(row).put("rules", ANALYSIS_RULES).put("revision", revision(row))
            .put("language_model", language?.version ?: JSONObject.NULL)
            .put("sound_model", sound?.version ?: JSONObject.NULL)
            .put("estimated_language", label ?: JSONObject.NULL)
            .put("failure", JSONObject.NULL)
            .put("windows", windows).put("timing", timing)
        return tally.writeTo(value)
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
    private val cancellations = mutableMapOf<Int, AtomicBoolean>()

    companion object {
        private val worker = Executors.newSingleThreadExecutor { action ->
            Thread(action, "Echo lesson analysis").apply { priority = Thread.MIN_PRIORITY }
        }
    }

    override fun onStartJob(params: JobParameters): Boolean {
        val stop = AtomicBoolean(false)
        if (params.jobId == 3103) {
            // An upgrade can inherit the old unconstrained persisted job.
            LessonAnalysis.schedule(this)
            return false
        }
        cancellations[params.jobId] = stop
        worker.execute {
            val interrupted = { stop.get() || RecordingMonitor.state.running }
            val retry = runCatching {
                if (interrupted()) return@runCatching true
                val store = PilotRuntime.store(this)
                val languageDeclared = runCatching { modelVersion(this, "language") }
                val soundDeclared = runCatching { modelVersion(this, "sound") }
                val modelVersion = languageDeclared.getOrDefault("invalid")
                val soundVersion = soundDeclared.getOrDefault("invalid")
                val version = "$ANALYSIS_RULES:$modelVersion:$soundVersion"
                val pending = store.lessons().filter { it.review != null && store.analysisPending(it, version) }
                if (pending.isEmpty()) return@runCatching false
                val loadStart = System.nanoTime()
                val (languageModel, languageState) = openModelState(languageDeclared) { openWindowModel(this, "language") }
                languageModel.use { language ->
                    val (soundModel, soundState) = openModelState(soundDeclared) { openWindowModel(this, "sound") }
                    soundModel.use { sound ->
                        val loadMs = (System.nanoTime() - loadStart) / 1_000_000.0
                        for (row in pending) {
                            if (interrupted()) return@runCatching true
                            val value = runCatching { LessonAnalysis.run(row, store, language, sound, interrupted) }
                                .getOrElse { error ->
                                    SignalAnalysis.build(row).put("rules", ANALYSIS_RULES)
                                        .put("failure", analysisFailureCode(error))
                                }
                            if (interrupted()) return@runCatching true
                            // Per kind: loaded / absent / failed with a reason (hash_mismatch, invalid_manifest, load_failed, out_of_memory).
                            value.put("models", JSONObject().put("language", languageState.json()).put("sound", soundState.json()))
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
            mainExecutor.execute {
                if (cancellations[params.jobId] === stop) {
                    cancellations.remove(params.jobId)
                    jobFinished(params, retry)
                }
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        cancellations.remove(params.jobId)?.set(true)
        return true
    }
}
