package org.ethioware.echo.pilot

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRecordingConfiguration
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.os.StatFs
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import android.os.Handler
import android.os.Looper
import android.os.Build
import java.io.ByteArrayOutputStream
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import org.ethioware.echo.MainActivity

enum class CaptureWarning { QUIET, CLIPPING }

data class RecordingStatus(
    val running: Boolean = false,
    val seconds: Long = 0,
    val message: String = "",
    val lessonId: String? = null,
    val stopping: Boolean = false,
    val failed: Boolean = false,
    /** Capture is waiting for a call to end or the microphone to return. Saved audio is already committed. */
    val paused: Boolean = false,
    val pauseReason: String = "",
    val warning: CaptureWarning? = null,
)

internal fun pauseMessage(key: String, locale: String) = when (key) {
    "call" -> tr(locale, "Paused for a phone call. Recording resumes when the call ends.",
        "ለስልክ ጥሪ ቆሟል። ጥሪው ሲያበቃ መቅዳቱ ይቀጥላል።")
    "busy" -> tr(locale, "Paused: another app is using the microphone. Recording resumes when it is free.",
        "ቆሟል፦ ሌላ መተግበሪያ ማይክሮፎኑን እየተጠቀመ ነው። ማይክሮፎኑ ሲለቀቅ መቅዳቱ ይቀጥላል።")
    else -> tr(locale, "Paused: microphone disconnected. Reconnect it to continue recording.",
        "ቆሟል፦ ማይክሮፎኑ ተቋርጧል። መቅዳቱን ለመቀጠል እንደገና ያገናኙት።")
}

/** Interruptions that pause a lesson instead of ending it. */
internal enum class Pause(val key: String) { CALL("call"), BUSY("busy"), MICROPHONE("microphone") }
object RecordingMonitor {
    var state by mutableStateOf(RecordingStatus()); internal set
    internal var levels by mutableStateOf(emptyList<Float>())
}

