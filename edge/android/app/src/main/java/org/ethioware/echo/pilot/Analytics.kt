package org.ethioware.echo.pilot

import android.content.Context
import org.ethioware.echo.BuildConfig

/**
 * Usability analytics, off unless the build has a PostHog key AND the teacher opted in.
 * Only allowlisted event names and short enumerated property values are sent: no titles, notes,
 * class names, audio, transcripts or research data. Session replay masks all text and images.
 */
internal object Analytics {
    val EVENTS = setOf(
        "app_unlocked", "pin_created", "pin_reset", "analytics_consent", "setup_completed", "mic_check_result",
        "recording_started", "recording_stop_prompted", "recording_stop_cancelled", "recording_stopped",
        "recording_saved", "recording_renamed", "lesson_opened", "playback_started", "playback_seeked",
        "recording_switched", "language_confirmed", "lesson_rated", "review_opened", "practice_chosen",
        "weekly_rated", "support_opened", "sound_estimate_shown",
    )
    private val sources = setOf("external", "phone")
    private val propertiesByEvent = mapOf(
        "app_unlocked" to mapOf("result" to setOf("ok", "wrong_pin")),
        "analytics_consent" to mapOf("result" to setOf("granted")),
        "mic_check_result" to mapOf("source" to sources, "result" to setOf(
            "checking", "disconnected", "failed", "no_input", "no_signal", "permission", "ready", "route_failed",
        )),
        "recording_started" to mapOf("source" to sources),
        "recording_renamed" to mapOf("kind" to setOf("default", "custom", "combined")),
        "recording_saved" to mapOf("duration_bucket" to setOf("under_1m", "1_10m", "10_30m", "30_60m", "over_60m")),
        "practice_chosen" to mapOf("result" to setOf("chosen", "removed")),
    )

    val available get() = AnalyticsBackend.AVAILABLE && BuildConfig.POSTHOG_KEY.isNotBlank()

    @Volatile private var allowed = false

    fun start(context: Context, consent: Boolean, grade: Int?, subject: String?, locale: String) {
        if (!available) return
        allowed = consent
        if (!consent) return
        runCatching {
            AnalyticsBackend.setup(context.applicationContext, BuildConfig.POSTHOG_KEY, BuildConfig.POSTHOG_HOST, consent)
            AnalyticsBackend.register(mapOf(
                "environment" to BuildConfig.PILOT_ENVIRONMENT, "app_version" to BuildConfig.VERSION_NAME,
                "ui_language" to locale, "grade" to (grade ?: 0), "subject" to (subject ?: "none").lowercase(),
            ))
        }
    }

    fun optOut() {
        allowed = false
        if (available) runCatching { AnalyticsBackend.consent(false) }
    }

    fun track(name: String, properties: Map<String, String> = emptyMap()) {
        if (!available || !allowed || name !in EVENTS) return
        val safe = properties.filter { (key, value) -> propertiesByEvent[name]?.get(key)?.contains(value) == true }
        runCatching { AnalyticsBackend.capture(name, safe) } // Analytics must never break the teacher's action.
    }

    /** Short identifier the support team can read from Settings to find this phone's sessions. */
    fun supportId(): String? = if (available && allowed) AnalyticsBackend.distinctId()?.take(8) else null

    fun durationBucket(seconds: Long) = when {
        seconds < 60 -> "under_1m"
        seconds < 10 * 60 -> "1_10m"
        seconds < 30 * 60 -> "10_30m"
        seconds < 60 * 60 -> "30_60m"
        else -> "over_60m"
    }
}
