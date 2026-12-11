package org.ethioware.echo.pilot

import android.content.Context
import com.posthog.PostHog
import com.posthog.PersonProfiles
import com.posthog.android.PostHogAndroid
import com.posthog.android.PostHogAndroidConfig

internal object AnalyticsBackend {
    const val AVAILABLE = true
    @Volatile private var ready = false

    @Synchronized fun setup(context: Context, key: String, host: String, consent: Boolean) {
        if (!ready) {
            val config = PostHogAndroidConfig(key, host).apply {
                optOut = !consent
                personProfiles = PersonProfiles.ALWAYS // anonymous install IDs only; never identify()
                captureApplicationLifecycleEvents = true // Application Opened/Backgrounded = real usage
                captureScreenViews = false
                captureDeepLinks = false
                capturePushNotificationSubscriptions = false
                capturePushNotificationOpened = false
                preloadFeatureFlags = false
                sendFeatureFlagEvent = false
                surveys = false
                sessionReplay = true
                sessionReplayConfig.maskAllTextInputs = true // masks all text, typed or displayed
                sessionReplayConfig.maskAllImages = true
                sessionReplayConfig.captureLogcat = false
            }
            PostHogAndroid.setup(context, config)
            ready = true
        }
        consent(consent)
    }
    fun register(properties: Map<String, Any>) { if (ready) properties.forEach { (key, value) -> PostHog.register(key, value) } }
    fun consent(granted: Boolean) {
        if (!ready) return
        if (granted) PostHog.optIn() else { PostHog.optOut(); PostHog.flush() }
    }
    fun capture(name: String, properties: Map<String, String>) { if (ready) PostHog.capture(event = name, properties = properties) }
    fun distinctId(): String? = if (ready) PostHog.distinctId() else null
}
