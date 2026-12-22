package org.ethioware.echo.pilot

internal val APP_LANGUAGES: Map<String, String> = linkedMapOf(
    "en" to LANGUAGES.getValue("en"),
    "am" to LANGUAGES.getValue("am"),
    "sid" to LANGUAGES.getValue("sid"),
)

internal fun appLanguage(value: String): String = value.takeIf(APP_LANGUAGES::containsKey) ?: "en"

internal fun tr(locale: String, en: String, am: String): String = when (locale) {
    "am" -> am
    "sid" -> sidamaPreview[en] ?: en
    else -> en
}

// Addis AI supplied draft wording. Missing strings use the bundled English copy.
private val sidamaPreview = mapOf(
    "App language" to "Appete afii",
    "Language" to "Afoo",
    "Classroom language" to "Rosu kifilete afii",
    "Home" to "Umi qoola",
    "Class" to "Kifile",
    "Grade" to "Kifile",
    "Class name" to "Rosu kifilete su'ma",
    "Class details" to "Kifilete odishsha",
    "Subject" to "Rosu gosa",
    "Approximate class size" to "Rosu kifilete bati'nye kaima",
    "Microphone" to "Maayikiroofone",
    "Phone microphone" to "Silkete maayikiroofone",
    "External microphone" to "Gobbayidi maayikiroofone",
    "Choose a microphone" to "Maayikiroofone doori",
    "Connect your microphone" to "Maayikiroofonikki xaadisi",
    "Test mic" to "Maayikiroofone fonqali",
    "Speak briefly" to "Shiimate hasaabi",
    "Ready to record" to "Woronni qabate qixxaabbino",
    "Record" to "Woronni qabi",
    "Start recording" to "Woronni qaba hanafi",
    "Recording" to "Woronni qabaa no",
    "Stop and save" to "Urrissinna gatisi",
    "Saving on this phone…" to "Konne bilbilu aana gatisanni no…",
    "Works offline" to "Internete nookkiha loosanno",
    "Audio check" to "Macciishshote fonqala",
    "History" to "Hunaancho",
    "Recording history" to "Woronni qabaminohu hunaancho",
    "Reflection" to "Xiinxallo",
    "Play excerpt" to "Gari macciishshi",
    "Stop playback" to "Macciishsha urrissi",
    "Notes" to "Borro",
    "Close" to "Cufi",
    "Settings" to "Doorronni",
    "Help & support" to "Kaa'lo",
    "Set up my class" to "Kifile qixxeessi",
    "Welcome" to "Keere hosse!",
    "Record a lesson. Reflect on your practice." to "Rosu kifile waraabi. Rosichokki higge hedi.",
    "Record, listen back and reflect without internet." to "Internete nookkiha waraabi, macciishshi hattono hedi.",
)

internal fun pilotCopy(locale: String, key: org.ethioware.echo.ui.i18n.S, vararg args: Any): String {
    val strings = if (locale == "am") org.ethioware.echo.ui.i18n.AmharicStrings else org.ethioware.echo.ui.i18n.EnglishStrings
    return String.format(java.util.Locale.ROOT, strings.getValue(key), *args)
}
