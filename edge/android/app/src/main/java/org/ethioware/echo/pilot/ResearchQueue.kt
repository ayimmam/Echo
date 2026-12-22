package org.ethioware.echo.pilot

import org.json.JSONObject
import java.net.URI
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

/** Strict projection, never a serialized LocalLesson or teacher/class identifier. */
object ResearchProjection {
    private val supportedContent = setOf("hawassa-coaching-2026-10-draft-1", Coaching.VERSION)
    fun build(rows: List<LocalLesson>, reflection: JSONObject, id: String = UUID.randomUUID().toString()): JSONObject {
        require(rows.isNotEmpty() && rows.all { !it.excluded && it.capturedMs > 0 && it.status != "recording" })
        val profile = rows.first().profile
        require(profile.cohort == "early_grade") { "The current research contract covers Grades 1–4 only." }
        require(rows.all { it.profile.id == profile.id && it.profile.grade == profile.grade && it.profile.language == profile.language && it.profile.size == profile.size })
        val earliest = minOf(rows.minOf { it.createdAt }, reflection.optLong("created", rows.minOf { it.createdAt }))
        // Floor to UTC day: coarser than a classroom schedule, and expires conservatively early.
        val collected = earliest / 86_400_000L * 86_400_000L
        val rating = reflection.optInt("rating", 0).takeIf { it in 1..5 }
        val rawTried = reflection.optString("tried", "unknown")
        val contentVersion = reflection.optString("contentVersion",Coaching.VERSION)
        require(contentVersion in supportedContent)
        return JSONObject().put("schema_version",1).put("record_id",id).put("collected_at_ms",collected)
            .put("grade",profile.grade).put("language",profile.language)
            .put("class_size_band",when (profile.size) { in 1..39 -> "1-39"; in 40..70 -> "40-70"; else -> "71-150" })
            .put("lesson_count",rows.size).put("recorded_minutes",maxOf(1,rows.sumOf { it.capturedMs } / 60_000L))
            .put("rating",rating ?: JSONObject.NULL).put("practice",reflection.optString("chosen").takeIf {
                it in setOf("understanding","reading","explanations")
            } ?: "none")
            .put("tried",when (rawTried) { "yes" -> "yes"; "notyet", "notuseful" -> "no"; else -> "unknown" })
            .put("content_version",contentVersion)
    }

    fun buildV2(profile: ClassProfile, rows: List<LocalLesson>, reflection: JSONObject,
                id: String = UUID.randomUUID().toString()): JSONObject {
        require(profile.valid() && rows.all { it.profile.id == profile.id && it.profile.grade == profile.grade &&
            it.profile.language == profile.language && it.profile.size == profile.size &&
            !it.excluded && it.capturedMs > 0 && it.status != "recording" })
        val created = reflection.optLong("created",0L)
        require(created > 0 || rows.isNotEmpty())
        val earliest = minOf(rows.minOfOrNull { it.createdAt } ?: Long.MAX_VALUE,
            if (created > 0) created else Long.MAX_VALUE)
        val collected = earliest / 86_400_000L * 86_400_000L
        val rating = reflection.optInt("rating",0).takeIf { it in 1..5 }
        val practice = reflection.optString("chosen").takeIf { selected ->
            Coaching.available(profile).any { it.id == selected }
        } ?: "none"
        val contentVersion = reflection.optString("contentVersion",Coaching.VERSION)
        require(contentVersion in supportedContent)
        require(profile.cohort != "secondary" || contentVersion == Coaching.VERSION)
        return JSONObject().put("schema_version",2).put("record_id",id).put("collected_at_ms",collected)
            .put("grade",profile.grade).put("language",profile.language)
            .put("class_size_band",when(profile.size) { in 1..39 -> "1-39"; in 40..70 -> "40-70"; else -> "71-150" })
            .put("lesson_count",rows.size).put("recorded_minutes",if (rows.isEmpty()) 0 else maxOf(1,rows.sumOf { it.capturedMs } / 60_000L))
            .put("rating",rating ?: JSONObject.NULL).put("practice",practice)
            .put("follow_up",when(reflection.optString("tried")) { "yes" -> "yes"; "notyet" -> "not_yet";
                "notuseful" -> "did_not_fit"; else -> "unknown" })
            .put("reflection_completed",practice != "none" || rating != null || reflection.has("tried"))
            .put("content_version",contentVersion)
    }
    fun buildV3(profile: ClassProfile, rows: List<LocalLesson>, reflection: JSONObject, week: LocalDate): JSONObject {
        require(profile.cohort == "early_grade" && rows.all {
            it.profile.subject == profile.subject && monday(lessonDate(it, ZoneId.systemDefault())) == week
        })
        val legacy = buildV2(profile, rows, reflection)
        val timed = rows.filter { (it.attemptedMs ?: 0) > 0 && (it.attemptedMs ?: 0) >= it.capturedMs }
        val saved = rows.sumOf { (it.capturedMs + 999) / 1000 }
        val languages = LESSON_LANGUAGES.associateWith { language -> rows.count { it.review?.language == language } }
        val ratings = rows.mapNotNull { it.review?.rating }
        val weeklyRating = reflection.optInt("weeklyRating").takeIf { it in setOf(1, 3, 5) }
        val suggestion = reflection.optJSONObject("pilotPractice")?.let(LessonSuggestion::parse)
        return legacy.put("schema_version", 3).put("revision", 1).put("subject", profile.subject).put("week", week.toString())
            .put("saved_seconds", saved).put("recorded_minutes", if (saved > 0) maxOf(1, saved / 60) else 0)
            .put("attempted_seconds", timed.sumOf { (requireNotNull(it.attemptedMs) + 999) / 1000 })
            .put("timed_saved_seconds", timed.sumOf { (it.capturedMs + 999) / 1000 })
            .put("timed_lesson_count", timed.size).put("lesson_reviews_answered", ratings.size)
            .put("relevant_reviews", ratings.count { it.value == "relevant" })
            .put("teacher_languages", JSONObject(languages))
            .put("rating", weeklyRating ?: JSONObject.NULL).put("practice", "none")
            .put("reflection_completed", weeklyRating != null)
            .put("content_version", "december-${suggestion?.packVersion ?: 0}")
    }

}

