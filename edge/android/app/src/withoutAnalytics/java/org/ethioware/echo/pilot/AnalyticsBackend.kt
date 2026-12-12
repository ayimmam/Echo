package org.ethioware.echo.pilot

import android.content.Context

/** Builds without a PostHog key contain no analytics SDK and send nothing. */
internal object AnalyticsBackend {
    const val AVAILABLE = false
    fun setup(context: Context, key: String, host: String, consent: Boolean) = Unit
    fun register(properties: Map<String, Any>) = Unit
    fun consent(granted: Boolean) = Unit
    fun capture(name: String, properties: Map<String, String>) = Unit
    fun distinctId(): String? = null
}
