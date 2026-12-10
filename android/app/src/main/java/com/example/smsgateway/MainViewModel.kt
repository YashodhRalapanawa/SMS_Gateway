package com.example.smsgateway

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class MainUiState(
    // Manual send
    val phoneNumber: String = "",
    val message: String = "",
    val status: String = "Idle",
    // Gateway polling
    val serverUrl: String = "",
    val deviceKey: String = "",
    val pollingState: PollingState = PollingState.Idle,
    val pollingError: String? = null,
    val lastJob: SmsJob? = null,
    val lastJobStatus: JobStatus? = null,
) {
    val isPolling: Boolean get() = pollingState.isActive

    val pollingStatusText: String
        get() = pollingError ?: when (val s = pollingState) {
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

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val smsSender = SmsSender(application)
    private val settings = SettingsStore(application)

    private val _uiState = MutableStateFlow(
        MainUiState(serverUrl = settings.serverUrl, deviceKey = settings.deviceKey)
    )
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    private val resultReporter = ResultReporter(viewModelScope, ResultQueue(application), settings)

    private val pollingClient = PollingClient(
        context = application,
        scope = viewModelScope,
        smsSender = smsSender,
        reporter = resultReporter,
        onState = { state -> _uiState.update { it.copy(pollingState = state) } },
        onJobStatus = { job, status ->
            _uiState.update { it.copy(lastJob = job, lastJobStatus = status) }
        },
    )

    init {
        // Retry results that could not be reported before the app last closed.
        viewModelScope.launch { resultReporter.flush() }
    }

    // --- Manual send -----------------------------------------------------

    fun onPhoneNumberChange(value: String) {
        _uiState.update { it.copy(phoneNumber = value) }
    }

    fun onMessageChange(value: String) {
        _uiState.update { it.copy(message = value) }
    }

    /** Returns true if input is valid; otherwise sets an error status. */
    fun validateInput(): Boolean {
        val state = _uiState.value
        val error = when {
            state.phoneNumber.isBlank() && state.message.isBlank() ->
                "Error: enter a phone number and a message"
            state.phoneNumber.isBlank() -> "Error: phone number is empty"
            state.message.isBlank() -> "Error: message is empty"
            else -> null
        }
        if (error != null) {
            _uiState.update { it.copy(status = error) }
            return false
        }
        return true
    }

    /**
     * Sends using the values currently held in state. Because the ViewModel keeps
     * them, they survive the permission dialog and any activity recreation.
     */
    fun sendSms() {
        if (!validateInput()) return
        val state = _uiState.value
        _uiState.update { it.copy(status = "Sending…") }
        smsSender.send(state.phoneNumber.trim(), state.message) { result ->
            _uiState.update { it.copy(status = result) }
        }
    }

    fun onPermissionDenied() {
        _uiState.update { it.copy(status = "SMS permission denied") }
    }

    // --- Gateway polling -------------------------------------------------

    fun onServerUrlChange(value: String) {
        _uiState.update { it.copy(serverUrl = value) }
    }

    fun onDeviceKeyChange(value: String) {
        _uiState.update { it.copy(deviceKey = value) }
    }

    fun startPolling() {
        val serverUrl = _uiState.value.serverUrl.trim().trimEnd('/')
        val deviceKey = _uiState.value.deviceKey.trim()

        val error = when {
            serverUrl.isEmpty() -> "Error: enter the server URL"
            !serverUrl.startsWith("http://") && !serverUrl.startsWith("https://") ->
                "Error: server URL must start with http:// or https://"
            deviceKey.isEmpty() -> "Error: enter the device key"
            else -> null
        }
        _uiState.update { it.copy(pollingError = error) }
        if (error != null) return

        settings.serverUrl = serverUrl
        settings.deviceKey = deviceKey
        _uiState.update { it.copy(serverUrl = serverUrl, deviceKey = deviceKey) }

        pollingClient.start(PollingConfig(serverUrl, deviceKey, settings.deviceId))
    }

    fun stopPolling() {
        pollingClient.stop()
    }
}
