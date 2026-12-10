package com.example.smsgateway

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

data class PollingConfig(
    val serverUrl: String,
    val deviceKey: String,
    val deviceId: String,
)

data class SmsJob(
    val id: String,
    val phone: String,
    val message: String,
)

sealed interface PollingState {
    /** True while the polling loop is running. */
    val isActive: Boolean

    data object Idle : PollingState { override val isActive = false }
    data object Waiting : PollingState { override val isActive = true }
    data class JobReceived(val job: SmsJob) : PollingState { override val isActive = true }
    data class Error(val message: String, val retryInSeconds: Long) : PollingState {
        override val isActive = true
    }
    data object InvalidKey : PollingState { override val isActive = false }
}

/** Status of the most recent job, for the UI. */
sealed interface JobStatus {
    data object Sending : JobStatus
    data object Sent : JobStatus
    data object Delivered : JobStatus
    data class Failed(val text: String) : JobStatus
}

/**
 * Long-polls GET {serverUrl}/api/device/next-job on a background coroutine and
 * sends each job as an SMS, one at a time. Results go through [reporter].
 */
class PollingClient(
    context: Context,
    private val scope: CoroutineScope,
    private val smsSender: SmsSender,
    private val reporter: ResultReporter,
    private val onState: (PollingState) -> Unit,
    private val onJobStatus: (SmsJob, JobStatus) -> Unit,
    /** Called around sending one job (e.g. to hold a wake lock). */
    private val onSendingStarted: () -> Unit = {},
    private val onSendingFinished: () -> Unit = {},
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private var loopJob: Job? = null

    val isRunning: Boolean get() = loopJob?.isActive == true

    fun start(config: PollingConfig) {
        if (isRunning) return
        loopJob = scope.launch { pollLoop(config) }
    }

    /** Cancels the loop, including any in-flight request. */
    fun stop() {
        loopJob?.cancel()
        loopJob = null
        onState(PollingState.Idle)
    }

    private suspend fun pollLoop(config: PollingConfig) {
        var backoffMs = INITIAL_BACKOFF_MS
        while (currentCoroutineContext().isActive) {
            // Retry any results that could not be reported earlier.
            reporter.flush()

            onState(PollingState.Waiting)
            try {
                when (val result = fetchNextJob(config)) {
                    is FetchResult.JobAvailable -> {
                        backoffMs = INITIAL_BACKOFF_MS
                        Log.i(TAG, "Job received: $result")
                        onState(PollingState.JobReceived(result.job))
                        processJob(result.job)
                    }
                    FetchResult.NoJob -> {
                        backoffMs = INITIAL_BACKOFF_MS
                        // Poll again immediately.
                    }
                    FetchResult.Unauthorized -> {
                        Log.w(TAG, "Server rejected the device key (401)")
                        onState(PollingState.InvalidKey)
                        return
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val message = e.message ?: e.javaClass.simpleName
                Log.w(TAG, "Poll failed, retrying in ${backoffMs}ms: $message")
                onState(PollingState.Error(message, backoffMs / 1000))
                delay(backoffMs)
                backoffMs = (backoffMs * 2).coerceAtMost(MAX_BACKOFF_MS)
            }
        }
    }

    /**
     * Sends one job and suspends until its first outcome (SENT or FAILED) or the
     * 60s timeout. DELIVERED (or a failed delivery report) can still arrive and
     * be reported later, while the next job is being polled for.
     *
     * The bookkeeping below runs on the main thread only (SMS callbacks and the
     * timeout both run there), so the first outcome wins exactly once.
     */
    private suspend fun processJob(job: SmsJob) {
        onJobStatus(job, JobStatus.Sending)

        if (!hasSmsPermission()) {
            finishJob(job, SmsEventStatus.FAILED, "SMS permission not granted")
            return
        }

        onSendingStarted()
        try {
            sendAndAwaitFirstOutcome(job)
        } finally {
            onSendingFinished()
        }
    }

    private suspend fun sendAndAwaitFirstOutcome(job: SmsJob) {
        val firstOutcomeReached = CompletableDeferred<Unit>()
        var firstOutcome: SmsEventStatus? = null

        // Not tied to this coroutine: if Stop is pressed while waiting, the SMS
        // is already with the system, so its result is still reported.
        val timeout = Runnable {
            if (firstOutcome == null) {
                firstOutcome = SmsEventStatus.FAILED
                finishJob(job, SmsEventStatus.FAILED, "Timed out waiting for send result")
                firstOutcomeReached.complete(Unit)
            }
        }
        mainHandler.postDelayed(timeout, SEND_RESULT_TIMEOUT_MS)

        smsSender.sendForJob(job.phone, job.message) { status, text ->
            when {
                firstOutcome == null -> {
                    // First event: SENT, or FAILED before sending.
                    firstOutcome = status
                    mainHandler.removeCallbacks(timeout)
                    finishJob(job, status, text)
                    firstOutcomeReached.complete(Unit)
                }
                firstOutcome == SmsEventStatus.SENT ->
                    // Follow-up: DELIVERED, or FAILED from the delivery report.
                    finishJob(job, status, text)
                else ->
                    // Already reported as failed (e.g. timed out): ignore late events.
                    Log.w(TAG, "Ignoring late $status for job ${job.id}: $text")
            }
        }

        firstOutcomeReached.await()
    }

    private fun finishJob(job: SmsJob, status: SmsEventStatus, text: String) {
        Log.i(TAG, "Job ${job.id}: $status ($text)")
        reporter.report(job.id, status, text)
        onJobStatus(
            job,
            when (status) {
                SmsEventStatus.SENT -> JobStatus.Sent
                SmsEventStatus.DELIVERED -> JobStatus.Delivered
                SmsEventStatus.FAILED -> JobStatus.Failed(text)
            },
        )
    }

    private fun hasSmsPermission(): Boolean =
        ContextCompat.checkSelfPermission(appContext, Manifest.permission.SEND_SMS) ==
            PackageManager.PERMISSION_GRANTED

    private sealed interface FetchResult {
        data class JobAvailable(val job: SmsJob) : FetchResult
        data object NoJob : FetchResult
        data object Unauthorized : FetchResult
    }

    /**
     * Runs the blocking HTTP call on the IO dispatcher. If this coroutine is
     * cancelled (Stop pressed), the connection is disconnected, which aborts
     * the blocked read right away.
     */
    private suspend fun fetchNextJob(config: PollingConfig): FetchResult = coroutineScope {
        val url = URL(config.serverUrl.trimEnd('/') + "/api/device/next-job")
        val connection = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            useCaches = false
            setRequestProperty("Accept", "application/json")
            setRequestProperty("x-device-key", config.deviceKey)
            setRequestProperty("x-device-id", config.deviceId)
        }

        val request = async(Dispatchers.IO) {
            try {
                when (val code = connection.responseCode) {
                    HttpURLConnection.HTTP_OK -> {
                        val body = connection.inputStream.bufferedReader().use { it.readText() }
                        FetchResult.JobAvailable(parseJob(body))
                    }
                    HttpURLConnection.HTTP_NO_CONTENT -> FetchResult.NoJob
                    HttpURLConnection.HTTP_UNAUTHORIZED -> FetchResult.Unauthorized
                    else -> throw IOException("Server returned HTTP $code")
                }
            } finally {
                connection.disconnect()
            }
        }

        try {
            request.await()
        } catch (e: CancellationException) {
            connection.disconnect()
            throw e
        }
    }

    private fun parseJob(body: String): SmsJob {
        val json = JSONObject(body)
        return SmsJob(
            id = json.getString("id"),
            phone = json.getString("phone"),
            message = json.getString("message"),
        )
    }

    private companion object {
        const val TAG = "PollingClient"
        const val CONNECT_TIMEOUT_MS = 10_000
        const val READ_TIMEOUT_MS = 35_000 // server holds the request up to 25s
        const val INITIAL_BACKOFF_MS = 1_000L
        const val MAX_BACKOFF_MS = 30_000L
        const val SEND_RESULT_TIMEOUT_MS = 60_000L
    }
}
