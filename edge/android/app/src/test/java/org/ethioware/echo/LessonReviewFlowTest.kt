package org.ethioware.echo

import org.ethioware.echo.pilot.ClassProfile
import org.ethioware.echo.pilot.LessonRating
import org.ethioware.echo.pilot.LessonReview
import org.ethioware.echo.pilot.LessonSuggestion
import org.ethioware.echo.pilot.LocalLesson
import org.ethioware.echo.pilot.reviewStep
import org.ethioware.echo.pilot.reviewsDue
import org.ethioware.echo.pilot.suggestionText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LessonReviewFlowTest {
    private val mine = ClassProfile(id = "class-a", grade = 2)
    private val other = ClassProfile(id = "class-b", grade = 3)
    private val suggestion = LessonSuggestion("card-1", 1, 7L, "en", "understanding", "am")

    private fun lesson(id: String, at: Long, profile: ClassProfile = mine, status: String = "saved", review: LessonReview? = LessonReview()) =
        LocalLesson(id = id, createdAt = at, checkpointAt = at, profile = profile, chunks = 3, status = status, review = review)

    @Test
    fun `reviews due are unrated saved lessons of the class, newest first`() {
        val rated = LessonReview("am", 1L, "understanding", suggestion, LessonRating("relevant", "", 2L, suggestion))
        val rows = listOf(
            lesson("old", 1_000),
            lesson("new", 3_000),
            lesson("other-class", 4_000, profile = other),
            lesson("still-recording", 5_000, status = "recording"),
            lesson("rated", 6_000, review = rated),
            lesson("grade-11", 7_000, review = null),
        )
        assertEquals(listOf("new", "old"), reviewsDue(rows, "class-a", now = 8_000).map { it.id })
    }

    @Test
    fun `expired lessons are never due`() {
        val row = lesson("expired", 0)
        assertEquals(emptyList<LocalLesson>(), reviewsDue(listOf(row), "class-a", now = row.expiresAt))
    }

    @Test
    fun `review resumes at the first unfinished step`() {
        assertEquals(0, reviewStep(LessonReview(), hasCardText = false))
        assertEquals(1, reviewStep(LessonReview(language = "am"), hasCardText = false))
        assertEquals(1, reviewStep(LessonReview(language = "am", suggestion = suggestion), hasCardText = false))
        assertEquals(2, reviewStep(LessonReview(language = "am", suggestion = suggestion), hasCardText = true))
        val rating = LessonRating("partly", "", 2L, suggestion)
        assertEquals(3, reviewStep(LessonReview(language = "am", suggestion = suggestion, rating = rating), hasCardText = true))
    }

    @Test
    fun `no card text without a verified pack or in another app language`() {
        assertNull(suggestionText(null, suggestion, "en"))
        assertNull(suggestionText(null, null, "en"))
        assertNull(suggestionText(null, suggestion, "am"))
    }
}