/** Recorder owns the microphone, not the Activity. It never starts itself after reboot/process death. */
class RecordingService : Service() {
    private val stop = AtomicBoolean(false)
    private val main = Handler(Looper.getMainLooper())
    private var worker: Thread? = null
    private var wake: PowerManager.WakeLock? = null
    private var locale = "en"
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            stop.set(true)
            if (worker == null) stopSelf()
            else if (RecordingMonitor.state.running) RecordingMonitor.state = RecordingMonitor.state.copy(stopping = true)
            return START_NOT_STICKY
        }
        if (worker != null) return START_NOT_STICKY
        if (intent?.action != START || checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            publish(RecordingStatus(message = "Microphone permission is needed to record.", failed = true))
            stopSelf(); return START_NOT_STICKY
        }
        locale = appLanguage(intent.getStringExtra("locale").orEmpty())
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, if (locale == "am") "የክፍል ቅጂ" else "Classroom recording", NotificationManager.IMPORTANCE_LOW))
        try {
            if (Build.VERSION.SDK_INT >= 30) startForeground(3100, notification(locale), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            else startForeground(3100, notification(locale))
        }
        catch (_: Exception) {
            publish(RecordingStatus(message = "Android blocked microphone access. Open Echo and check permissions.", failed = true))
            stopSelf(); return START_NOT_STICKY
        }
        stop.set(false)
        val external = intent.getBooleanExtra("external", true)
        val profile = runCatching { ClassProfile.parse(org.json.JSONObject(intent.getStringExtra("profile") ?: "")) }.getOrNull()
        if (profile == null || !profile.valid()) {
            publish(RecordingStatus(message = "Check your class details and try again.", failed = true))
            stopSelf(); return START_NOT_STICKY
        }
        RecordingMonitor.levels = emptyList()
        RecordingMonitor.state = RecordingStatus(running = true)
        worker = Thread { capture(profile, external) }.also { it.start() }
        return START_NOT_STICKY
    }
    private fun notification(locale: String, paused: Pause? = null): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val end = PendingIntent.getService(this, 1, Intent(this, RecordingService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(when {
                paused != null -> tr(locale, "Recording paused", "ቅጂው ቆሟል")
                locale == "sid" -> tr(locale, "Recording", "በመቅዳት ላይ")
                else -> tr(locale, "Echo is recording", "Echo እየቀዳ ነው")
            })
            .setContentText(if (paused != null) pauseMessage(paused.key, locale)
                else if (locale == "am") "ድምጹ በዚህ ስልክ ላይ ይቆያል። ትምህርቱ ሲያበቃ «አቁመው ያስቀምጡ» የሚለውን ይንኩ።" else "Audio stays on this phone. Tap Stop when the lesson ends.")
            .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(null, tr(locale, "Stop and save", "አቁመው ያስቀምጡ"), end).build()).build()
    }
    private fun publish(value: RecordingStatus) {
        main.post { if (!value.running || !stop.get()) RecordingMonitor.state = value }
    }
    /** One AudioRecord + AAC encoder run. A lesson has several when a call or a disconnected microphone pauses it. */
    private class Segment(val device: AudioDeviceInfo) {
        // Both callers check RECORD_AUDIO just before constructing a Segment; lint cannot see that through an initializer.
        @SuppressLint("MissingPermission")
        val recorder = MicrophoneInput.open(device, 65_536)
        val silenced = AtomicBoolean(false)
        val encoder: MediaCodec
        private val callback = object : AudioManager.AudioRecordingCallback() {
            override fun onRecordingConfigChanged(configs: List<AudioRecordingConfiguration>) {
                if (configs.any { it.isClientSilenced }) silenced.set(true)
            }
        }
        var totalSamples = 0L
        var encodedSamples = 0L
        var committedSamples = 0L
        var inputIndex = -1
        var lastInput = SystemClock.elapsedRealtime()

        init {
            var codec: MediaCodec? = null
            try {
                recorder.registerAudioRecordingCallback({ it.run() }, callback)
                codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
                codec.configure(MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, CAPTURE_RATE, 1).apply {
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    setInteger(MediaFormat.KEY_BIT_RATE, 32_000)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 4096)
                }, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                codec.start()
                encoder = codec
            } catch (error: Exception) {
                runCatching { codec?.release() }
                runCatching { recorder.unregisterAudioRecordingCallback(callback) }
                runCatching { recorder.release() }
                throw error
            }
        }

        /** Starts the microphone and waits until the selected route delivers unsilenced audio. */
        fun begin(scratch: ShortArray, cancelled: () -> Boolean): Boolean {
            recorder.startRecording()
            if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) return false
            val ready = MicrophoneInput.awaitRoute(recorder, device.id, scratch, cancelled)
            lastInput = SystemClock.elapsedRealtime()
            return ready
        }

        fun close() {
            runCatching { recorder.unregisterAudioRecordingCallback(callback) }
            runCatching { recorder.release() }; runCatching { encoder.stop() }; runCatching { encoder.release() }
        }
    }

    private fun capture(profile: ClassProfile, external: Boolean) {
        val audio = getSystemService(AudioManager::class.java)
        var segment: Segment? = null
        var store: PilotStore? = null
        var lesson: LocalLesson? = null
        var captureStartElapsed: Long? = null
        var captureEndElapsed: Long? = null
        var reason = ""
        try {
            store = PilotRuntime.store(this)
            val storage = StatFs(filesDir.path)
            check(storage.availableBytes >= 32 * 1024 * 1024) { "Free at least 32 MB before recording." }
            val device = MicrophoneInput.device(audio, external)
                ?: error(if (external) "Connect a wired or USB microphone." else "Phone microphone unavailable.")
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                throw SecurityException("Microphone permission was revoked.")
            }
            segment = Segment(device)
            wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Echo:recording")
                .apply { acquire(2 * 60 * 60 * 1000L + 60_000) }
            val pcm = ShortArray(1024)
            check(segment.begin(pcm, stop::get)) {
                if (stop.get()) "Recording was stopped before audio was saved." else "Could not verify the selected microphone. Reconnect it and try again."
            }
            lesson = store.create(profile)
            Analytics.track("recording_started", mapOf("source" to if (external) "external" else "phone"))
            val start = SystemClock.elapsedRealtime()
            captureStartElapsed = start
            var chunkSamples = 0L
            var clipped = 0L
            var quiet = 0L
            var windowSamples = 0
            var windowQuiet = 0
            var windowClipped = 0
            var quietWindows = 0
            var clippedWindows = 0
            var healthyWindows = 0
            var warning: CaptureWarning? = null
            val chunk = ByteArrayOutputStream(128_000)
            val encoded = ByteArray(8192)
            val header = ByteArray(7)
            var frames = 0L
            var pendingGap = 0L
            var pausedMs = 0L
            var lastProgress = -1L
            var lastModeCheck = 0L
            val waveform = RecordingWaveform()
            val info = MediaCodec.BufferInfo()
            fun activeSeconds(now: Long) = (now - start - pausedMs) / 1000
            fun commit(current: Segment) {
                if (frames == 0L) return
                // AAC-LC has 1024 decoded samples/frame. Bound coverage by captured input.
                val coveredSamples = minOf(current.encodedSamples, current.totalSamples)
                val duration = (coveredSamples - current.committedSamples) * 1000 / CAPTURE_RATE
                if (duration > 0) {
                    store.append(lesson.id, chunk.toByteArray(), duration, chunkSamples, clipped, quiet,
                        commitElapsedMs = SystemClock.elapsedRealtime() - start,
                        savedSamples = coveredSamples - current.committedSamples, gapSamples = pendingGap)
                    current.committedSamples = coveredSamples
                    pendingGap = 0
                }
                chunk.reset(); frames = 0; chunkSamples = 0; clipped = 0; quiet = 0
            }
            fun drain(current: Segment, eos: Boolean = false): Boolean {
                val deadline = SystemClock.elapsedRealtime() + if (eos) 1500 else 20
                do {
                    val index = current.encoder.dequeueOutputBuffer(info, if (eos) 10_000 else 0)
                    if (index >= 0) {
                        if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                            val data = current.encoder.getOutputBuffer(index)!!
                            data.position(info.offset); data.limit(info.offset + info.size)
                            writeAdtsHeader(header, info.size)
                            data.get(encoded, 0, info.size)
                            chunk.write(header)
                            chunk.write(encoded, 0, info.size)
                            frames++
                            current.encodedSamples += 1024
                        }
                        val ended = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        current.encoder.releaseOutputBuffer(index, false)
                        if (ended) return true
                    } else if (!eos && index == MediaCodec.INFO_TRY_AGAIN_LATER) break
                } while (SystemClock.elapsedRealtime() < deadline)
                return false
            }
            /** Stops the microphone, flushes the encoder and saves everything captured so far. */
            fun finishSegment(current: Segment): Boolean {
                runCatching { current.recorder.stop() }
                var endInput = if (current.inputIndex >= 0) current.inputIndex else current.encoder.dequeueInputBuffer(10_000)
                val finalDeadline = SystemClock.elapsedRealtime() + 1500
                while (endInput < 0 && SystemClock.elapsedRealtime() < finalDeadline) {
                    drain(current)
                    endInput = current.encoder.dequeueInputBuffer(10_000)
                }
                val finished = if (endInput >= 0) {
                    current.encoder.queueInputBuffer(endInput, 0, 0,
                        current.totalSamples * 1_000_000 / CAPTURE_RATE, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    drain(current, true)
                } else false
                commit(current)
                return finished
            }
            // Some phones leave a call mode set by a background VoIP app. If it was already set when the lesson
            // started, rely on Android silencing the microphone instead of the mode, so recording isn't stuck paused.
            val modeAtStart = audio.mode
            fun callActive() = modeAtStart !in CALL_MODES && audio.mode in CALL_MODES
            /** Why recording must pause now, or null. Checked between reads so no interrupted audio is encoded. */
            fun interruption(current: Segment, now: Long): Pause? {
                if (now - lastModeCheck >= 250) {
                    lastModeCheck = now
                    if (callActive()) return Pause.CALL
                    if (current.recorder.activeRecordingConfiguration?.isClientSilenced == true) current.silenced.set(true)
                }
                if (current.silenced.get()) return Pause.BUSY
                if (current.recorder.routedDevice?.id != current.device.id) return Pause.MICROPHONE
                if (now - current.lastInput > 3000) return Pause.MICROPHONE
                return null
            }
            /** Waits until the call ends or the same kind of microphone is back, then opens a fresh segment. */
            fun resume(kind: Pause, pausedAt: Long): Segment? {
                publish(RecordingStatus(running = true, seconds = activeSeconds(pausedAt), lessonId = lesson.id,
                    paused = true, pauseReason = kind.key))
                notifyPaused(kind)
                while (!stop.get()) {
                    val now = SystemClock.elapsedRealtime()
                    if (now - pausedAt >= MAX_PAUSE_MS) {
                        reason = "Recording stayed paused for over 20 minutes. Audio before the pause is saved."
                        return null
                    }
                    if (now - start >= 2 * 60 * 60 * 1000L) { reason = "Two-hour recording limit reached."; return null }
                    val next = if (callActive()) null else MicrophoneInput.device(audio, external)
                    if (next != null && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                        val candidate = runCatching { Segment(next) }.getOrNull()
                        if (candidate != null) {
                            if (runCatching { candidate.begin(pcm, stop::get) }.getOrDefault(false) && !callActive()) {
                                val resumedAt = SystemClock.elapsedRealtime()
                                pausedMs += resumedAt - pausedAt
                                // The paused wall time becomes a gap in the lesson timeline, never saved audio.
                                pendingGap += (resumedAt - pausedAt) * CAPTURE_RATE / 1000
                                notifyRecording()
                                publish(RecordingStatus(running = true, seconds = activeSeconds(resumedAt), lessonId = lesson.id))
                                return candidate
                            }
                            candidate.close()
                        }
                    }
                    Thread.sleep(500)
                }
                return null
            }
            while (!stop.get()) {
                val current = segment ?: break
                val now = SystemClock.elapsedRealtime()
                val elapsed = now - start
                if (elapsed >= 2 * 60 * 60 * 1000L) { reason = "Two-hour recording limit reached."; break }
                if (elapsed / 1000 != lastProgress) {
                    storage.restat(filesDir.path)
                    if (storage.availableBytes < 8 * 1024 * 1024) { reason = "Storage is nearly full."; break }
                }
                val pause = interruption(current, now)
                if (pause != null) {
                    // Pre-save: everything recorded up to the interruption is committed before waiting.
                    finishSegment(current)
                    current.close()
                    segment = null
                    segment = resume(pause, SystemClock.elapsedRealtime())
                    lastProgress = -1
                    windowSamples = 0
                    windowQuiet = 0
                    windowClipped = 0
                    quietWindows = 0
                    clippedWindows = 0
                    healthyWindows = 0
                    warning = null
                    continue
                }
                if (current.inputIndex < 0) current.inputIndex = current.encoder.dequeueInputBuffer(10_000)
                if (current.inputIndex >= 0) {
                    val count = current.recorder.read(pcm, 0, pcm.size, AudioRecord.READ_NON_BLOCKING)
                    if (count < 0) {
                        current.lastInput = 0 // A dead or unplugged input pauses on the next pass.
                        continue
                    }
                    if (count > 0) {
                        val input = current.encoder.getInputBuffer(current.inputIndex)!!
                        input.clear()
                        input.order(ByteOrder.LITTLE_ENDIAN)
                        val previousWindows = waveform.completedWindows
                        for (i in 0 until count) {
                            val amplitude = abs(pcm[i].toInt())
                            input.putShort(pcm[i])
                            if (amplitude >= 32700) {
                                clipped++
                                windowClipped++
                            }
                            if (amplitude < 32) {
                                quiet++
                                windowQuiet++
                            }
                            if (++windowSamples == CAPTURE_RATE) {
                                val isQuiet = windowQuiet >= CAPTURE_RATE * 99 / 100
                                val isClipped = windowClipped >= CAPTURE_RATE / 100
                                quietWindows = if (isQuiet) quietWindows + 1 else 0
                                clippedWindows = if (isClipped) clippedWindows + 1 else 0
                                healthyWindows = if (isQuiet || isClipped) 0 else healthyWindows + 1
                                warning = when {
                                    clippedWindows >= 3 -> CaptureWarning.CLIPPING
                                    quietWindows >= 8 -> CaptureWarning.QUIET
                                    healthyWindows >= 3 -> null
                                    else -> warning
                                }
                                windowSamples = 0
                                windowQuiet = 0
                                windowClipped = 0
                            }
                            waveform.addSample(pcm[i])
                        }
                        current.encoder.queueInputBuffer(current.inputIndex, 0, count * 2,
                            current.totalSamples * 1_000_000 / CAPTURE_RATE, 0)
                        current.inputIndex = -1
                        current.totalSamples += count
                        chunkSamples += count
                        current.lastInput = SystemClock.elapsedRealtime()
                        if (waveform.completedWindows != previousWindows) {
                            val levels = waveform.levels()
                            main.post { if (!stop.get()) RecordingMonitor.levels = levels }
                        }
                    } else {
                        Thread.sleep(10)
                    }
                }
                drain(current)
                check(chunk.size() <= 256_000 && current.totalSamples - current.encodedSamples <= CAPTURE_RATE * 3L) {
                    "Audio encoder could not keep up. Completed excerpts are saved."
                }
                if (chunkSamples >= CAPTURE_RATE * 30L) commit(current)
                val seconds = activeSeconds(now)
                if (elapsed / 1000 != lastProgress) {
                    lastProgress = elapsed / 1000
                    publish(RecordingStatus(running = true, seconds = seconds, lessonId = lesson.id, warning = warning))
                }
            }
            captureEndElapsed = SystemClock.elapsedRealtime()
            segment?.let { current ->
                if (!finishSegment(current) && reason.isEmpty()) reason = "Some ending audio could not be saved."
            }
        } catch (error: Exception) {
            if (captureEndElapsed == null) captureEndElapsed = SystemClock.elapsedRealtime()
            reason = when (error) {
                is SecurityException -> "Microphone permission or private storage access was revoked."
                else -> error.message?.take(180) ?: "Recording stopped unexpectedly."
            }
        } finally {
            segment?.close()
            if (wake?.isHeld == true) wake?.release()
            lesson?.let { row ->
                val attempted = captureStartElapsed?.let { (captureEndElapsed ?: SystemClock.elapsedRealtime()) - it }
                runCatching { requireNotNull(store).finish(row.id, reason, attempted) }
                    .onSuccess {
                        reason = it.reason
                        if (it.review != null) runCatching { LessonAnalysis.schedule(this) }
                    }
                    .onFailure { reason = "Could not finalize the lesson. Completed chunks will be recovered on restart." }
            }
            runCatching { store?.auditEvent("capture", "record_attempt", if (reason.isEmpty()) "saved" else "interrupted") }
            main.post {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                RecordingMonitor.levels = emptyList()
                RecordingMonitor.state = RecordingStatus(
                    message = reason.ifEmpty { "Lesson saved on this phone." }, lessonId = lesson?.id,
                    failed = reason.isNotEmpty(),
                )
            }
        }
    }
    private fun notifyPaused(kind: Pause) {
        runCatching { getSystemService(NotificationManager::class.java).notify(3100, notification(locale, kind)) }
    }
    private fun notifyRecording() {
        runCatching { getSystemService(NotificationManager::class.java).notify(3100, notification(locale)) }
    }
    override fun onDestroy() { stop.set(true); super.onDestroy() }
    companion object {
        const val START = "org.ethioware.echo.RECORD"
        const val STOP = "org.ethioware.echo.STOP"
        private const val CHANNEL = "echo-recording"
        private const val MAX_PAUSE_MS = 20 * 60 * 1000L
        // Ringing, cellular and VoIP calls (including screening/redirect modes added in API 30/33).
        private val CALL_MODES = setOf(AudioManager.MODE_RINGTONE, AudioManager.MODE_IN_CALL,
            AudioManager.MODE_IN_COMMUNICATION, 4, 5, 6)
        private fun writeAdtsHeader(header: ByteArray, payload: Int) {
            val size = payload + 7
            require(size < 8192)
            // AAC-LC, 16 kHz sampling-frequency index 8, mono, no CRC.
            header[0] = 0xff.toByte()
            header[1] = 0xf1.toByte()
            header[2] = ((1 shl 6) or (8 shl 2)).toByte()
            header[3] = ((1 shl 6) or (size shr 11)).toByte()
            header[4] = (size shr 3).toByte()
            header[5] = ((size shl 5) or 0x1f).toByte()
            header[6] = 0xfc.toByte()
        }
    }
}
