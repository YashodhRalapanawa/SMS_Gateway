package com.example.smsgateway

import android.app.Application
import android.content.Context
import android.os.PowerManager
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
    val pollingError: String? = null,
    /** State published by [PollingService]. */
    val gateway: GatewayState = GatewayState(),
    val ignoringBatteryOptimizations: Boolean = false,
) {
    val isPolling: Boolean get() = gateway.pollingState.isActive
    val pollingStatusText: String get() = pollingError ?: gateway.pollingStatusText
    val lastJob: SmsJob? get() = gateway.lastJob
    val lastJobStatusText: String? get() = gateway.lastJobStatusText
}

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val smsSender = SmsSender(application)
    private val settings = SettingsStore(application)

    private val _uiState = MutableStateFlow(
        MainUiState(
            serverUrl = settings.serverUrl,
            deviceKey = settings.deviceKey,
            ignoringBatteryOptimizations = isIgnoringBatteryOptimizations(),
        )
    )
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            GatewayStateHolder.state.collect { gateway ->
                _uiState.update { it.copy(gateway = gateway) }
            }
        }
        // Polling was on when the app/service last stopped (e.g. the process was
        // killed and not restarted): bring the service back. It also retries any
        // queued results as it starts polling.
        if (settings.pollingEnabled && !GatewayStateHolder.state.value.pollingState.isActive) {
            PollingService.start(application)
        }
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

    /**
     * Validates and saves the settings. Returns true if polling can start; the
     * screen then asks for the notification permission and calls [startPollingService].
     */
    fun prepareToStartPolling(): Boolean {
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
        if (error != null) return false

        settings.serverUrl = serverUrl
        settings.deviceKey = deviceKey
        _uiState.update { it.copy(serverUrl = serverUrl, deviceKey = deviceKey) }
        return true
    }

    fun startPollingService() {
        settings.pollingEnabled = true
        PollingService.start(getApplication())
    }

    fun stopPolling() {
        settings.pollingEnabled = false
        PollingService.stop(getApplication())
    }

    // --- Battery optimization ----------------------------------------------

    fun refreshBatteryOptimizationState() {
        _uiState.update { it.copy(ignoringBatteryOptimizations = isIgnoringBatteryOptimizations()) }
    }

    private fun isIgnoringBatteryOptimizations(): Boolean {
        val app = getApplication<Application>()
        val powerManager = app.getSystemService(Context.POWER_SERVICE) as PowerManager
        return powerManager.isIgnoringBatteryOptimizations(app.packageName)
    }
}
