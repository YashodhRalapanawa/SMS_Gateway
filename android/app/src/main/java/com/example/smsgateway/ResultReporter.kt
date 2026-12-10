package com.example.smsgateway

import android.content.Context
import android.util.Log
import androidx.core.content.edit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

data class PendingResult(
    val jobId: String,
    val status: SmsEventStatus,
    val text: String,
)

/** Small persistent FIFO of results not yet accepted by the server. */
class ResultQueue(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @Synchronized
    fun add(result: PendingResult) {
        save(load() + result)
    }

    @Synchronized
    fun peek(): PendingResult? = load().firstOrNull()

    /** Removes the head, but only if it is still [result]. */
    @Synchronized
    fun removeHead(result: PendingResult) {
        val items = load()
        if (items.firstOrNull() == result) save(items.drop(1))
    }

    @Synchronized
    fun size(): Int = load().size

    private fun load(): List<PendingResult> {
        val raw = prefs.getString(KEY_QUEUE, null) ?: return emptyList()
        return try {
            val array = JSONArray(raw)
            (0 until array.length()).map { i ->
                val o = array.getJSONObject(i)
                PendingResult(
                    jobId = o.getString("jobId"),
                    status = SmsEventStatus.valueOf(o.getString("status")),
                    text = o.getString("text"),
                )
            }
        } catch (e: Exception) {
            Log.e(TAG, "Discarding unreadable result queue", e)
            emptyList()
        }
    }

    private fun save(items: List<PendingResult>) {
        val array = JSONArray()
        items.forEach {
            array.put(
                JSONObject()
                    .put("jobId", it.jobId)
                    .put("status", it.status.name)
                    .put("text", it.text)
            )
        }
        // commit() (synchronous) so a result is on disk before we try to send it.
        prefs.edit(commit = true) { putString(KEY_QUEUE, array.toString()) }
    }

    private companion object {
        const val TAG = "ResultQueue"
        const val PREFS_NAME = "pending_results"
        const val KEY_QUEUE = "queue"
    }
}

/**
 * Reports job results to POST {serverUrl}/api/device/jobs/{id}/result.
 *
 * Every result is written to the persistent [ResultQueue] first and then sent
 * in order, so a sent→delivered pair never arrives out of order and nothing is
 * lost if the app dies or the network is down. Failed posts are retried with
 * backoff; the SMS itself is never re-sent.
 */
class ResultReporter(
    private val scope: CoroutineScope,
    private val queue: ResultQueue,
    private val settings: SettingsStore,
) {
    private val flushMutex = Mutex()
    private var retryJob: Job? = null
    private var backoffMs = INITIAL_BACKOFF_MS

    fun report(jobId: String, status: SmsEventStatus, text: String) {
        queue.add(PendingResult(jobId, status, text))
        scope.launch { flush() }
    }

    /**
     * Sends queued results in order until the queue is empty or a post fails.
     * Never throws; on failure a backoff retry is scheduled.
     */
    suspend fun flush() {
        flushMutex.withLock {
            while (true) {
                val next = queue.peek() ?: break
                val outcome = try {
                    post(next)
                } catch (e: Exception) {
                    Log.w(TAG, "Reporting ${next.status} for ${next.jobId} failed: ${e.message}")
                    PostOutcome.RETRY_LATER
                }
                when (outcome) {
                    PostOutcome.DONE -> {
                        queue.removeHead(next)
                        backoffMs = INITIAL_BACKOFF_MS
                    }
                    PostOutcome.DROP -> {
                        Log.w(TAG, "Server will never accept ${next.status} for ${next.jobId}; dropping it")
                        queue.removeHead(next)
                    }
                    PostOutcome.RETRY_LATER -> {
                        scheduleRetry()
                        return
                    }
                }
            }
        }
    }

    private fun scheduleRetry() {
        if (retryJob?.isActive == true) return
        val wait = backoffMs
        backoffMs = (backoffMs * 2).coerceAtMost(MAX_BACKOFF_MS)
        Log.i(TAG, "${queue.size()} result(s) queued, retrying in ${wait}ms")
        retryJob = scope.launch {
            delay(wait)
            flush()
        }
    }

    private enum class PostOutcome { DONE, DROP, RETRY_LATER }

    private suspend fun post(result: PendingResult): PostOutcome = withContext(Dispatchers.IO) {
        val serverUrl = settings.serverUrl.trimEnd('/')
        val deviceKey = settings.deviceKey
        if (serverUrl.isEmpty() || deviceKey.isEmpty()) return@withContext PostOutcome.RETRY_LATER

        val url = URL("$serverUrl/api/device/jobs/${result.jobId}/result")
        val connection = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
            doOutput = true
            useCaches = false
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Accept", "application/json")
            setRequestProperty("x-device-key", deviceKey)
            setRequestProperty("x-device-id", settings.deviceId)
        }
        try {
            val body = JSONObject()
                .put("status", result.status.name.lowercase())
                .put("result_text", result.text)
                .toString()
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }

            when (val code = connection.responseCode) {
                // 409: the server already has a later/final status. Done either way.
                HttpURLConnection.HTTP_OK, HttpURLConnection.HTTP_CONFLICT -> PostOutcome.DONE
                // Job id or body the server can never accept: retrying won't help.
                HttpURLConnection.HTTP_BAD_REQUEST, HttpURLConnection.HTTP_NOT_FOUND -> PostOutcome.DROP
                // 401 (key may be fixed later), 5xx, anything else: try again.
                else -> throw IOException("Server returned HTTP $code")
            }
        } finally {
            connection.disconnect()
        }
    }

    private companion object {
        const val TAG = "ResultReporter"
        const val TIMEOUT_MS = 15_000
        const val INITIAL_BACKOFF_MS = 1_000L
        const val MAX_BACKOFF_MS = 60_000L
    }
}
