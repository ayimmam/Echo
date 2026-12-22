package org.ethioware.echo.pilot

import android.content.Context
import org.ethioware.echo.BuildConfig
import org.json.JSONObject
import java.io.InputStream
import java.net.URL
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.net.ssl.HttpsURLConnection

internal data class PracticeText(val title: String, val instruction: String, val unsuitable: String)

internal data class PublishedPractice(
    val id: String,
    val revision: Int,
    val grades: Set<Int>,
    val subjects: Set<String>,
    val goals: Set<String>,
    val texts: Map<String, PracticeText>,
    val source: String,
    val lessonLanguages: Set<String> = setOf("all"),
)

internal class PracticePack(val version: Long, val cards: List<PublishedPractice>) {
    fun choose(
        profile: ClassProfile, goal: String, locale: String, tried: Set<String>, language: String? = null,
    ): PublishedPractice? =
        cards.filter {
            profile.grade in it.grades && profile.subject in it.subjects &&
                (goal in it.goals || "all" in it.goals) && locale in it.texts &&
                ("all" in it.lessonLanguages || language in it.lessonLanguages)
        }.minWithOrNull(compareBy({ goal !in it.goals }, { language !in it.lessonLanguages }, { it.id in tried }, { it.id }))

    companion object {
        fun verify(envelope: JSONObject, publicKey: ByteArray): PracticePack {
            val base64 = Base64.getDecoder()
            val payload = base64.decode(envelope.getString("payload"))
            require(payload.size <= 190_000)
            val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(publicKey))
            require(Signature.getInstance("SHA256withECDSA").run {
                initVerify(key)
                update(payload)
                verify(base64.decode(envelope.getString("signature")))
            })
            val manifest = JSONObject(payload.toString(Charsets.UTF_8))
            require(manifest.getInt("schema") == 1 && manifest.getString("scope") == "echo-december-primary")
            val version = manifest.getLong("version")
            require(version > 0)
            val list = manifest.getJSONArray("cards")
            val cards = (0 until list.length()).map { index ->
                val card = list.getJSONObject(index)
                val grades = card.getJSONArray("grades").let { array ->
                    (0 until array.length()).map { array.getInt(it) }.toSet()
                }
                require(grades.isNotEmpty() && grades.all { it in 1..4 })
                val texts = card.getJSONObject("texts")
                require(texts.keys().asSequence().toSet() == setOf("en", "am"))
                val translations = setOf("en", "am").associateWith { locale ->
                    val text = texts.getJSONObject(locale)
                    PracticeText(text.getString("title"), text.getString("instruction"), text.getString("unsuitable"))
                        .also { require(it.title.isNotBlank() && it.instruction.isNotBlank() && it.unsuitable.isNotBlank()) }
                }
                val id = card.getString("id")
                val revision = card.getInt("revision")
                val source = card.getString("source")
                require(id.matches(Regex("[a-z0-9_-]{1,48}")) && revision > 0 && source.startsWith("https://"))
                val languages = if (card.has("lesson_languages")) card.strings("lesson_languages") else setOf("all")
                require(languages.all { it == "all" || it in LESSON_LANGUAGES })
                val subjects = card.strings("subjects")
                require(subjects.all { it in setOf("Reading", "Mathematics", "Other") })
                PublishedPractice(id, revision, grades, subjects, card.strings("goals"), translations, source, languages)
            }
            require(cards.map { it.id }.distinct().size == cards.size)
            return PracticePack(version, cards)
        }

        private fun JSONObject.strings(key: String): Set<String> = getJSONArray(key).let { array ->
            (0 until array.length()).map { array.getString(it) }.toSet().also { require(it.isNotEmpty()) }
        }
    }
}

internal class PracticeLibrary(private val context: Context, private val store: PilotStore) {
    private fun key() = context.assets.open("pilot/practice-key.der").use { it.readBounded(2048) }

    fun load(): PracticePack? {
        val key = runCatching { key() }.getOrNull() ?: return null
        val cached = store.practiceEnvelope()?.let { runCatching { PracticePack.verify(it, key) }.getOrNull() }
        val bundled = runCatching {
            val envelope = context.assets.open("pilot/practice-pack.json").use { it.readEnvelope() }
            PracticePack.verify(envelope, key)
        }.getOrNull()
        return listOfNotNull(cached, bundled).maxByOrNull { it.version }
    }

    fun sync(): PracticePack? {
        val current = load()
        val origin = BuildConfig.RESEARCH_ORIGIN.trimEnd('/')
        if (origin.isEmpty()) return current
        val key = runCatching { key() }.getOrNull() ?: return current
        val connection = URL("$origin/api/v1/pilot/practices").openConnection() as HttpsURLConnection
        return try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 4_000
            connection.readTimeout = 4_000
            check(connection.responseCode == 200) { "Practice pack update unavailable" }
            val envelope = connection.inputStream.use { it.readEnvelope() }
            val update = PracticePack.verify(envelope, key)
            if (update.version <= (current?.version ?: 0)) current
            else store.updatePracticeEnvelope(envelope, key, update)
        } finally {
            connection.disconnect()
        }
    }

    private fun InputStream.readEnvelope() = JSONObject(readBounded(260_000).toString(Charsets.UTF_8))

    private fun InputStream.readBounded(limit: Int): ByteArray {
        val output = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = read(buffer)
            if (count < 0) return output.toByteArray()
            require(output.size() + count <= limit)
            output.write(buffer, 0, count)
        }
    }
}
