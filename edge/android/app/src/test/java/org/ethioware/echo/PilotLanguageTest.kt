package org.ethioware.echo

import org.ethioware.echo.pilot.APP_LANGUAGES
import org.ethioware.echo.pilot.LANGUAGES
import org.ethioware.echo.pilot.appLanguage
import org.ethioware.echo.pilot.tr
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PilotLanguageTest {
    @Test fun `new and existing app languages can be restored from settings`() {
        assertEquals(listOf("en", "am", "sid"), APP_LANGUAGES.keys.toList())
        APP_LANGUAGES.keys.forEach { assertEquals(it, appLanguage(it)) }
        assertTrue("om" in LANGUAGES)
        assertEquals("en", appLanguage("om"))
        assertEquals("en", appLanguage(""))
    }

    @Test fun `bundled Sidama labels fall back to English when missing`() {
        assertEquals("Umi qoola", tr("sid", "Home", "መነሻ"))
        assertEquals("Internete nookkiha loosanno", tr("sid", "Works offline", "ያለ ኢንተርኔት ይሠራል"))
        assertEquals("Urrissinna gatisi", tr("sid", "Stop and save", "አቁመው ያስቀምጡ"))
        assertEquals("Privacy & data", tr("sid", "Privacy & data", "ግላዊነትና መረጃ"))
        assertEquals("መነሻ", tr("am", "Home", "መነሻ"))
    }
}
