package org.ethioware.echo.pilot

import org.json.JSONObject

/*
 * Pure accounting for the on-device lesson analysis (no Android types, JVM-testable).
 * Every decoded sample lands in exactly one bucket: a rejected-input bucket (never shown to a model)
 * or one sound bucket. Rejected input is never mixed with the model's own "indeterminate" answer.
 */

/** Bump when thresholds, pooling or the saved result format change: saved results are then recomputed. */
internal const val ANALYSIS_RULES = "december-audio-v2"

/** A model guess below this softmax score is not used (the window counts as "abstained"). */
internal const val ABSTAIN_BELOW = 0.75

// Why an input window was not given to the models. Checked in this order.
internal const val WINDOW_PARTIAL = "partial"
internal const val WINDOW_QUIET_INPUT = "quiet_input"
internal const val WINDOW_CLIPPED = "clipped"

// Sound buckets for usable windows: the four manifest labels, plus three ways of not having an answer.
internal val SOUND_MODEL_LABELS = listOf("single_voice", "overlapping_voices", "no_voice", "indeterminate")
internal const val BUCKET_ABSTAINED = "abstained"
internal const val BUCKET_NO_OUTPUT = "no_output"
internal const val BUCKET_NOT_RUN = "not_run"

internal data class InputLevels(val samples: Int, val clipped: Int, val low: Int) {
    val quietInput get() = samples > 0 && low * 100L >= samples * 95L
    val frequentClipping get() = clipped * 100L >= samples

    companion object {
        /** Levels of the first [fill] values of [window]. */
        fun of(window: ShortArray, fill: Int): InputLevels {
            var clipped = 0
            var low = 0
            for (index in 0 until fill) {
                val amplitude = kotlin.math.abs(window[index].toInt())
                if (amplitude >= 32_760) clipped++
                if (amplitude <= 64) low++
            }
            return InputLevels(fill, clipped, low)
        }
    }
}

/** null when the window may go to the models, otherwise the rejection code. */
internal fun windowRejection(levels: InputLevels, windowSamples: Int = ANALYSIS_WINDOW_SAMPLES): String? = when {
    levels.samples < windowSamples -> WINDOW_PARTIAL
    levels.quietInput -> WINDOW_QUIET_INPUT
    levels.frequentClipping -> WINDOW_CLIPPED
    else -> null
}

/** Sound bucket of one usable window. [modelRan] is false when no sound model is loaded. */
internal fun soundBucket(prediction: WindowPrediction?, modelRan: Boolean): String = when {
    !modelRan -> BUCKET_NOT_RUN
    prediction == null || prediction.label !in SOUND_MODEL_LABELS -> BUCKET_NO_OUTPUT
    prediction.label == "indeterminate" -> "indeterminate"
    prediction.score >= ABSTAIN_BELOW -> prediction.label
    else -> BUCKET_ABSTAINED
}

/** Language bucket of one speech window: the accepted label, or why there is none. */
internal fun languageBucket(prediction: WindowPrediction?, modelRan: Boolean): String = when {
    !modelRan -> BUCKET_NOT_RUN
    prediction == null -> BUCKET_NO_OUTPUT
    prediction.score >= ABSTAIN_BELOW -> prediction.label
    else -> BUCKET_ABSTAINED
}

/** Lesson-level language from accepted samples (rules unchanged from december-audio-v1). */
internal fun pooledLanguage(
    modelLoaded: Boolean, accepted: Map<String, Long>, minSamples: Long = ANALYSIS_WINDOW_SAMPLES.toLong(),
): String? {
    if (!modelLoaded) return null
    val am = accepted.getOrDefault("am", 0L)
    val en = accepted.getOrDefault("en", 0L)
    val total = accepted.values.sum()
    return when {
        am + en < minSamples || am + en < total * .8 -> "uncertain"
        am >= minSamples && en >= minSamples && minOf(am, en) >= (am + en) * .2 -> "both"
        am >= en -> "am"
        else -> "en"
    }
}

