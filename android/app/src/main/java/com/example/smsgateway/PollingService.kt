package com.example.smsgateway

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Foreground service that owns the polling loop, so the gateway keeps working
 * while the screen is locked or the app is closed.
 *
 * Start/stop it with [start] and [stop]. It returns START_STICKY and, on a
 * restart, resumes polling only if [SettingsStore.pollingEnabled] is still true.
 */
class PollingService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var settings: SettingsStore
    private lateinit var resultReporter: ResultReporter
    private lateinit var pollingClient: PollingClient
    private lateinit var wakeLock: PowerManager.WakeLock

    override fun onCreate() {
        super.onCreate()
        settings = SettingsStore(this)
        createNotificationChannel(this)

        wakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SmsGateway:sendJob")
            .apply { setReferenceCounted(false) }

        val smsSender = SmsSender(this)
        resultReporter = ResultReporter(scope, ResultQueue(this), settings)
        pollingClient = PollingClient(
            context = this,
            scope = scope,
            smsSender = smsSender,
            reporter = resultReporter,
            onState = ::onPollingState,
            onJobStatus = { job, status ->
                GatewayStateHolder.update { it.copy(lastJob = job, lastJobStatus = status) }
            },
            // Hold the CPU awake only while a job is being sent.
            onSendingStarted = { wakeLock.acquire(WAKE_LOCK_TIMEOUT_MS) },
            onSendingFinished = { if (wakeLock.isHeld) wakeLock.release() },
        )

        // Keep the notification text in step with the polling status.
        scope.launch {
            GatewayStateHolder.state
                .map { it.pollingStatusText }
                .distinctUntilChanged()
                .collect { updateNotification(it) }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Must be called promptly after startForegroundService(), even if we stop right after.
        if (!enterForeground()) {
            stopSelf()
            return START_NOT_STICKY
        }

        val config = loadConfig()
        if (!settings.pollingEnabled || config == null) {
            // e.g. a sticky restart after the user turned polling off.
            Log.i(TAG, "Polling not enabled or not configured; stopping service")
            stopSelf()
            return START_NOT_STICKY
        }

        if (intent == null) Log.i(TAG, "Service restarted by the system; resuming polling")
        pollingClient.start(config) // no-op if already running
        return START_STICKY
    }

    override fun onDestroy() {
        scope.cancel() // stops the loop and cancels any in-flight request
        if (wakeLock.isHeld) wakeLock.release()
        GatewayStateHolder.update {
            // Keep a terminal state such as "Invalid device key" visible.
            if (it.pollingState.isActive) it.copy(pollingState = PollingState.Idle) else it
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun onPollingState(state: PollingState) {
        GatewayStateHolder.update { it.copy(pollingState = state) }
        if (state == PollingState.InvalidKey) {
            // Polling cannot continue; don't resume it after a restart either.
            settings.pollingEnabled = false
            stopSelf()
        }
    }

    private fun loadConfig(): PollingConfig? {
        val serverUrl = settings.serverUrl
        val deviceKey = settings.deviceKey
        if (serverUrl.isBlank() || deviceKey.isBlank()) return null
        return PollingConfig(serverUrl, deviceKey, settings.deviceId)
    }

    private fun enterForeground(): Boolean = try {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification(GatewayStateHolder.state.value.pollingStatusText),
            type,
        )
        true
    } catch (e: Exception) {
        // e.g. ForegroundServiceStartNotAllowedException when restarted from the background.
        Log.e(TAG, "Could not start in the foreground", e)
        false
    }

    private fun buildNotification(statusText: String): Notification {
        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle("SMS Gateway running")
            .setContentText(statusText)
            .setContentIntent(openApp)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun updateNotification(statusText: String) {
        val canNotify = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        if (!canNotify) return
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, buildNotification(statusText))
    }

    companion object {
        private const val TAG = "PollingService"
        private const val CHANNEL_ID = "gateway_polling"
        private const val NOTIFICATION_ID = 1
        /** Safety cap; normally released as soon as the send result arrives (≤60s). */
        private const val WAKE_LOCK_TIMEOUT_MS = 90_000L

        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, PollingService::class.java))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, PollingService::class.java))
        }

        private fun createNotificationChannel(context: Context) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Gateway polling",
                NotificationManager.IMPORTANCE_LOW, // silent, no sound or pop-up
            ).apply { description = "Shows that the SMS gateway is running" }
            context.getSystemService(NotificationManager::class.java)
                .createNotificationChannel(channel)
        }
    }
}
