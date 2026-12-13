package org.ethioware.echo.pilot

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.nio.FloatBuffer
import java.security.MessageDigest
import kotlin.math.exp
import kotlin.math.sqrt

private data class ModelManifest(val sha256: String, val labels: List<String>)

private fun manifest(context: Context, kind: String): ModelManifest? {
    val text = try {
        context.assets.open("pilot/$kind.json").bufferedReader().use { it.readText() }
    } catch (_: FileNotFoundException) {
        return null
    }
    return try {
        val manifest = JSONObject(text)
        require(manifest.getInt("schema") == 1 && manifest.getInt("window_samples") == ANALYSIS_WINDOW_SAMPLES)
        val hash = manifest.getString("sha256")
        require(hash.matches(Regex("[a-f0-9]{64}")))
        val array = manifest.getJSONArray("labels")
        val labels = (0 until array.length()).map { array.getString(it) }
        require(labels.size in 2..256 && labels.distinct().size == labels.size)
        if (kind == "language") require("am" in labels && "en" in labels)
        else require(labels.toSet() == setOf("single_voice", "overlapping_voices", "no_voice", "indeterminate"))
        ModelManifest(hash, labels)
    } catch (error: Exception) {
        throw ModelLoadFailure("invalid_manifest", error)
    }
}

internal fun modelVersion(context: Context, kind: String): String = manifest(context, kind)?.sha256 ?: "none"

internal fun openWindowModel(context: Context, kind: String): WindowModel? {
    val manifest = manifest(context, kind) ?: return null
    val model = File.createTempFile("pilot-$kind-", ".onnx", context.cacheDir)
    val digest = MessageDigest.getInstance("SHA-256")
    try {
        // ORT loads from a path. The copy contains only published model weights.
        context.assets.open("pilot/$kind.onnx").use { input ->
            model.outputStream().use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    output.write(buffer, 0, read)
                    digest.update(buffer, 0, read)
                }
            }
        }
        if (digest.digest().joinToString("") { "%02x".format(it) } != manifest.sha256) throw ModelLoadFailure("hash_mismatch")
        val environment = OrtEnvironment.getEnvironment()
        val session = OrtSession.SessionOptions().use { options ->
            options.setIntraOpNumThreads(2)
            options.setInterOpNumThreads(1)
            environment.createSession(model.absolutePath, options)
        }
        return object : WindowModel {
            override val version = manifest.sha256

            override fun predict(samples: ShortArray): WindowPrediction? {
                val mean = samples.sumOf { it.toDouble() } / samples.size
                val variance = samples.sumOf { value -> (value - mean) * (value - mean) } / samples.size
                val scale = sqrt(variance + 1e-7 * 32768.0 * 32768.0)
                val normalized = FloatArray(samples.size) { ((samples[it] - mean) / scale).toFloat() }
                try {
                    return OnnxTensor.createTensor(environment, FloatBuffer.wrap(normalized),
                        longArrayOf(1, samples.size.toLong())).use { input ->
                        session.run(mapOf("input_values" to input)).use { output ->
                            val logits = (output[0].value as? Array<*>)?.singleOrNull() as? FloatArray
                                ?: return null
                            if (logits.size != manifest.labels.size || logits.any { !it.isFinite() }) return null
                            val index = logits.indices.maxBy { logits[it] }
                            val maximum = logits[index].toDouble()
                            val score = 1 / logits.sumOf { exp(it - maximum) }
                            WindowPrediction(manifest.labels[index], score)
                        }
                    }
                } finally {
                    normalized.fill(0f)
                }
            }

            override fun close() {
                try {
                    session.close()
                } finally {
                    model.delete()
                }
            }
        }
    } catch (error: Throwable) {
        // Also on OutOfMemoryError, so the temporary copy never outlives a failed load.
        model.delete()
        throw error
    }
}
