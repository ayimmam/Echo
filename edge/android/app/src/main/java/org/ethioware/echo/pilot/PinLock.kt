package org.ethioware.echo.pilot

import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * 4-digit app PIN. Only a salted PBKDF2 hash is kept, inside the already encrypted settings file.
 * Wrong attempts are throttled so the 10 000 possible PINs cannot be tried quickly by hand.
 */
internal object PinLock {
    const val LENGTH = 4
    const val FREE_ATTEMPTS = 5
    private const val ITERATIONS = 60_000
    private val random = SecureRandom()

    fun valid(pin: String) = pin.length == LENGTH && pin.all { it in '0'..'9' }

    fun create(pin: String): JSONObject {
        require(valid(pin))
        val salt = ByteArray(16).also(random::nextBytes)
        val encoder = Base64.getEncoder()
        return JSONObject().put("salt", encoder.encodeToString(salt)).put("iterations", ITERATIONS)
            .put("hash", encoder.encodeToString(derive(pin, salt, ITERATIONS)))
    }

    fun matches(record: JSONObject?, pin: String): Boolean {
        if (record == null || !valid(pin)) return false
        return runCatching {
            val decoder = Base64.getDecoder()
            val expected = decoder.decode(record.getString("hash"))
            MessageDigest.isEqual(expected, derive(pin, decoder.decode(record.getString("salt")), record.getInt("iterations")))
        }.getOrDefault(false)
    }

    /** Milliseconds to wait before the next attempt is accepted: 30 s, doubling, capped at 15 min. */
    fun lockoutMs(failures: Int): Long =
        if (failures < FREE_ATTEMPTS) 0 else minOf(30_000L shl minOf(failures - FREE_ATTEMPTS, 5), 15 * 60_000L)

    private fun derive(pin: String, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(pin.toCharArray(), salt, iterations, 256)
        return try { SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded }
        finally { spec.clearPassword() }
    }
}

/** Contiguous playback timeline over separately encrypted chunks. Gaps between chunks are skipped. */
internal class AudioTimeline(val segmentMs: List<Long>) {
    val totalMs = segmentMs.sum()
    fun startOf(index: Int) = segmentMs.take(index).sum()
    /** Segment index and offset inside it for an absolute position. */
    fun locate(positionMs: Long): Pair<Int, Long> {
        if (segmentMs.isEmpty()) return 0 to 0L
        var remaining = positionMs.coerceIn(0, maxOf(0, totalMs - 1))
        segmentMs.forEachIndexed { index, length ->
            if (remaining < length) return index to remaining
            remaining -= length
        }
        return segmentMs.lastIndex to maxOf(0, segmentMs.last() - 1)
    }

    companion object {
        fun of(row: LocalLesson): AudioTimeline = AudioTimeline(
            if (row.chunkEvidence.size == row.chunks && row.chunks > 0)
                row.chunkEvidence.map { maxOf(1, (it.endSample - it.startSample) * 1000 / CAPTURE_RATE) }
            else List(row.chunks) { maxOf(1, row.capturedMs / maxOf(1, row.chunks)) }
        )
    }
}
