package org.ethioware.echo.pilot

import android.app.Application
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.media.MediaDataSource
import android.media.MediaPlayer
import android.Manifest
import android.content.pm.PackageManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioRecord
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import org.ethioware.echo.BuildConfig
import org.json.JSONArray
import org.json.JSONObject
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.Executors

internal enum class PackRefresh { READY, CHECKING, FAILED }
internal enum class ResearchState { OFF, ACTIVE, WITHDRAWING, WITHDRAWN, SUPPORT }
internal data class ResearchStatus(
    val state: ResearchState = ResearchState.OFF,
    val queued: Int = 0,
    val accepted: Int = 0,
    val rejected: Int = 0,
)

class PilotViewModel(application: Application) : AndroidViewModel(application) {
    private val io = Executors.newSingleThreadExecutor()
    private val contentIo = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val app get() = getApplication<Application>()
    private val store get() = PilotRuntime.store(app)
    private val audioManager = application.getSystemService(AudioManager::class.java)
    private var selectedInputId: Int? = null
    private val audioDevices = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<AudioDeviceInfo>) = updateMicrophones()
        override fun onAudioDevicesRemoved(removedDevices: Array<AudioDeviceInfo>) = updateMicrophones()
    }
    private var player: MediaPlayer? = null
    private var audioSource: MemoryAudio? = null
    private var playRequest = 0
    private var pending = 0
    private var contentCheckAt = -60_000L
    internal var researchStatus by mutableStateOf(ResearchStatus()); private set
    var researchSchema by mutableIntStateOf(1); private set
    var researchStudy by mutableStateOf("primary"); private set
    var schoolSummary by mutableStateOf(false); private set
    var researchActive by mutableStateOf(false); private set
    val researchOrigin get() = BuildConfig.RESEARCH_ORIGIN
    var playing by mutableStateOf<String?>(null); private set
    var loaded by mutableStateOf(false); private set
    var busy by mutableStateOf(false); private set
    var error by mutableStateOf<String?>(null); private set
    var profiles by mutableStateOf<List<ClassProfile>>(emptyList()); private set
    var selectedId by mutableStateOf(""); private set
    var locale by mutableStateOf("en"); private set
    var externalMic by mutableStateOf(true); private set
    var reminders by mutableStateOf(false); private set
    var reminderDay by mutableStateOf("SUNDAY"); private set
    var reminderMinute by mutableIntStateOf(18 * 60); private set
    var externalConnected by mutableStateOf(false); private set
    var micCheck by mutableStateOf(MicCheckResult()); private set
    internal var packRefresh by mutableStateOf(PackRefresh.READY); private set
    internal var practicePack by mutableStateOf<PracticePack?>(null); private set
    internal var estimates by mutableStateOf<Map<String, LanguageEstimate>>(emptyMap()); private set
    internal var soundEstimates by mutableStateOf<Map<String, SoundEstimate>>(emptyMap()); private set
    var lessons by mutableStateOf<List<LocalLesson>>(emptyList()); private set
    internal var combinedRecordings by mutableStateOf<List<CombinedRecording>>(emptyList()); private set
    var week by mutableStateOf(monday(LocalDate.now())); private set
    var reflection by mutableStateOf(JSONObject()); private set
    var previousReflection by mutableStateOf(JSONObject()); private set
    var tab by mutableIntStateOf(0)
    var pinSet by mutableStateOf(false); private set
    var locked by mutableStateOf(true); private set
    var pinError by mutableStateOf<String?>(null); private set
    var lockedUntil by mutableStateOf(0L); private set
    private var backgroundAt = 0L
    /** null until the teacher has answered the one-time analytics question. */
    var analyticsConsent by mutableStateOf<Boolean?>(null); private set
    var namePrompt by mutableStateOf<String?>(null)
    var playPositionMs by mutableStateOf(0L); private set
    var playDurationMs by mutableStateOf(0L); private set
    private var playTimeline: AudioTimeline? = null
    private var playSegments: List<() -> ByteArray> = emptyList()
    private var segmentStartMs = 0L
    private fun latestReviewWeek(today: LocalDate): LocalDate =
        if (today.dayOfWeek == DayOfWeek.SUNDAY) monday(today) else monday(today).minusWeeks(1)

    val profile get() = profiles.firstOrNull { it.id == selectedId } ?: profiles.firstOrNull()
    val weekly get() = profile?.let { weeklyLessons(lessons, it.id, week, ZoneId.systemDefault()) }.orEmpty()
    val chosen get() = profile?.let { current -> Coaching.available(current).firstOrNull { card ->
        card.id == reflection.optString("chosen") &&
            card.version == reflection.optString("chosenCardVersion", card.version)
    } }
    val suggested get() = profile?.let(Coaching::forGoal) ?: Coaching.cards.first()
    val report get() = profile?.let { ReflectionComposer.compose(it, weekly, reflection, chosen ?: suggested, locale) }
    val canSubmitResearch get() = profile?.let { current ->
        val expectedStudy = if (current.cohort == "early_grade") "primary" else "secondary"
        val reviewEntered = reflection.optString("chosen").isNotBlank() ||
            reflection.has("rating") || reflection.has("tried")
        researchActive && researchStudy == expectedStudy &&
            (researchSchema == 3 && (weekly.isNotEmpty() || reflection.has("weeklyRating")) ||
                researchSchema == 2 && (weekly.isNotEmpty() || reviewEntered) ||
                researchSchema == 1 && current.cohort == "early_grade" && weekly.isNotEmpty())
    } ?: false

    init {
        audioManager.registerAudioDeviceCallback(audioDevices, main)
        refresh()
        PilotRuntime.scheduleExpiry(app)
        ResearchTransfer.schedule(app)
        LessonAnalysis.schedule(app)
        refreshPracticePack()
    }

    fun refreshPracticePack(force: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        if (packRefresh == PackRefresh.CHECKING || (!force && now - contentCheckAt < 60_000)) return
        packRefresh = PackRefresh.CHECKING
        contentCheckAt = now
        contentIo.execute {
            val library = PracticeLibrary(app, store)
            val local = runCatching { library.load() }.getOrNull()
            main.post { practicePack = local }
            val result = runCatching { library.sync() }
            main.post {
                result.onSuccess { practicePack = it }
                packRefresh = if (result.isSuccess) PackRefresh.READY else PackRefresh.FAILED
            }
        }
    }

    private fun usability(name: String, properties: Map<String, String> = emptyMap()) {
        store.usabilityEvent(name, properties)
        if (name != "record_attempt_result") Analytics.track(name, properties)
    }
    private fun task(action: () -> Unit) {
        pending++; busy = true; error = null
        io.execute {
            try { action() }
            catch (_: Exception) { main.post { error = "Could not access private data. Nothing was reset. Retry or check phone storage." } }
            finally { main.post { pending--; busy = pending > 0 } }
        }
    }
    fun refresh() = task {
        if (BuildConfig.PILOT_ENVIRONMENT == "synthetic") store.patchSettings(JSONObject().put("syntheticAnalytics", true))
        val saved = store.settings()
        val rows = store.lessons()
        val combined = store.combinedRecordings(rows)
        val prediction = rows.mapNotNull { row -> runCatching { store.languageEstimate(row) }.getOrNull()?.let { row.id to it } }.toMap()
        val sounds = rows.mapNotNull { row -> runCatching { store.soundEstimate(row) }.getOrNull()?.let { row.id to it } }.toMap()
        val classes = saved.optJSONArray("classes") ?: JSONArray()
        val parsed = (0 until classes.length()).map { ClassProfile.parse(classes.getJSONObject(it)) }
        val selected = saved.optString("selected", parsed.firstOrNull()?.id ?: "")
        val today = LocalDate.now()
        val dueWeek = latestReviewWeek(today)
        parsed.filter { it.grade in 1..4 }.forEach { store.prepareWeeklyReflection(it.id, dueWeek) }
        val targetWeek = week
        val review = if (selected.isNotEmpty()) store.reflection(selected, targetWeek) else JSONObject()
        val previous = if (selected.isNotEmpty()) store.reflection(selected, targetWeek.minusWeeks(1)) else JSONObject()
        main.post {
            if (playing != null && rows.none { it.id == playing } && combined.none { it.id == playing }) stopPlayback()
            profiles = parsed; selectedId = selected; locale = appLanguage(saved.optString("locale", "en"))
            externalMic = saved.optBoolean("external", true); lessons = rows; estimates = prediction
            soundEstimates = sounds
            combinedRecordings = combined
            reminders = saved.optBoolean("reminders", false)
            reminderDay = saved.optString("reminderDay", "SUNDAY")
            reminderMinute = saved.optInt("reminderMinute", 18 * 60).coerceIn(17 * 60, 23 * 60 + 59)
            updateMicrophones()
            reflection = review; previousReflection = previous
            pinSet = saved.optJSONObject("pin") != null
            if (!loaded) locked = pinSet
            lockedUntil = saved.optLong("pinLockUntil", 0)
            analyticsConsent = if (saved.has("analyticsConsent")) saved.optBoolean("analyticsConsent") else null
            val current = parsed.firstOrNull { it.id == selected } ?: parsed.firstOrNull()
            Analytics.start(app, analyticsConsent == true, current?.grade, current?.subject, locale)
            loaded = true
            refreshResearchStatus()

        }
    }
    private fun persistSettings() {
        val value = JSONObject().put("classes", JSONArray(profiles.map { it.json() }))
            .put("selected", selectedId).put("locale", locale).put("external", externalMic).put("reminders", reminders)
            .put("reminderDay", reminderDay).put("reminderMinute", reminderMinute)
        task { store.patchSettings(value) }
    }
    fun saveProfile(value: ClassProfile) {
        require(value.valid())
        val updated = profiles.filterNot { it.id == value.id } + value
        val target = week
        val language = locale
        task {
            store.patchSettings(JSONObject().put("classes", JSONArray(updated.map { it.json() })).put("selected", value.id))
            val review = store.reflection(value.id, target)
            val previous = store.reflection(value.id, target.minusWeeks(1))
            main.post {
                profiles = updated
                selectedId = value.id
                reflection = review
                previousReflection = previous
            }
            store.auditEvent("ui", "setup_completed", "saved")
            usability("setup_completed", mapOf("language" to language, "environment" to BuildConfig.PILOT_ENVIRONMENT))
        }
    }
    fun selectClass(id: String) { selectedId = id; persistSettings(); loadReflection() }
    fun selectLanguage(language: String) {
        require(language in APP_LANGUAGES)
        if (language == locale) return
        locale = language
        task { store.patchSettings(JSONObject().put("locale", language)) }
    }
    fun selectMic(external: Boolean) {
        if (externalMic == external || busy || RecordingMonitor.state.running) return
        externalMic = external
        micCheck = MicCheckResult()
        updateMicrophones()
        persistSettings()
    }
    fun updateReminders(enabled: Boolean) { reminders = enabled; persistSettings() }
    fun updateReminderTime(day: String, minute: Int) {
        require(day in setOf("SATURDAY", "SUNDAY") && minute in (17 * 60)..(23 * 60 + 59))
        reminderDay = day; reminderMinute = minute; persistSettings()
    }
    private fun updateMicrophones() {
        val external = MicrophoneInput.device(audioManager, external = true)
        externalConnected = external != null
        val selected = if (externalMic) external else MicrophoneInput.device(audioManager, external = false)
        if (selectedInputId != selected?.id) micCheck = MicCheckResult()
        selectedInputId = selected?.id
    }

    fun checkMic() {
        if (RecordingMonitor.state.running || busy) return
        stopPlayback()
        val external = externalMic
        val device = MicrophoneInput.device(audioManager, external)
        micCheck = MicCheckResult("checking")
        task {
            val result = if (device == null) MicCheckResult("disconnected") else runMicCheck(device)
            store.auditEvent("capture", "mic_check", result.state)
            usability("mic_check_result", mapOf("result" to result.state, "source" to if (external) "external" else "phone", "environment" to BuildConfig.PILOT_ENVIRONMENT))
            main.post {
                updateMicrophones()
                if (externalMic == external && selectedInputId == device?.id) micCheck = result
            }
        }
    }
    private fun runMicCheck(device: AudioDeviceInfo): MicCheckResult {
        if (app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            return MicCheckResult("permission")
        var recorder: AudioRecord? = null
        return try {
            recorder = MicrophoneInput.open(device, 16_384)
            recorder.startRecording()
            val samples = ShortArray(1024)
            if (!MicrophoneInput.awaitRoute(recorder, device.id, samples) { Thread.currentThread().isInterrupted }) {
                return MicCheckResult("route_failed")
            }
            val deadline = SystemClock.elapsedRealtime() + 1200
            var peak = 0
            var total = 0
            while (total < CAPTURE_RATE && SystemClock.elapsedRealtime() < deadline) {
                val count = recorder.read(samples, 0, samples.size, AudioRecord.READ_NON_BLOCKING)
                if (count < 0) return MicCheckResult("no_input")
                if (recorder.routedDevice?.id != device.id || recorder.activeRecordingConfiguration?.isClientSilenced == true) {
                    return MicCheckResult("route_failed")
                }
                total += count
                for (index in 0 until count) peak = maxOf(peak, kotlin.math.abs(samples[index].toInt()))
                if (count == 0) Thread.sleep(20)
            }
            when {
                total == 0 -> MicCheckResult("no_input")
                peak < 64 -> MicCheckResult("no_signal")
                else -> MicCheckResult("ready")
            }
        } catch (_: SecurityException) { MicCheckResult("permission") }
        catch (_: Exception) { MicCheckResult("failed") }
        finally { runCatching { recorder?.stop() }; recorder?.release() }
    }
    fun openWeeklyReflection() {
        if ((profile?.grade ?: 0) in 1..4) {
            val target = latestReviewWeek(LocalDate.now())
            if (week != target) {
                week = target
                reflection = JSONObject()
                previousReflection = JSONObject()
                loadReflection()
            }
        }
    }

    fun moveWeek(delta: Long) {
        val next = week.plusWeeks(delta)
        if (next > monday(LocalDate.now()) || next < monday(LocalDate.now().minusDays(30))) return
        week = next; loadReflection()
    }
    private fun loadReflection() {
        val id = profile?.id ?: return
        val target = week
        task {
            val value = store.reflection(id, target)
            val previous = store.reflection(id, target.minusWeeks(1))
            main.post { if (profile?.id == id && week == target) { reflection = value; previousReflection = previous } }
        }
    }
    fun updateReflection(key: String, value: Any) {
        require(key in setOf("chosen", "tried", "rating", "weeklyRating"))
        val id = profile?.id ?: return
        val target = week
        val changed = JSONObject(reflection.toString()).put(key, value)
        if (key == "chosen") {
            val card = profile?.let { current -> Coaching.available(current).firstOrNull { it.id == value } }
            require(value == "" || card != null)
            if (card == null) changed.remove("chosenCardVersion")
            else changed.put("chosenCardVersion", card.version).put("contentVersion", Coaching.VERSION)
        }
        reflection = changed
        task {
            store.saveReflection(id, target, changed)
            if (key == "weeklyRating") Analytics.track("weekly_rated")
            if (key == "chosen") usability("practice_chosen", mapOf("result" to if (value == "") "removed" else "chosen", "language" to locale, "environment" to BuildConfig.PILOT_ENVIRONMENT))
        }
    }
    internal fun pinWeeklyPractice(card: PublishedPractice, pack: PracticePack, language: String) {
        val current = profile ?: return
        val classId = current.id
        val target = week
        task {
            val value = store.reflection(classId, target)
            val prior = value.optJSONObject("pilotPractice")?.let(LessonSuggestion::parse)
            val priorActive = pack.cards.any { it.id == prior?.cardId && it.revision == prior.revision }
            if (prior == null || !priorActive && !value.has("weeklyRating")) {
                value.put("pilotPractice", LessonSuggestion(card.id, card.revision, pack.version,
                    language, current.goal, null).json())
                store.saveReflection(classId, target, value)
            }
            main.post { if (profile?.id == classId && week == target) reflection = value }
        }
    }

    fun saveReflectionNotes(participation: String, explanation: String, nextWeek: String) {
        val id = profile?.id ?: return
        val target = week
        val notes = JSONObject().put("participation", participation.take(500))
            .put("explanation", explanation.take(500)).put("next_week", nextWeek.take(500))
        task {
            val updated = store.reflection(id, target)
            if (participation.isBlank() && explanation.isBlank() && nextWeek.isBlank()) {
                if (updated.remove("notes") == null) return@task
            } else {
                updated.put("notes", notes)
            }
            store.saveReflection(id, target, updated)
            main.post { if (profile?.id == id && week == target) reflection = updated }
        }
    }
    private fun updateLessonReview(action: () -> Unit) = task {
        action()
        val rows = store.lessons()
        main.post { lessons = rows }
    }
    fun confirmLanguage(id: String, language: String) = updateLessonReview {
        store.confirmLessonLanguage(id, language)
        Analytics.track("language_confirmed")
    }

    fun suggestLesson(id: String, goal: String, language: String) {
        val pack = practicePack
        updateLessonReview { store.suggestLesson(id, goal, language, pack) }
    }

    fun rateLesson(id: String, expected: LessonSuggestion, relevance: String, reason: String) {
        updateLessonReview {
            store.rateLesson(id, expected, relevance, reason)
            Analytics.track("lesson_rated")
        }
    }

    fun correct(row: LocalLesson, context: String, note: String, excluded: Boolean) = task {
        store.correct(row.id, context, note, excluded)
        if (ResearchQueue(store).needsDelivery()) ResearchTransfer.schedule(app, soon = true)
        val rows = store.lessons(); main.post { lessons = rows; refreshResearchStatus() }
    }
    fun delete(row: LocalLesson) {
        stopPlayback()
        task {
            store.deleteLesson(row.id)
            if (ResearchQueue(store).needsDelivery()) ResearchTransfer.schedule(app, soon = true)
            val rows = store.lessons()
            val combined = store.combinedRecordings(rows)
            main.post { lessons = rows; combinedRecordings = combined; refreshResearchStatus() }
        }
    }
    internal fun combineRecordings(ids: List<String>, open: (String) -> Unit) = task {
        val recording = store.combineRecordings(ids)
        val combined = store.combinedRecordings(store.lessons())
        main.post {
            combinedRecordings = combined
            if (tab == 2 && selectedId == recording.classId) open(recording.id)
        }
    }
    internal fun removeCombinedRecording(recording: CombinedRecording) {
        if (playing == recording.id) stopPlayback()
        task {
            store.removeCombinedRecording(recording.id)
            main.post { combinedRecordings = combinedRecordings.filterNot { it.id == recording.id } }
        }
    }
    fun clearCollectedData() {
        stopPlayback()
        task {
            store.clearCollectedData()
            if (ResearchQueue(store).needsDelivery()) ResearchTransfer.schedule(app, soon = true)
            main.post {
                lessons = emptyList(); combinedRecordings = emptyList()
                reflection = JSONObject(); previousReflection = JSONObject(); refreshResearchStatus()
            }
        }
    }
    fun createPin(pin: String) {
        if (!PinLock.valid(pin)) return
        task {
            store.savePin(pin)
            main.post { pinSet = true; locked = false; pinError = null }
            Analytics.track("pin_created")
        }
    }
    fun unlock(pin: String) {
        if (busy) return
        task {
            val settings = store.settings()
            val now = store.now()
            if (now < settings.optLong("pinLockUntil", 0)) return@task
            if (PinLock.matches(settings.optJSONObject("pin"), pin)) {
                store.patchSettings(org.json.JSONObject().put("pinFailures", 0).put("pinLockUntil", 0))
                main.post { locked = false; pinError = null; lockedUntil = 0 }
                Analytics.track("app_unlocked", mapOf("result" to "ok"))
            } else {
                val failures = settings.optInt("pinFailures", 0) + 1
                val until = now + PinLock.lockoutMs(failures)
                store.patchSettings(org.json.JSONObject().put("pinFailures", failures).put("pinLockUntil", until))
                main.post { pinError = "wrong"; lockedUntil = until }
                Analytics.track("app_unlocked", mapOf("result" to "wrong_pin"))
            }
        }
    }
    /** Forgotten PIN: the only way back in is to erase the recordings and reflections it protects. */
    fun resetPinAndData() {
        stopPlayback()
        task {
            store.clearCollectedData()
            if (ResearchQueue(store).needsDelivery()) ResearchTransfer.schedule(app, soon = true)
            store.clearPin()
            main.post {
                lessons = emptyList(); combinedRecordings = emptyList()
                reflection = JSONObject(); previousReflection = JSONObject()
                pinSet = false; locked = false; pinError = null; lockedUntil = 0
            }
            Analytics.track("pin_reset")
        }
    }
    fun changePin(current: String, next: String, done: (Boolean) -> Unit) = task {
        val ok = PinLock.valid(next) && PinLock.matches(store.pinRecord(), current)
        if (ok) store.savePin(next)
        main.post { done(ok) }
    }
    /** Lock again when Echo has been in the background for a minute (recording continues). */
    fun onBackground() { backgroundAt = SystemClock.elapsedRealtime() }
    fun onForeground() {
        if (pinSet && backgroundAt > 0 && SystemClock.elapsedRealtime() - backgroundAt >= 60_000) locked = true
        backgroundAt = 0
    }
    fun setAnalytics(granted: Boolean) {
        analyticsConsent = granted
        if (!granted) Analytics.optOut()
        task {
            store.patchSettings(JSONObject().put("analyticsConsent", granted))
            if (granted) main.post {
                if (analyticsConsent == true) {
                    Analytics.start(app, true, profile?.grade, profile?.subject, locale)
                    Analytics.track("analytics_consent", mapOf("result" to "granted"))
                }
            }
        }
    }
    fun renameLesson(id: String, title: String) = task {
        store.renameLesson(id, title)
        val rows = store.lessons()
        main.post { lessons = rows }
        Analytics.track("recording_renamed", mapOf("kind" to if (cleanTitle(title).isEmpty()) "default" else "custom"))
    }
    internal fun renameCombined(id: String, title: String) = task {
        store.renameCombined(id, title)
        val combined = store.combinedRecordings(store.lessons())
        main.post { combinedRecordings = combined }
        Analytics.track("recording_renamed", mapOf("kind" to "combined"))
    }
    private var lastSaved: String? = null
    fun recordingSaved(id: String, seconds: Long) {
        if (id == lastSaved) return
        lastSaved = id
        namePrompt = id
        Analytics.track("recording_saved", mapOf("duration_bucket" to Analytics.durationBucket(seconds)))
    }

    fun record() {
        if (!loaded || busy || RecordingMonitor.state.running) return
        stopPlayback()
        val selected = profile ?: return
        try {
            task { usability("record_attempt_result", mapOf("result" to "started", "source" to if (externalMic) "external" else "phone", "environment" to BuildConfig.PILOT_ENVIRONMENT)) }
            app.startForegroundService(Intent(app, RecordingService::class.java).setAction(RecordingService.START)
                .putExtra("profile", selected.json().toString()).putExtra("external", externalMic).putExtra("locale", locale))
            RecordingMonitor.state = RecordingStatus(running = true)
        } catch (_: Exception) { error = "Android could not start recording. Keep Echo open, check microphone permission, and try again." }
    }
    fun stop() { Analytics.track("recording_stopped"); app.startService(Intent(app, RecordingService::class.java).setAction(RecordingService.STOP)) }
    /** Plays the whole lesson as one timeline from [startMs]; seeking can jump to any point. */
    fun play(row: LocalLesson, startMs: Long = 0) {
        val segments = List(row.chunks) { index -> { store.audio(row.id, index) } }
        playTimeline(row.id, AudioTimeline.of(row), segments, startMs)
    }

    internal fun playCombined(recording: CombinedRecording, startMs: Long = 0) {
        val segments = recording.sources.flatMap { row ->
            List(row.chunks) { index -> { store.combinedAudio(recording.id, row.id, index) } }
        }
        val timeline = AudioTimeline(recording.sources.flatMap { AudioTimeline.of(it).segmentMs })
        playTimeline(recording.id, timeline, segments, startMs)
    }

    /** Move the play head. While playing, playback continues from the new point. */
    fun seekTo(id: String, positionMs: Long) {
        val timeline = playTimeline ?: return
        val target = positionMs.coerceIn(0, maxOf(0, timeline.totalMs - 1))
        Analytics.track("playback_seeked")
        if (playing == id) playTimeline(id, timeline, playSegments, target, tracked = false)
        else playPositionMs = target
    }

    /** Prepare the timeline for a recording that is shown but not playing, so the slider has a length. */
    internal fun showTimeline(id: String, timeline: AudioTimeline) {
        if (playing == id) return
        if (playTimeline?.segmentMs != timeline.segmentMs || playDurationMs != timeline.totalMs) {
            playTimeline = timeline; playDurationMs = timeline.totalMs; playPositionMs = 0
        }
    }

    private val ticker = object : Runnable {
        override fun run() {
            val current = player ?: return
            runCatching { if (current.isPlaying) playPositionMs = segmentStartMs + current.currentPosition }
            main.postDelayed(this, 250)
        }
    }

    private fun playTimeline(id: String, timeline: AudioTimeline, segments: List<() -> ByteArray>, startMs: Long, tracked: Boolean = true) {
        if (RecordingMonitor.state.running || segments.isEmpty()) return
        stopPlayback()
        if (tracked) Analytics.track("playback_started")
        playTimeline = timeline; playSegments = segments; playDurationMs = timeline.totalMs
        val (firstIndex, firstOffset) = timeline.locate(startMs)
        playPositionMs = timeline.startOf(firstIndex) + firstOffset
        val request = playRequest
        playing = id
        fun fail() {
            if (request != playRequest) return
            stopPlayback()
            error = "Audio playback is unavailable."
        }
        fun open(index: Int, offset: Long) {
            if (request != playRequest) return
            releaseAudio()
            if (index !in segments.indices || RecordingMonitor.state.running) {
                stopPlayback(); playPositionMs = 0
                return
            }
            val load = segments[index]
            task {
                val bytes = runCatching(load).getOrElse { main.post { fail() }; return@task }
                main.post {
                    if (request != playRequest || RecordingMonitor.state.running) bytes.fill(0)
                    else try {
                        val source = MemoryAudio(bytes)
                        audioSource = source
                        val current = MediaPlayer()
                        player = current
                        segmentStartMs = timeline.startOf(index)
                        current.setDataSource(source)
                        current.setOnPreparedListener { prepared ->
                            if (prepared !== player) return@setOnPreparedListener
                            runCatching {
                                if (offset > 0) prepared.seekTo(offset.toInt())
                                prepared.start()
                                main.removeCallbacks(ticker); main.post(ticker)
                            }.onFailure { fail() }
                        }
                        current.setOnCompletionListener { completed -> if (completed === player) open(index + 1, 0) }
                        current.setOnErrorListener { failed, _, _ -> if (failed === player) fail(); true }
                        current.prepareAsync()
                    } catch (_: Exception) {
                        bytes.fill(0)
                        fail()
                    }
                }
            }
        }
        open(firstIndex, firstOffset)
    }
    fun stopPlayback() {
        playRequest++
        main.removeCallbacks(ticker)
        releaseAudio()
        playing = null
    }
    private fun releaseAudio() {
        player?.release(); player = null
        audioSource?.close(); audioSource = null
    }
    internal fun refreshResearchStatus() = task {
        val queue = ResearchQueue(store)
        val config = queue.config()
        val entries = queue.pending().mapNotNull(store::researchRead)
        val queued = entries.count { !it.optBoolean("sent",false) }
        val sent = entries.count { it.optBoolean("sent",false) && !it.optBoolean("rejected",false) }
        val rejected = entries.count { it.optBoolean("rejected",false) }
        val state = when {
            config.optBoolean("action_required") -> ResearchState.SUPPORT
            config.optBoolean("withdrawn") -> ResearchState.WITHDRAWN
            config.optBoolean("withdrawal") -> ResearchState.WITHDRAWING
            config.optBoolean("enabled") && store.now() < config.optLong("expires") -> ResearchState.ACTIVE
            else -> ResearchState.OFF
        }
        main.post {
            researchStatus = ResearchStatus(state, queued, sent, rejected)
            researchSchema = config.optInt("schema_version",1)
            researchStudy = config.optString("study","primary")
            researchActive = config.optBoolean("enabled",false) && store.now() < config.optLong("expires")
            schoolSummary = researchActive && config.optBoolean("school_summary", false)
        }
    }
    fun enrollResearch(code: String) = task {
        check(!RecordingMonitor.state.running)
        ResearchQueue(store).enroll(researchOrigin, code.trim(), ResearchTransfer.transport())
        ResearchTransfer.schedule(app)
        main.post { refreshResearchStatus() }
    }
    fun submitResearchReview() {
        val rows = weekly.toList(); val review = JSONObject(reflection.toString())
        val selectedProfile = profile ?: return
        val targetWeek = week
        val key = "${selectedProfile.id}.$targetWeek"
        task {
            val queue = ResearchQueue(store)
            val config = queue.config()
            val study = if (selectedProfile.cohort == "early_grade") "primary" else "secondary"
            check(config.optString("study","primary") == study)
            val payload = when (config.optInt("schema_version", 1)) {
                3 -> ResearchProjection.buildV3(selectedProfile, rows, review, targetWeek)
                2 -> ResearchProjection.buildV2(selectedProfile, rows, review)
                else -> ResearchProjection.build(rows, review)
            }
            queue.enqueue(key, payload)
            ResearchTransfer.schedule(app, soon = true)
            main.post { refreshResearchStatus() }
        }
    }
    fun withdrawResearch() = task {
        store.withdrawResearch()
        ResearchTransfer.schedule(app, soon = true)
        main.post { refreshResearchStatus() }
    }
    fun syncResearch() = task {
        check(!RecordingMonitor.state.running)
        ResearchTransfer.schedule(app, soon = true)
    }
    fun recordUsability(name: String) = task { usability(name, mapOf("language" to locale, "environment" to BuildConfig.PILOT_ENVIRONMENT)) }
    override fun onCleared() {
        contentIo.shutdownNow()
        audioManager.unregisterAudioDeviceCallback(audioDevices)
        stopPlayback()
        io.shutdown()
        super.onCleared()
    }
}

data class MicCheckResult(val state: String = "idle")

/** Only one short decrypted excerpt in RAM. No temporary plaintext audio file. */
internal class MemoryAudio(private val bytes: ByteArray) : MediaDataSource() {
    override fun getSize() = bytes.size.toLong()
    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (position < 0 || position >= bytes.size) return -1
        val count = minOf(size, bytes.size - position.toInt())
        bytes.copyInto(buffer, offset, position.toInt(), position.toInt() + count)
        return count
    }
    override fun close() { bytes.fill(0) }
}