internal class AnalysisTally {
    var decoded = 0L
        private set
    var quietInputSamples = 0L
        private set
    val rejected: MutableMap<String, Long> = linkedMapOf(WINDOW_PARTIAL to 0L, WINDOW_QUIET_INPUT to 0L, WINDOW_CLIPPED to 0L)
    val sound: MutableMap<String, Long> = linkedMapOf(
        "single_voice" to 0L, "overlapping_voices" to 0L, "no_voice" to 0L, "indeterminate" to 0L,
        BUCKET_ABSTAINED to 0L, BUCKET_NO_OUTPUT to 0L, BUCKET_NOT_RUN to 0L,
    )
    /** Accepted language labels only: this is what pooling uses. */
    val language: MutableMap<String, Long> = linkedMapOf()
    /** Speech windows without an accepted language label. */
    val languageUnused: MutableMap<String, Long> = linkedMapOf(BUCKET_ABSTAINED to 0L, BUCKET_NO_OUTPUT to 0L, BUCKET_NOT_RUN to 0L)

    val usable get() = sound.values.sum()
    val rejectedTotal get() = rejected.values.sum()
    /** Invariant: every decoded sample is in exactly one rejected or sound bucket. */
    val balanced get() = rejectedTotal + usable == decoded

    /**
     * Records one window. A rejected window has a [rejection] code and no buckets; a usable window has a
     * [soundBucket] and, when it was treated as speech, a [languageBucket].
     */
    fun add(samples: Int, quietInput: Boolean, rejection: String?, soundBucket: String?, languageBucket: String?) {
        require(samples > 0)
        if (rejection != null) {
            require(rejection in rejected && soundBucket == null && languageBucket == null)
        } else {
            require(soundBucket != null && soundBucket in sound)
        }
        decoded += samples
        if (quietInput) quietInputSamples += samples
        if (rejection != null) {
            rejected[rejection] = rejected.getValue(rejection) + samples
            return
        }
        val bucket = requireNotNull(soundBucket)
        sound[bucket] = sound.getValue(bucket) + samples
        if (languageBucket != null) {
            val target = if (languageBucket in languageUnused) languageUnused else language
            target[languageBucket] = target.getOrDefault(languageBucket, 0L) + samples
        }
    }

    fun writeTo(value: JSONObject): JSONObject = value
        .put("decoded_samples", decoded).put("usable_samples", usable).put("quiet_samples", quietInputSamples)
        .put("rejected_samples", JSONObject(rejected.toMap())).put("rejected_total_samples", rejectedTotal)
        .put("sound_samples", JSONObject(sound.toMap()))
        .put("language_samples", JSONObject(language.toMap()))
        .put("language_unused_samples", JSONObject(languageUnused.toMap()))
        .put("language_accepted_samples", language.values.sum())
}

/** Thrown with a reason code when a stage of the lesson analysis fails. */
internal class AnalysisFailure(val code: String, cause: Throwable? = null) : Exception(code, cause)

/** Thrown by `openWindowModel` / `modelVersion` with a reason code (hash_mismatch, invalid_manifest, load_failed). */
internal class ModelLoadFailure(val reason: String, cause: Throwable? = null) : Exception(reason, cause)

internal fun analysisFailureCode(error: Throwable): String = when (error) {
    is AnalysisFailure -> error.code
    is OutOfMemoryError -> "out_of_memory"
    else -> "analysis_failed"
}

internal fun modelFailureReason(error: Throwable): String = when (error) {
    is ModelLoadFailure -> error.reason
    is OutOfMemoryError -> "out_of_memory"
    else -> "load_failed"
}

/** Load state of one model kind for one analysis run: loaded, absent (not in this APK) or failed (with a reason). */
internal data class ModelState(val state: String, val reason: String? = null, val version: String? = null) {
    val loaded get() = state == LOADED

    fun json(): JSONObject = JSONObject().put("state", state)
        .put("reason", reason ?: JSONObject.NULL).put("version", version ?: JSONObject.NULL)

    companion object {
        const val LOADED = "loaded"
        const val ABSENT = "absent"
        const val FAILED = "failed"
    }
}

/**
 * Opens one model and says what happened. [declared] is the result of `modelVersion` ("none" = not packaged).
 * Never throws: an OutOfMemoryError while loading is reported as a failed state.
 */
internal fun openModelState(declared: Result<String>, open: () -> WindowModel?): Pair<WindowModel?, ModelState> {
    val version = declared.getOrElse { return null to ModelState(ModelState.FAILED, reason = modelFailureReason(it)) }
    if (version == "none") return null to ModelState(ModelState.ABSENT)
    return try {
        val model = open()
        if (model == null) null to ModelState(ModelState.ABSENT)
        else model to ModelState(ModelState.LOADED, version = model.version)
    } catch (error: Throwable) {
        null to ModelState(ModelState.FAILED, reason = modelFailureReason(error))
    }
}
