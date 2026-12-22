package org.ethioware.echo.pilot

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import org.ethioware.echo.BuildConfig
import org.json.JSONObject
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.concurrent.atomic.AtomicBoolean
import java.net.URL
import javax.net.ssl.HttpsURLConnection

/** Platform certificate validation; no redirects, custom trust store or arbitrary destination. */
class ResearchHttpTransport(private val approvedOrigin: String) : ResearchTransport {
    override fun post(origin: String, path: String, token: String?, payload: JSONObject): TransferReply {
        check(approvedOrigin.isNotBlank() && researchEndpoint(origin) == researchEndpoint(approvedOrigin)) { "No approved research host is configured." }
        require(path in setOf("/api/v1/research/enroll","/api/v1/research/summaries","/api/v1/research/withdraw"))
        val body=payload.toString().toByteArray(Charsets.UTF_8);require(body.size<=4096)
        val connection=URL(origin+path).openConnection() as HttpsURLConnection
        try {
            connection.requestMethod="POST";connection.instanceFollowRedirects=false
            connection.connectTimeout=10_000;connection.readTimeout=10_000;connection.doOutput=true
            connection.setRequestProperty("Content-Type","application/json")
            token?.let { connection.setRequestProperty("Authorization","Bearer $it") }
            connection.setFixedLengthStreamingMode(body.size)
            connection.outputStream.use { it.write(body) }
            val status=connection.responseCode
            val stream=if (status in 200..299) connection.inputStream else connection.errorStream
            val bytes=stream?.use {
                val buffer=java.io.ByteArrayOutputStream()
                val block=ByteArray(512)
                while (buffer.size()<=4096) {
                    val read=it.read(block,0,minOf(block.size,4097-buffer.size()))
                    if (read<0)break
                    buffer.write(block,0,read)
                }
                buffer.toByteArray()
            } ?: ByteArray(0)
            require(bytes.size<=4096)
            val json = if (bytes.isEmpty()) JSONObject() else runCatching {
                JSONObject(bytes.toString(Charsets.UTF_8))
            }.getOrElse { error ->
                if (status in 200..299) throw error
                JSONObject()
            }
            return TransferReply(status, json)
        } finally { body.fill(0);connection.disconnect() }
    }
}

object ResearchTransfer {
    val changes = MutableStateFlow(0L)
    fun transport() = ResearchHttpTransport(BuildConfig.RESEARCH_ORIGIN)

    fun schedule(context: Context, soon: Boolean = false) {
        if (BuildConfig.RESEARCH_ORIGIN.isBlank()) return
        val scheduler = context.getSystemService(JobScheduler::class.java)
        val component = ComponentName(context, ResearchJob::class.java)
        fun job(id: Int) = JobInfo.Builder(id, component)
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setRequiresBatteryNotLow(true).setPersisted(true)
        if (scheduler.getPendingJob(3102) == null) {
            scheduler.schedule(job(3102).setPeriodic(6 * 60 * 60 * 1000L).build())
        }
        if (soon && scheduler.getPendingJob(3104) == null) {
            scheduler.schedule(job(3104).setBackoffCriteria(60_000, JobInfo.BACKOFF_POLICY_LINEAR).build())
        }
    }
}

class ResearchJob : JobService() {
    private val cancellations = mutableMapOf<Int, AtomicBoolean>()

    override fun onStartJob(params: JobParameters): Boolean {
        val stopped = AtomicBoolean(false)
        cancellations[params.jobId] = stopped
        Thread {
            val retry = runCatching {
                val queue = ResearchQueue(PilotRuntime.store(this))
                queue.send(ResearchTransfer.transport()) { stopped.get() || RecordingMonitor.state.running }
                queue.needsDelivery()
            }.getOrDefault(true)
            mainExecutor.execute {
                if (cancellations[params.jobId] === stopped) {
                    cancellations.remove(params.jobId)
                    ResearchTransfer.changes.value++
                    jobFinished(params, params.jobId == 3104 && retry)
                    if (params.jobId == 3102 && retry) ResearchTransfer.schedule(this, soon = true)
                }
            }
        }.start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        cancellations.remove(params.jobId)?.set(true)
        return true
    }
}
