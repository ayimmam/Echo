package org.ethioware.echo.pilot

private const val MINUTE_MS = 60_000L
internal val COMBINED_DURATION = (30 * MINUTE_MS)..(40 * MINUTE_MS)

internal data class CombinedRecording(val id: String, val sources: List<LocalLesson>, val title: String = "") {
    val classId get() = sources.first().profile.id
    val capturedMs get() = sources.sumOf { it.capturedMs }
}

internal fun LocalLesson.canCombine() =
    (status == "saved" || status == "interrupted") && chunks > 0 && capturedMs in 1..COMBINED_DURATION.last

internal fun canCombineRecordings(rows: List<LocalLesson>): Boolean = rows.size >= 2 &&
    rows.all { it.canCombine() && it.profile.id == rows.first().profile.id } &&
    rows.any { it.status == "interrupted" } && rows.sumOf { it.capturedMs } in COMBINED_DURATION

/** Suggest consecutive recent captures. The teacher can change the selection before saving. */
internal fun suggestCombinedSources(recent: List<LocalLesson>): List<String> {
    var duration = 0L
    var interrupted = false
    for ((index, row) in recent.withIndex()) {
        duration += row.capturedMs
        if (duration > COMBINED_DURATION.last) break
        interrupted = interrupted || row.status == "interrupted"
        if (index > 0 && interrupted && duration >= COMBINED_DURATION.first) {
            return recent.take(index + 1).map { it.id }
        }
    }
    return emptyList()
}
