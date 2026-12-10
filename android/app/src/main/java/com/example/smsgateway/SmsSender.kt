package com.example.smsgateway

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.telephony.SmsManager
import androidx.core.content.ContextCompat
import java.util.concurrent.atomic.AtomicInteger

/** Structured outcome of a send, used for gateway jobs. */
enum class SmsEventStatus { SENT, DELIVERED, FAILED }

/**
 * Sends SMS messages and reports progress through [send]'s onResult callback:
 * "Sent" once every part has been accepted by the network, then "Delivered" if
 * the carrier returns delivery reports (many don't, so "Sent" is the success state).
 */
class SmsSender(context: Context) {

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    /** Manual screen: every update as display text. */
    fun send(phoneNumber: String, message: String, onResult: (String) -> Unit) {
        sendInternal(phoneNumber, message, deliveryFailedText = "Sent, but delivery failed") { _, text ->
            onResult(text)
        }
    }

    /**
     * Gateway jobs: SENT or FAILED once, then possibly DELIVERED (or FAILED if
     * the delivery report says so). DELIVERED may never arrive.
     */
    fun sendForJob(
        phoneNumber: String,
        message: String,
        onEvent: (status: SmsEventStatus, text: String) -> Unit,
    ) {
        sendInternal(phoneNumber, message, deliveryFailedText = "Delivery failed", onEvent)
    }

    private fun sendInternal(
        phoneNumber: String,
        message: String,
        deliveryFailedText: String,
        onEvent: (SmsEventStatus, String) -> Unit,
    ) {
        var session: SendSession? = null
        try {
            val smsManager = getSmsManager()
            // divideMessage knows the real per-part limit (160 GSM-7 chars, 70 for
            // Unicode such as emoji), so it decides whether multipart is needed.
            val parts = smsManager.divideMessage(message)
            if (parts.isEmpty()) {
                onEvent(SmsEventStatus.FAILED, "Error: message is empty")
                return
            }

            session = SendSession(parts.size, deliveryFailedText, onEvent).also { it.start() }

            if (parts.size > 1) {
                smsManager.sendMultipartTextMessage(
                    phoneNumber, null, parts, session.sentIntents, session.deliveredIntents
                )
            } else {
                smsManager.sendTextMessage(
                    phoneNumber, null, parts[0],
                    session.sentIntents[0], session.deliveredIntents[0]
                )
            }
        } catch (e: Exception) {
            session?.cancel()
            onEvent(SmsEventStatus.FAILED, "Error: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun getSmsManager(): SmsManager =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            appContext.getSystemService(SmsManager::class.java)
        } else {
            @Suppress("DEPRECATION")
            SmsManager.getDefault()
        }

    /** Tracks the sent/delivered results of one message (all of its parts). */
    private inner class SendSession(
        private val partCount: Int,
        private val deliveryFailedText: String,
        private val onEvent: (SmsEventStatus, String) -> Unit,
    ) {
        private val messageId = "${System.currentTimeMillis()}_${messageCounter.incrementAndGet()}"
        private val sentAction = "$ACTION_SENT.$messageId"
        private val deliveredAction = "$ACTION_DELIVERED.$messageId"

        val sentIntents: ArrayList<PendingIntent> = createIntents(sentAction)
        val deliveredIntents: ArrayList<PendingIntent> = createIntents(deliveredAction)

        // All callbacks run on the main thread, so plain fields are safe here.
        private var sentCount = 0
        private var sendError: String? = null
        private var sentDone = false
        private var deliveredCount = 0
        private var deliveryFailed = false

        private val sentReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = onPartSent(resultCode)
        }
        private val deliveredReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = onPartDelivered(resultCode)
        }
        private val registered = mutableSetOf<BroadcastReceiver>()

        /** Delivery reports may never arrive; stop listening after a while. */
        private val timeout = Runnable {
            if (!sentDone) onEvent(SmsEventStatus.FAILED, "Error: no response from the SMS service")
            cancel()
        }

        fun start() {
            register(sentReceiver, sentAction)
            register(deliveredReceiver, deliveredAction)
            mainHandler.postDelayed(timeout, LISTEN_TIMEOUT_MS)
        }

        fun cancel() {
            mainHandler.removeCallbacks(timeout)
            unregister(sentReceiver)
            unregister(deliveredReceiver)
        }

        private fun onPartSent(resultCode: Int) {
            if (sentDone) return
            sentCount++
            if (resultCode != Activity.RESULT_OK && sendError == null) {
                sendError = describeSendError(resultCode)
            }
            if (sentCount < partCount) return

            sentDone = true
            unregister(sentReceiver)
            val error = sendError
            if (error != null) {
                // A failed send will never be delivered.
                cancel()
                onEvent(SmsEventStatus.FAILED, error)
            } else {
                onEvent(SmsEventStatus.SENT, if (partCount > 1) "Sent ($partCount parts)" else "Sent")
            }
        }

        private fun onPartDelivered(resultCode: Int) {
            deliveredCount++
            if (resultCode != Activity.RESULT_OK) deliveryFailed = true
            if (deliveredCount < partCount) return

            cancel()
            if (deliveryFailed) {
                onEvent(SmsEventStatus.FAILED, deliveryFailedText)
            } else {
                onEvent(SmsEventStatus.DELIVERED, "Delivered")
            }
        }

        private fun createIntents(action: String): ArrayList<PendingIntent> =
            (0 until partCount).mapTo(ArrayList()) { part ->
                val intent = Intent(action)
                    .setPackage(appContext.packageName)
                    .putExtra(EXTRA_PART_INDEX, part)
                PendingIntent.getBroadcast(
                    appContext,
                    requestCodeCounter.incrementAndGet(),
                    intent,
                    PendingIntent.FLAG_IMMUTABLE,
                )
            }

        private fun register(receiver: BroadcastReceiver, action: String) {
            ContextCompat.registerReceiver(
                appContext, receiver, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED
            )
            registered += receiver
        }

        private fun unregister(receiver: BroadcastReceiver) {
            if (registered.remove(receiver)) appContext.unregisterReceiver(receiver)
        }
    }

    private companion object {
        const val ACTION_SENT = "com.example.smsgateway.SMS_SENT"
        const val ACTION_DELIVERED = "com.example.smsgateway.SMS_DELIVERED"
        const val EXTRA_PART_INDEX = "part_index"
        const val LISTEN_TIMEOUT_MS = 10 * 60 * 1000L

        val messageCounter = AtomicInteger(0)
        val requestCodeCounter = AtomicInteger(0)

        fun describeSendError(resultCode: Int): String = when (resultCode) {
            SmsManager.RESULT_ERROR_GENERIC_FAILURE ->
                "Error: send failed (generic failure – check SIM, balance or number)"
            SmsManager.RESULT_ERROR_NO_SERVICE ->
                "Error: no cellular service available"
            SmsManager.RESULT_ERROR_NULL_PDU ->
                "Error: message could not be encoded (null PDU)"
            SmsManager.RESULT_ERROR_RADIO_OFF ->
                "Error: radio is off (airplane mode?)"
            else -> "Error: send failed (code $resultCode)"
        }
    }
}
