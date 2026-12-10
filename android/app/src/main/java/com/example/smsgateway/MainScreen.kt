package com.example.smsgateway

import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.example.smsgateway.ui.theme.SmsGatewayTheme

@Composable
fun MainScreen(viewModel: MainViewModel, modifier: Modifier = Modifier) {
    val state by viewModel.uiState.collectAsState()
    val context = LocalContext.current

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) viewModel.sendSms() else viewModel.onPermissionDenied()
    }

    // Android 13+: ask for notifications before starting the service. Polling
    // starts either way; without the permission the notification is just hidden.
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        viewModel.startPollingService()
    }

    val batteryOptimizationLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { _ ->
        viewModel.refreshBatteryOptimizationState()
    }

    MainScreenContent(
        state = state,
        onPhoneNumberChange = viewModel::onPhoneNumberChange,
        onMessageChange = viewModel::onMessageChange,
        onSendClick = {
            if (viewModel.validateInput()) {
                val hasPermission = ContextCompat.checkSelfPermission(
                    context, Manifest.permission.SEND_SMS
                ) == PackageManager.PERMISSION_GRANTED
                if (hasPermission) {
                    viewModel.sendSms()
                } else {
                    permissionLauncher.launch(Manifest.permission.SEND_SMS)
                }
            }
        },
        onServerUrlChange = viewModel::onServerUrlChange,
        onDeviceKeyChange = viewModel::onDeviceKeyChange,
        onStartPolling = {
            if (viewModel.prepareToStartPolling()) {
                val needsNotificationPermission =
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                        ContextCompat.checkSelfPermission(
                            context, Manifest.permission.POST_NOTIFICATIONS
                        ) != PackageManager.PERMISSION_GRANTED
                if (needsNotificationPermission) {
                    notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    viewModel.startPollingService()
                }
            }
        },
        onStopPolling = viewModel::stopPolling,
        onAllowBackgroundClick = {
            @SuppressLint("BatteryLife") // intentional: the gateway must run in the background
            val request = Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:${context.packageName}"),
            )
            try {
                batteryOptimizationLauncher.launch(request)
            } catch (e: ActivityNotFoundException) {
                // Some devices lack the direct dialog: open the general list instead.
                batteryOptimizationLauncher.launch(
                    Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                )
            }
        },
        modifier = modifier,
    )
}

@Composable
fun MainScreenContent(
    state: MainUiState,
    onPhoneNumberChange: (String) -> Unit,
    onMessageChange: (String) -> Unit,
    onSendClick: () -> Unit,
    onServerUrlChange: (String) -> Unit,
    onDeviceKeyChange: (String) -> Unit,
    onStartPolling: () -> Unit,
    onStopPolling: () -> Unit,
    onAllowBackgroundClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(text = "SMS Gateway", style = MaterialTheme.typography.headlineSmall)

        OutlinedTextField(
            value = state.phoneNumber,
            onValueChange = onPhoneNumberChange,
            label = { Text("Phone Number") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Phone,
                imeAction = ImeAction.Next,
            ),
            modifier = Modifier.fillMaxWidth(),
        )

        OutlinedTextField(
            value = state.message,
            onValueChange = onMessageChange,
            label = { Text("Message") },
            minLines = 4,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 120.dp),
        )

        Button(
            onClick = onSendClick,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("Send SMS")
        }

        Text(
            text = "Status: ${state.status}",
            style = MaterialTheme.typography.bodyLarge,
        )

        HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))

        Text(text = "Gateway polling", style = MaterialTheme.typography.titleMedium)

        OutlinedTextField(
            value = state.serverUrl,
            onValueChange = onServerUrlChange,
            label = { Text("Server URL") },
            placeholder = { Text("http://192.168.1.25:3000") },
            singleLine = true,
            enabled = !state.isPolling,
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Uri,
                imeAction = ImeAction.Next,
            ),
            modifier = Modifier.fillMaxWidth(),
        )

        OutlinedTextField(
            value = state.deviceKey,
            onValueChange = onDeviceKeyChange,
            label = { Text("Device key") },
            singleLine = true,
            enabled = !state.isPolling,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Password,
                imeAction = ImeAction.Done,
            ),
            modifier = Modifier.fillMaxWidth(),
        )

        Row(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Button(
                onClick = onStartPolling,
                enabled = !state.isPolling,
                modifier = Modifier.weight(1f),
            ) {
                Text("Start polling")
            }
            OutlinedButton(
                onClick = onStopPolling,
                enabled = state.isPolling,
                modifier = Modifier.weight(1f),
            ) {
                Text("Stop polling")
            }
        }

        OutlinedButton(
            onClick = onAllowBackgroundClick,
            enabled = !state.ignoringBatteryOptimizations,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                if (state.ignoringBatteryOptimizations) "Background allowed (battery)"
                else "Allow background (battery)"
            )
        }

        Text(
            text = "Polling: ${state.pollingStatusText}",
            style = MaterialTheme.typography.bodyLarge,
        )

        state.lastJob?.let { job ->
            Text(
                text = "Last job: ${state.lastJobStatusText ?: "-"}",
                style = MaterialTheme.typography.bodyLarge,
            )
            Text(
                text = "${job.phone} – \"${job.message}\"\n(id ${job.id})",
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

@Preview(showBackground = true)
@Composable
private fun MainScreenPreview() {
    SmsGatewayTheme {
        MainScreenContent(
            state = MainUiState(phoneNumber = "+15551234567", message = "Hello!"),
            onPhoneNumberChange = {},
            onMessageChange = {},
            onSendClick = {},
            onServerUrlChange = {},
            onDeviceKeyChange = {},
            onStartPolling = {},
            onStopPolling = {},
            onAllowBackgroundClick = {},
        )
    }
}
