package com.reaream.app.data

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/** The Wi-Fi password handed to the DJI camera, kept apart from the plain settings. */
class DjiSecrets(context: Context) {

    // A store whose keystore key is gone only costs the password; the user types it again.
    private val prefs: SharedPreferences = openOrReset(
        open = {
            EncryptedSharedPreferences.create(
                context,
                PREFS_NAME,
                MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
            )
        },
        reset = {
            Log.w(TAG, "Secret store is unreadable, clearing it")
            context.deleteSharedPreferences(PREFS_NAME)
        },
    )

    var wifiPassword: String
        get() = prefs.getString(KEY_WIFI_PASSWORD, null).orEmpty()
        set(value) {
            prefs.edit().putString(KEY_WIFI_PASSWORD, value).apply()
        }

    private companion object {
        const val TAG = "DjiSecrets"
        const val PREFS_NAME = "dji_camera"
        const val KEY_WIFI_PASSWORD = "wifi_password"
    }
}