fun researchEndpoint(value: String): String {
    val uri = URI(value.trim())
    require(uri.scheme == "https" && !uri.host.isNullOrBlank() && uri.userInfo == null && uri.query == null && uri.fragment == null)
    require(uri.path.isNullOrEmpty() || uri.path == "/") { "Enter the HTTPS server origin, without a path." }
    return value.trim().trimEnd('/')
}

data class TransferReply(val code: Int, val body: JSONObject)
fun interface ResearchTransport { fun post(origin: String, path: String, token: String?, payload: JSONObject): TransferReply }

/** Store and transitions are testable without networking or Android. Each item is encrypted by PilotStore. */
class ResearchQueue(private val store: PilotStore) {
    fun config() = store.researchRead("config") ?: JSONObject()
    fun needsDelivery(): Boolean {
        val config = config()
        return config.has("token") && (config.optBoolean("withdrawal") ||
            (config.optBoolean("enabled") && pending().any { store.researchRead(it)?.optBoolean("sent") == false }))
    }

    fun pending() = store.researchNames().filter { it.startsWith("item.") }
    fun enroll(origin: String, code: String, transport: ResearchTransport) {
        require(code.length in 30..100)
        check(!config().has("token")) { "Withdraw the existing enrollment before replacing it." }
        val endpoint=researchEndpoint(origin)
        val reply=transport.post(endpoint,"/api/v1/research/enroll",null,JSONObject().put("enrollment_code",code))
        check(reply.code==200) { "Enrollment failed. Check the private code with the research team." }
        val token=reply.body.getString("token");require(token.length in 30..100)
        val expiry=reply.body.getLong("expires_at_ms");check(expiry>store.now())
        val schema = reply.body.optInt("schema_version",1)
        val study = reply.body.optString("study","primary")
        require(schema in 1..3 && study in setOf("primary","secondary") && !(study=="secondary" && schema!=2))
        store.researchWrite("config",JSONObject().put("origin",endpoint).put("token",token).put("expires",expiry)
            .put("enabled",true).put("schema_version",schema).put("study",study)
            .put("school_summary", schema == 3 && reply.body.optBoolean("school_summary", false)))
    }
    fun enqueue(key: String, payload: JSONObject) = synchronized(store) {
        val current=config()
        check(current.optBoolean("enabled",false) && !current.optBoolean("withdrawal",false) && store.now()<current.getLong("expires"))
        require(payload.optInt("schema_version",-1) == current.optInt("schema_version",1))
        val grade = payload.optInt("grade",-1)
        require(if (current.optString("study","primary") == "secondary") grade in 11..12 else grade in 1..4)
        require(key.matches(Regex("[a-zA-Z0-9.\\-]+")))
        val name = "item.$key"
        val existing = store.researchRead(name)?.optJSONObject("payload")
        val next = JSONObject(payload.toString())
        if (existing != null) {
            if (next.optInt("schema_version") != 3) return@synchronized
            next.put("record_id", existing.getString("record_id"))
                .put("collected_at_ms", minOf(next.getLong("collected_at_ms"), existing.getLong("collected_at_ms")))
                .put("revision", existing.getInt("revision"))
            if (next.toString() == existing.toString()) return@synchronized
            next.put("revision", existing.getInt("revision") + 1)
        }
        store.researchWrite(name, JSONObject().put("payload", next).put("attempts", 0).put("next", 0L).put("sent", false))
    }
    fun withdraw() = synchronized(store) {
        val current=config()
        store.researchNames().filter { it.startsWith("item.") }.forEach(store::researchDelete)
        if (current.has("token")) store.researchWrite("config",current.put("enabled",false).put("withdrawal",true).put("next",0L))
        store.purgeShadowDeletedRecordings()
    }
    fun send(transport: ResearchTransport, interrupted: () -> Boolean = { false }) =
        synchronized(store.researchSendLock) { if (!interrupted()) deliver(transport, interrupted) }

