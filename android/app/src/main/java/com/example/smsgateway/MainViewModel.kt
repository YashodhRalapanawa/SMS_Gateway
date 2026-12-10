package com.example.smsgateway

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class MainUiState(
    val phoneNumber: String = "",
    val message: String = "",
    val status: String = "Idle",
)

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val smsSender = SmsSender(application)

    private val _uiState = MutableStateFlow(MainUiState())
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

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
}
