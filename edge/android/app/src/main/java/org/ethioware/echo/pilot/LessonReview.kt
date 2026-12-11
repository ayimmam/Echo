package org.ethioware.echo.pilot

import org.json.JSONObject

internal val LESSON_LANGUAGES = setOf("am", "en", "both", "other", "unsure")
internal val RELEVANCE = setOf("relevant", "partly", "not_relevant")

data class LessonSuggestion(
    val cardId: String,
    val revision: Int,
    val packVersion: Long,
    val locale: String,
    val goal: String,
    val confirmedLanguage: String?,
) {
    internal fun json() = JSONObject().put("card", cardId).put("revision", revision).put("pack", packVersion)
        .put("locale", locale).put("goal", goal).put("language", confirmedLanguage ?: JSONObject.NULL)

    companion object {
        internal fun parse(value: JSONObject) = LessonSuggestion(
            value.getString("card"), value.getInt("revision"), value.getLong("pack"),
            value.getString("locale"), value.getString("goal"),
            value.optString("language").takeUnless { value.isNull("language") },
        )
    }
}

data class LessonRating(val value: String, val reason: String, val at: Long, val suggestion: LessonSuggestion) {
    internal fun json() = JSONObject().put("value", value).put("reason", reason).put("at", at)
        .put("suggestion", suggestion.json())

    companion object {
        internal fun parse(value: JSONObject) = LessonRating(
            value.getString("value"), value.getString("reason"), value.getLong("at"),
            LessonSuggestion.parse(value.getJSONObject("suggestion")),
        )
    }
}

data class LessonReview(
    val language: String? = null,
    val confirmedAt: Long? = null,
    val goal: String? = null,
    val suggestion: LessonSuggestion? = null,
    val rating: LessonRating? = null,
) {
    internal fun json() = JSONObject().put("language", language ?: JSONObject.NULL)
        .put("confirmedAt", confirmedAt ?: JSONObject.NULL).put("goal", goal ?: JSONObject.NULL)
        .put("suggestion", suggestion?.json() ?: JSONObject.NULL).put("rating", rating?.json() ?: JSONObject.NULL)

    companion object {
        internal fun parse(value: JSONObject) = LessonReview(
            value.optString("language").takeUnless { value.isNull("language") },
            value.optLong("confirmedAt").takeUnless { value.isNull("confirmedAt") },
            value.optString("goal").takeUnless { value.isNull("goal") },
            value.optJSONObject("suggestion")?.let(LessonSuggestion::parse),
            value.optJSONObject("rating")?.let(LessonRating::parse),
        )
    }
}

internal data class LanguageEstimate(val label: String)