    private fun deliver(transport: ResearchTransport, interrupted: () -> Boolean) {
        store.expire()
        val current=config();if (!current.has("token")) return
        val time=store.now()
        if (time >= current.optLong("expires", 0)) {
            synchronized(store) {
                if (config().optString("token") != current.optString("token")) return
                pending().forEach(store::researchDelete)
                store.researchWrite("config", JSONObject().put("action_required", config().optBoolean("withdrawal")))
            }
            return
        }
        if (current.optBoolean("withdrawal",false)) {
            if (time<current.optLong("next",0))return
            val reply=transport.post(current.getString("origin"),"/api/v1/research/withdraw",current.getString("token"),JSONObject())
            synchronized(store) {
                val latest=config()
                if (latest.optString("token")==current.getString("token") && latest.optBoolean("withdrawal",false)) {
                    when {
                        reply.code == 200 && reply.body.optString("status") == "withdrawn" ->
                            store.researchWrite("config", JSONObject().put("withdrawn", true))
                        reply.code in setOf(401, 403, 410) ->
                            store.researchWrite("config", JSONObject().put("action_required", true))
                        else -> store.researchWrite("config", latest.put("next", time + 60 * 60 * 1000L))
                    }
                }
            }
            return
        }
        if (!current.optBoolean("enabled",false))return
        pending().filter { name ->
            store.researchRead(name)?.let { !it.optBoolean("sent",false) && time>=it.optLong("next",0) } == true
        }.take(3).forEach { name ->
            if (interrupted()) return
            val active = config()
            if (!active.optBoolean("enabled") || active.optString("token") != current.optString("token")) return
            val row=store.researchRead(name) ?: return@forEach
            val payload=row.getJSONObject("payload")
            if (time>=payload.getLong("collected_at_ms")+RETENTION_MS) { store.researchDelete(name);return@forEach }
            if (row.optBoolean("sent",false) || time<row.optLong("next",0))return@forEach
            val reply=transport.post(current.getString("origin"),"/api/v1/research/summaries",current.getString("token"),payload)
            synchronized(store) {
            // Do not recreate an item cleared during a bounded in-flight request.
            val latest = store.researchRead(name)?.optJSONObject("payload") ?: return@forEach
            val latestConfig = config()
            if (latestConfig.optBoolean("withdrawal", false) || !latestConfig.optBoolean("enabled", false) ||
                latestConfig.optString("token") != current.optString("token")) return
            if (latest.optString("record_id") != payload.optString("record_id") ||
                latest.optInt("revision") != payload.optInt("revision")) return@forEach
            if (reply.code==200 && reply.body.optString("status") in setOf("accepted","duplicate")) {
                store.researchWrite(name,row.put("sent",true))
            } else if (reply.code in setOf(401,403)) {
                pending().forEach(store::researchDelete)
                store.researchWrite("config", JSONObject().put("action_required", true))
                return
            }
            else if (reply.code in setOf(400,409,410,413,415)) {
                store.researchWrite(name,row.put("sent",true).put("rejected",true))
            } else {
                val attempts=minOf(10,row.optInt("attempts",0)+1)
                val delay=minOf(24*60*60*1000L,60_000L*(1L shl attempts))
                store.researchWrite(name,row.put("attempts",attempts).put("next",time+delay))
            }
            }
        }
    }
}
