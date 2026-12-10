package com.example.smsgateway

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** Polling state published by [PollingService] and observed by the UI. */
data class GatewayState(
    val pollingState: PollingState = PollingState.Idle,
    val lastJob: SmsJob? = null,
    val lastJobStatus: JobStatus? = null,
) {
    val pollingStatusText: String
        get() = when (val s = pollingState) {
            PollingState.Idle -> "Idle"
            PollingState.Waiting -> "Waiting for job"
            is PollingState.JobReceived -> "Job received"
            is PollingState.Error -> "Error: ${s.message}, retrying in ${s.retryInSeconds}s"
            PollingState.InvalidKey -> "Invalid device key"
        }

    val lastJobStatusText: String?
        get() = when (val s = lastJobStatus) {
            null -> null
            JobStatus.Sending -> "Sending"
            JobStatus.Sent -> "Sent"
            JobStatus.Delivered -> "Delivered"
            is JobStatus.Failed -> "Failed: ${s.text}"
        }
}

/** Process-wide holder shared by the service (writer) and the UI (reader). */
object GatewayStateHolder {
    private val _state = MutableStateFlow(GatewayState())
    val state: StateFlow<GatewayState> = _state.asStateFlow()

    fun update(transform: (GatewayState) -> GatewayState) = _state.update(transform)
}
