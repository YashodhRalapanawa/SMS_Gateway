package com.example.smsgateway

import android.content.Context
import androidx.core.content.edit

/**
 * Persists gateway settings in private SharedPreferences.
 * The device key is only ever entered by the user; it is never in source code.
 */
class SettingsStore(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var serverUrl: String
        get() = prefs.getString(KEY_SERVER_URL, "") ?: ""
        set(value) = prefs.edit { putString(KEY_SERVER_URL, value) }

    var deviceKey: String
        get() = prefs.getString(KEY_DEVICE_KEY, "") ?: ""
        set(value) = prefs.edit { putString(KEY_DEVICE_KEY, value) }

    /** True while the user wants polling on; used to resume after a restart. */
    var pollingEnabled: Boolean
        get() = prefs.getBoolean(KEY_POLLING_ENABLED, false)
        set(value) = prefs.edit { putBoolean(KEY_POLLING_ENABLED, value) }

    var deviceId: String
        get() = prefs.getString(KEY_DEVICE_ID, DEFAULT_DEVICE_ID) ?: DEFAULT_DEVICE_ID
        set(value) = prefs.edit { putString(KEY_DEVICE_ID, value) }

    private companion object {
        const val PREFS_NAME = "gateway_settings"
        const val KEY_SERVER_URL = "server_url"
        const val KEY_DEVICE_KEY = "device_key"
        const val KEY_DEVICE_ID = "device_id"
        const val KEY_POLLING_ENABLED = "polling_enabled"
        const val DEFAULT_DEVICE_ID = "phone-1"
    }
}
